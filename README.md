# graal-isolate — image isolate GraalVM custom Leek Wars (js + python)

Fork *par patches* des images isolate GraalVM : on recompile la lib isolate
(`libpolyglotisolate.so`) en une **image COMBINÉE js+python** qui **embarque notre instrument
Truffle `StatementCounter`**. Résultat, pour les IA polyglot JS/TS **et Python** :
- limite RAM par-poireau (`sandbox.MaxHeapMemory`, apport de l'isolate) ;
- compteur d'opérations **déterministe** (statements guest, bit-reproductible pour les replays
  et l'arène classée) — mutuellement exclusifs avec les artefacts officiels ;
- mesure de la **mémoire retenue** par chaque contexte (`System.usedRAM`), le calcul même de
  `sandbox.MaxHeapMemory` (depuis `combined-6`) ;
- **une seule lib native** : la limite GraalVM « une lib isolate in-process par JVM » ne
  s'applique plus (avant, un worker qui avait joué du js ne pouvait plus créer d'engine python).

Mesures du spike (2026-07-04) : déterminisme vérifié (run1 == run2), **overhead ~+3 %** sur le
compute guest (contre +4200 % pour l'`ExecutionListener` host-side), lecture hôte ~3 µs.

Tout est open source (variantes `-community`, MIT/UPL) : pas de fork de dépôt, juste deux
petits patches de la config de build mx + une classe Java, réappliqués sur les sources
officielles épinglées.

## Télécharger (sans builder)

Le jar est publié en **release publique** — inutile de refaire le build lourd. Le générateur
épingle la version qu'il utilise dans `libs/isolate-image.txt` ; dans son dépôt,
`sh libs/fetch-isolate.sh` la télécharge et vérifie son sha256 : c'est ce que fait tout build du
générateur, et ce dont un joueur a besoin pour tester une IA JS/Python en local.

## Reproduire (builder soi-même)

```bash
./build.sh          # produit dist/js-isolate-resources-linux-amd64.jar (~127 Mo, js+python)
```

> La CI (`.github/workflows/build.yml`) fait exactement ça sur le runner self-hosted
> `graal-isolate`, puis publie le jar en release sur un tag (cf. « Publier une version »).

Prérequis : linux-amd64, ~20 Go de disque sur un FS **exécutable**, build-essential +
zlib1g-dev, python3, git, curl, ~24 Go de RAM libre (`build.sh` donne 20 Go de tas au builder
native-image, à 10 Go il en manque). Avec `LW_MIN_FREE_RAM_GB=<Go>`, il attend que cette RAM soit
disponible, `LW_RAM_WAIT_MIN` minutes au plus (30 par défaut). Durée ~15-30 min (~10 min en
incrémental). Le script est idempotent (`work/` est réutilisé, et repart de zéro quand un pin de
version change) ; `WORK=/chemin ./build.sh` pour déplacer le répertoire de travail. Il finit par
le harnais `scripts/Gate2.java` (binding lisible, déterminisme, mémoire retenue), qui le fait
échouer sur un KO : `dist/` ne reçoit qu'un jar validé.

### Si le FS de build est noexec (ex : /media/hdd)

`scripts/build-noexec-hdd.sh` automatise tout ça (WORK sur le HDD, composants exécutables
relocalisés vers `~/.cache/lw-graal-isolate-exec` + symlinks). Composants qui veulent
exécuter des binaires depuis l'arbre de build :
- `libffi` (script `configure`) → symlinker `work/graal/truffle/mxbuild/linux-amd64/libffi`
  vers un FS exécutable ;
- le smoke test du toolchain LLVM → `export LW_SKIP_TOOLCHAIN_TEST=1` (hook posé par
  `patches/graal.patch`) ;
- le stage1 GraalVM/jimage → déjà évité par `BOOTSTRAP_GRAALVM` (le script le fait toujours) ;
- les JDKs (`work/jdks`, `work/bootstrap`) → symlinker vers un FS exécutable ;
- les outils téléchargés par mx dans `mx-cache` (`NINJA_*`, `MUSL_GCC_TOOLCHAIN_*`) →
  relocaliser + symlink ;
- le `LLVM_TOOLCHAIN` extrait dans `work/graal/sdk/mxbuild/linux-amd64` (clang++ du
  launcher nativebridge, PAS couvert par LW_SKIP_TOOLCHAIN_TEST) → relocaliser + symlink.

## Contenu

- `patches/graal.patch` — 2 fixes de build : `delattr(ignore)` inconditionnel de
  `PolyglotIsolateProject.resolveDeps` (casse hors config CI `--native-images`), et skip
  optionnel du smoke test LLVM (`LW_SKIP_TOOLCHAIN_TEST`). Et une correction du générateur
  du Bytecode DSL de Truffle (chemin lent de `tag.leave`), pour des contextes qui exécutent le
  même code en parallèle ; détails après réponse de l'amont, à qui elle est signalée.
  Enfin `sandbox.MaxHeapMemory` (`SandboxMemoryLimitGuard`, nouveau fichier : `build.sh` le retire
  avant d'appliquer le patch) : la mesure du retenu tourne sur un autre thread pendant que le guest
  alloue ; pour une Map ou un dict de millions de petits objets, le GC Serial de l'isolate l'affamait
  et le guest remplissait l'isolate sans être coupé. Une mesure affamée (en cours depuis 250 ms,
  moins de la moitié du temps CPU, 16 Mo alloués depuis par le guest) le suspend par tranches (100 ms,
  puis 0,5 s tant que la suspension aide la mesure ; seuils dans `SandboxMemoryLimitGuard`) jusqu'à
  conclure, sans repartir de zéro ; un guest dont le tas ne grandit pas n'est pas suspendu. Et une
  mesure n'est demandée que si une borne tirée des générations du GC dépasse aussi le cap : en amont,
  toute allocation comptait, et un guest qui alloue des temporaires en avait une en continu. La
  suspension est une action « side-effecting » : `TruffleContext.pause()` faisait de l'interruption
  du watchdog pendant la pause une erreur interne (AssertionError), et le contexte était perdu.
- `patches/graaljs.patch` — enregistre le projet mx `com.leekwars.truffle.instrument` + la
  distribution module `LW_INSTRUMENT` dans la suite graal-js ; gaté `LW_ISOLATE_INSTRUMENT=1`,
  l'ajoute aux `additional_image_path_artifacts` de l'image isolate +
  `--initialize-at-build-time=com.leekwars.generator.polyglot` ; gaté `LW_ISOLATE_PYTHON=1`,
  ajoute `graalpython:PYTHON_POM` + `additional_language_ids=['python']` (image combinée).
  `JSLogicalNode` (`&&`, `||`, `??`) matérialise son opérande droit en bloc de flot de contrôle
  (`ControlFlowBlockTag`), comme `IfNode` ses branches : l'instrument, qui ne sonde que les têtes
  de bloc (statements, corps et prologue de fonction, blocs de flot de contrôle) et leur fait
  compter d'un coup leurs expressions, ne compte ainsi pas un opérande que le court-circuit saute.
- `patches/graalpython.patch` — comptage des opérations Python par EXPRESSION, fait par GraalPy
  lui-même : une opération par statement, par nœud d'expression exécuté (opérateurs, appels,
  attributs, indices, noms, constantes, littéraux, lambdas, compréhensions) et par itération de
  compréhension, comme l'instrument compte GraalJS. Le compilateur Bytecode DSL
  (`RootNodeCompiler`) découpe le code en blocs (un statement, un corps de fonction, une
  condition ou une cible de boucle, un opérande qu'un court-circuit peut sauter, une branche, une
  clause `except`) et émet en tête de chaque bloc une seule opération `LwCount`, qui ajoute son
  coût au compteur confié par le générateur (`__graalpython__.lw_set_operations`). L'instrument
  ne voit plus le code Python : une sonde par expression gonflait le code compilé d'un facteur 8
  et gardait les IA Python dans l'interpréteur. Une reprise de générateur compte une opération
  par nœud ouvert autour du `yield`, comme les sondes le faisaient. Le coût d'un bloc ne dépend
  que de l'arbre (pas de la mise en forme du source) : chaque copie d'un bloc (corps d'un
  `finally` émis à chaque sortie, sérialisation des modules gelés) reprend le coût de la
  première, et un écart fait échouer la compilation. Comme ce coût est une constante du code,
  aucun code sérialisé autre que les modules gelés et la bibliothèque standard n'est chargé pendant un tour compté
  (`marshal.loads`, `.pyc` hors de la bibliothèque standard, `types.CodeType`) : ses octets fixeraient le coût de ses blocs.
  Un nœud que GraalPy replie ou évalue sans le visiter (`AstOptimizer`, `x is None`, `a, b = b, a`,
  `super().f()`, cible de boucle locale) garde le coût qu'il a dans le source : `ExprTy.lwOperations`
  et `lwTick`. Une montée de version ne change ainsi pas ce que paie le code d'une IA ; à revérifier à
  chaque fois en comparant le coût des `LwCount` de chaque fonction d'un corpus entre les deux
  versions. La bibliothèque standard, elle, change de coût avec son code (imports), et baisse quand
  l'amont réécrit une fonction en Java (en 25.6 : `functools.reduce` et presque tout `operator`) :
  seul l'appel est compté, plus les éléments que l'itération native parcourt.
  Le module natif `_decimal` n'est pas exposé : ses calculs ne sont ni comptés, ni bornés, ni
  interruptibles. `decimal` retombe sur `_pydecimal`.
  Le cache du code des modules importés, commun à tous les contextes de l'engine
  (`PythonLanguage.cacheSourceTarget`), est borné et sa clé comprend le contenu : en amont il garde
  une entrée par nom de fichier, sans limite et hors de `sandbox.MaxHeapMemory`.
  Aucune attente pour une IA (`LwNoWait`) : son code n'a qu'un fil, un verrou pris ou une file
  vide ne seraient libérés par personne. `time.sleep`, les verrous (`AbstractPythonLock` :
  `Lock`, `RLock`, `Event`, `Condition`, sémaphores), `SimpleQueue.get` et les lectures ou
  écritures d'un pipe qui attendraient lèvent `RuntimeError: waiting is not allowed in Leek Wars`,
  que le générateur affiche au joueur sous un code d'erreur dédié. Leur chemin sans attente
  est inchangé.
  Opérations natives (`PythonContext.lwCharge`) : les éléments que les builtins parcourent en Java
  échappent à l'instrument (`sum(map(float.__mul__, a, b))`, ensembles, `dict.update`). Chaque élément
  rendu par un itérateur natif (`CallSlotTpIterNextNode` : map, zip, enumerate, dict, set...), par les
  boucles rapides de `sum`, par les opérations en masse sur les dict et ensembles
  (`HashingStorageForEach`, `dict.update`) ou trié (`list.sort`, `sorted`) compte 1, comme chaque
  élément parcouru ou comparé par une recherche ou une comparaison de listes, tuples, `deque` et
  `array` (`in`, `index`, `count`, `remove`, `==`, `<`), converti par `repr` ou joint par `str.join` ;
  une recherche dans une chaîne ou des bytes (`find`, `in`, `count`, `partition`) compte 1 + 1 par 10
  caractères (`lwChargeSearch` ; `lwCharge` ignore tout montant négatif), `split` et `replace` 1 par
  caractère, au tarif de LeekScript. Une copie (`list(l)`, `l + l`, `d.copy()`) ne calcule rien et
  ne compte pas. La boucle `for` du bytecode, déjà comptée
  par l'instrument, rend le sien. Ces opérations s'ajoutent au compteur de l'instrument, que le
  générateur confie au contexte par `__graalpython__.lw_set_operations` (un seul compteur, une seule
  limite). `__graalpython__.time_millis` (heure réelle) est retiré. Sous ce compteur, les rappels de
  weakref ne partent plus au passage du GC (un moment qui ne dépend pas du code, donc un compte non
  reproductible) : ils attendent `__graalpython__.lw_run_weakref_callbacks()`, que l'hôte appelle en
  fin de tour.
- `src/com.leekwars.truffle.instrument/` — l'instrument (copié dans l'arbre graaljs au build). Son
  compteur tient le budget du tour et les opérations de l'hôte (`execute("turn", budget, facteur,
  hôte)`, `execute("host", hôte)`, cf la javadoc de `StatementCounter`) : au-delà, chaque opération
  comptée lève `operation limit reached in Leek Wars`, et l'erreur revient si le guest l'attrape. Le
  guest ne voit que `lwOperations`, un lecteur du total. L'hôte peut aussi tenir ses opérations dans une
  cellule native (`execute("cell", adresse, pid)`, avant le premier tour) : l'instrument la relit pour le
  total, pour `exceeded` et tous les `CHECK_INTERVAL` (1024) opérations comptées au plus, la limite tombe
  donc avec ce retard au plus. Un langage ajoute ses opérations natives dans la cellule {compte, point de
  contrôle} du compteur, obtenue par `Supplier.get` ; au-delà du point de contrôle, il revérifie par
  `BooleanSupplier.getAsBoolean` (vrai : limite atteinte). Deux interfaces du JDK, sans dépendance à
  l'instrument.
- `scripts/Gate2.java` — harnais de validation (instrument listé, binding lisible,
  déterminisme, coûts, mémoire retenue lue par l'hôte et depuis un appel guest → hôte).
- `scripts/Gate3Prod.java` — harnais config PROD (`SandboxPolicy.ISOLATED` + cascade
  `sandbox.Max*`) : option acceptée, binding lisible, déterminisme, anti-triche guest.
- `dist/` — artefact produit (publié en release, voir « Publier une version »).

## Les 6 découvertes qui font tenir le montage

1. **Le lookup de service hôte ne traverse pas la frontière isolate** :
   `engine.getInstruments().get(ID).lookup(Counter.class)` = null (le nativebridge ne
   marshalle pas un service custom). Canal de lecture = **polyglot bindings** : l'instrument
   publie un exécutable `lwStatementCounter` dans chaque contexte (ContextsListener +
   `context.enter`), l'hôte lit `context.getPolyglotBindings().getMember(..).execute()`
   (execute() = lire, execute(x) = reset) — API standard, donc bridgée.
2. **Un instrument Truffle est lazy** et son activateur classique (le lookup) est cassé sous
   isolate → activation par **option** : `@Option` vide sur l'instrument →
   `.option("lw-statement-counter", "true")` sur l'Engine (comme cpusampler).
3. **`ThreadLocal` est blocklisté** en compilation runtime native-image ("Blocklisted methods
   are reachable for runtime compilation") → le compteur est un simple champ `long`, **un par
   contexte** (`ContextLocal` de l'instrument) : l'engine est partagé par tous les combats du
   worker, qui tournent en parallèle, et un contexte ne s'exécute que sur un thread à la fois.
   Jusqu'à `combined-6`, un compteur unique par engine additionnait les statements de tous les
   combats en cours (Gate2 [3b] le vérifie désormais).
4. Le provider généré par le DSL doit être **`--initialize-at-build-time`** (package
   `com.leekwars.generator.polyglot`).
5. **La policy sandbox valide l'instrument ET son option** : sans `sandbox = SandboxPolicy.ISOLATED`
   sur `@TruffleInstrument.Registration` **et** sur `@Option` (défaut TRUSTED des deux côtés), un
   engine `SandboxPolicy.ISOLATED` (la config prod) refuse d'activer l'instrument. L'option est
   aussi `OptionStability.STABLE` pour ne pas exiger `allowExperimentalOptions(true)`.
6. **UNE seule lib isolate in-process par JVM** (limite GraalVM, indépendante de ce fork) : un
   worker qui a chargé l'isolate js ne peut plus charger l'isolate python ("A native library for
   engine.SpawnIsolate was already loaded"). C'est la raison d'être de l'**image COMBINÉE** :
   une seule lib pour les deux langages, tout reste in-process. Un repli subsiste dans
   `PolyglotSandbox.engineFor` (si des images séparées revenaient) : le 2e langage bascule en
   isolate **processus externe** (`engine.IsolateMode=external`) — mais `sandbox.MaxHeapMemory`
   par contexte n'y est PAS appliqué et le multi-fichiers y est cassé.

## Publier une version

1. Pousser le commit, puis un tag `v<version GraalVM>-combined-<n>` : le workflow se déclenche
   sur le tag, construit sur le runner `graal-isolate` et publie la release de ce tag. Son résumé
   (et le sha256 des notes de la release) donne la ligne « `<tag> <sha256>` » à reporter. Si
   seule la publication a échoué : `gh run rerun --failed <run>` (le jar construit est repris de
   l'artefact ; supprimer d'abord un brouillon de release qu'elle aurait laissé). Lancé à la
   main, le workflow ne fait que le build et Gate2.
2. Dans le générateur, remplacer la ligne de `libs/isolate-image.txt` par celle-ci et pousser.

Le runner est un conteneur durable (`runner/Dockerfile`, lancé par `runner/run.sh`, qui contrôle
l'image avant de le créer) :
- aucun binaire setuid, `no-new-privileges`, pas de docker.sock ni de dossier de l'hôte, mémoire
  bornée, compilation première tuée si l'hôte en manque ; build retardé tant que la machine n'a pas
  la RAM du build (`LW_MIN_FREE_RAM_GB`) ; deux volumes : l'arbre de build (builds
  incrémentaux) et l'enregistrement ; recréé à chaque `runner/run.sh` (le runner repart de la
  version de l'image et se remet à jour) ;
- enregistré une fois par un jeton d'enregistrement du dépôt (valable une heure) ; il garde
  ensuite ses propres identifiants, qui ne servent qu'à recevoir les jobs de ce dépôt ;
- sa garde `runner/job-started.sh` n'accepte qu'un tag poussé ou un lancement manuel depuis
  master : une pull request, ou un lancement depuis une autre ref, exécuterait ses propres
  fichiers de workflow ;
- non éphémère : `runner/entrypoint.sh` remet sa configuration à zéro à chaque démarrage, mais un
  job accepté peut modifier le conteneur (binaires du runner compris) jusqu'à ce qu'il soit
  recréé, et l'arbre de build (volume `/work`, partagé par tous les builds, dont ceux d'un tag
  poussé sur n'importe quel commit) jusqu'à ce que son volume soit supprimé : le runner ne doit
  exécuter que du code de confiance ;
- le build n'a qu'un jeton en lecture ; la release est publiée par un second job, sur un runner
  hébergé par GitHub, sans jamais écraser une release existante.

## Intégration generator / worker

- L'artefact `dist/js-isolate-resources-linux-amd64.jar`, publié en release, est épinglé par le
  générateur (public, `leek-wars/leek-wars-generator`, cf. « Télécharger »). Il remplace les
  DEUX dépendances Maven `org.graalvm.polyglot:{js,python}-isolate-linux-amd64-community` dans
  `build.gradle` (l'uber-jar worker y gagne ~80 Mo).
- `PolyglotSandbox` pose `.option("lw-statement-counter", "true")` sur l'engine isolate JS et
  lit le compteur via les polyglot bindings du contexte ; `PolyglotEntityAI.getOperations()`
  retrouve sa branche déterministe (reset par tour via `execute(reset)`).
- L'instrument publie aussi `lwHeapSize` : `execute(stopAtBytes)` = octets retenus par le contexte
  (`TruffleInstrument.Env.calculateContextHeapSize`, calcul arrêté au-delà de `stopAtBytes`).
  `PolyglotEntityAI.getUsedRAM()` le lit pour `System.usedRAM` ; le calcul parcourt le tas
  (~2 ms par Mo), d'où un cache : la mesure suivante attend que l'IA ait calculé quatre fois la
  durée de la précédente.
- ✅ **Anti-triche : gratuit sous la config prod.** Sous `SandboxPolicy.ISOLATED`, le builtin
  `Polyglot` n'existe pas côté guest (`typeof Polyglot === 'undefined'`, vérifié par
  `Gate3Prod` [P4]) : un joueur ne peut ni importer ni reset le compteur. Seuls l'hôte et
  l'instrument (privilégiés) touchent les polyglot bindings.
- Python est DANS l'image combinée (`LW_ISOLATE_PYTHON=1`, mécanisme `additional_language_ids`
  déjà utilisé par GraalVM pour embarquer wasm dans l'image js) : mêmes garanties que js.

## Bump de version GraalVM (maintenance)

1. Mettre à jour les pins de `build.sh` : `GRAALJS_TAG`/`GRAALPYTHON_TAG` (nouveau tag),
   `GRAAL_COMMIT` (le plus RÉCENT des pins regex des suites graaljs ET graalpython —
   `mx.graal-js/suite.py` et `mx.graalpython/suite.py` → suites → regex → version),
   `MX_COMMIT` (commit du tag mx le plus exigé, graalpython l'est le plus), `BOOTSTRAP_URL`
   (release stable de `graalvm/graalvm-ce-builds` de la même ligne), `GRAAL_VERSION`. Puis les
   commits des tags (`GRAALJS_COMMIT`, `GRAALPYTHON_COMMIT`, `MX_COMMIT` : `gh api
   repos/<dépôt>/git/ref/tags/<tag>`, déréférencé par `git/tags/<sha>` pour un tag annoté) et
   `BOOTSTRAP_SHA256` (le `.sha256` de la release, qui doit égaler le `digest` de l'asset).
2. `./build.sh` (il repart de zéro : les pins ont changé) — si les patches ne s'appliquent plus,
   les régénérer (ils sont minuscules, cf. `patches/`).
   Vérifier alors que le code des IA coûte autant qu'avant, en mode JVM (sans image) : construire
   `graalpython:GRAALPYTHON`, `graal-js:GRAALJS` et `graal-js:LW_INSTRUMENT` dans les deux versions,
   lancer `scripts/parite/Cout.java <liste de fichiers .py> <sortie.tsv>` (coût posé par le compilateur
   dans chaque fonction : `scripts/parite/cas.py`, la bibliothèque standard d'UNE des deux versions) et
   `Dyn.java scripts/parite/extraits-{py,js}.txt <sortie.tsv>` (opérations et résultats à l'exécution)
   avec chacune, puis `comparer.py`. Chercher aussi les modules natifs nouveaux : leurs calculs ne
   sont ni comptés ni bornés (cf `_decimal`).
3. Pour tester avant de publier : copier `dist/*.jar` dans `libs/` du generator (sans lancer
   `libs/fetch-isolate.sh`, qui remettrait le jar épinglé), bump la version des AUTRES deps
   GraalVM de `build.gradle` à l'unisson, suite de tests polyglot du generator, puis publier
   (cf. « Publier une version »).

## Licence

Les scripts, sources et la documentation de ce dépôt sont sous licence [MIT](LICENSE),
© 2012-2026 Dawyde & Pilow. Les patches de `patches/` modifient des fichiers de
[oracle/graal](https://github.com/oracle/graal), [oracle/graaljs](https://github.com/oracle/graaljs)
et [oracle/graalpython](https://github.com/oracle/graalpython) et restent sous la licence de ces
fichiers. Le binaire publié en release (`libpolyglotisolate.so` dans son jar) est construit à
partir de ces projets et garde leurs licences : UPL-1.0 pour GraalJS, GraalPy et Truffle,
GPL-2.0 avec Classpath Exception pour le runtime Substrate VM compilé dans l'image, PSF-2.0 pour
la bibliothèque standard de Python, et celles de leurs dépendances (ICU, bzip2, XZ, zlib).
