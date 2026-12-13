import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Instrument;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;

import com.leekwars.generator.polyglot.StatementCounter;

/**
 * Gate 2 du spike custom isolate : l'hote peut-il LIRE le compteur d'un instrument
 * embarque dans l'image isolate, et a quel cout ?
 *
 * Un service d'instrument ne traverse pas la frontiere ; la lecture passe par
 * les POLYGLOT BINDINGS : l'instrument publie un executable "lwStatementCounter"
 * (execute() = lire, execute(x) = reset) dans chaque contexte.
 */
public class Gate2 {

    static final String LOOP = "var s = 0; for (var i = 0; i < 200000; i++) { s = s + 1; } s";

    static final String PY_LOOP = "s = 0\nfor i in range(200000):\n    s = s + 1\n";

    static long count(Context ctx, Value counter, String lang, String code) {
        counter.execute("reset");
        ctx.eval(Source.create(lang, code));
        return counter.execute().asLong();
    }

    /**
     * [3b] un compteur par contexte : l'engine est partage par des contextes qui tournent en parallele
     * (un worker joue plusieurs combats a la fois). Un contexte inactif doit lire 0, et deux contextes
     * en parallele doivent compter chacun comme un contexte seul : ni plus (statements de l'autre) ni
     * moins (remise a zero par l'autre).
     */
    static boolean countsPerContext(Engine engine, String lang, String code) throws InterruptedException {
        try (Context a = Context.newBuilder(lang).engine(engine).build();
             Context b = Context.newBuilder(lang).engine(engine).build()) {
            Value ca = a.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
            Value cb = b.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
            if (lang.equals("python")) {
                // GraalPy compte lui-meme ses blocs, dans le compteur qu'on lui confie
                connectPython(a, ca);
                connectPython(b, cb);
            }
            // Echauffement : le 1er eval d'un contexte Python compte en plus son initialisation paresseuse.
            a.eval(Source.create(lang, code));
            b.eval(Source.create(lang, code));
            ca.execute("reset");
            long alone = count(b, cb, lang, code);
            long idle = ca.execute().asLong();
            long[] counts = new long[2];
            Thread ta = new Thread(() -> counts[0] = count(a, ca, lang, code));
            Thread tb = new Thread(() -> counts[1] = count(b, cb, lang, code));
            ta.start(); tb.start(); ta.join(); tb.join();
            boolean isolated = alone > 0 && idle == 0 && counts[0] == alone && counts[1] == alone;
            System.out.println("[3b " + lang + "] " + (isolated ? "OK" : "KO") + ": contexte inactif=" + idle
                    + " paralleles=" + counts[0] + "/" + counts[1] + " (attendu 0 et " + alone + ")");
            return isolated;
        }
    }

    /**
     * [7] un seul compteur : les elements que GraalPy parcourt ou trie en Java s'ajoutent au compteur de
     * l'instrument qu'on lui confie (__graalpython__.lw_set_operations), un par niveau d'iterateur natif,
     * rien de plus pour une boucle deja comptee ; au-dela de la limite, statements comme natif levent
     * l'erreur de l'instrument.
     */
    static boolean nativeOperations(Engine engine) {
        boolean ok = true;
        try (Context ctx = Context.newBuilder("python").engine(engine).build()) {
            Value counter = ctx.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
            ctx.eval("python", "l = list(range(1000)); d = dict.fromkeys(l); e = []; e2 = []");
            ok &= check("compteur accepte", connectPython(ctx, counter), true);
            ok &= check("natif de sum(map(abs, l))", nativePart(ctx, counter, "sum(map(abs, l))", "sum(map(abs, e))"), 2000L);
            ok &= check("natif de l.sort()", nativePart(ctx, counter, "l.sort()", "e.sort()"), 1000L);
            ok &= check("natif d'un for sur un dict", nativePart(ctx, counter, "[x for x in d]", "[x for x in l]"), 0L);
            ctx.eval("python", "l2 = list(range(1000)); s = 'a' * 1000; t = ''");
            ok &= check("natif de 999 in l", nativePart(ctx, counter, "999 in l", "999 in e"), 1000L);
            ok &= check("natif de l == l2", nativePart(ctx, counter, "l == l2", "e == e2"), 1000L);
            ok &= check("natif de s.find('b')", nativePart(ctx, counter, "s.find('b')", "t.find('b')"), 101L);
            for (String code : new String[] { "sum(map(abs, l * 100))", "while True: pass", "try:\n    while True: pass\nexcept BaseException:\n    while True: pass" }) {
                ok &= check("limite : " + code.replace("\n", " "), limitReached(ctx, counter, "python", code, 0), true);
            }
            // Les operations de l'hote reduisent la limite : 4990 sur 5000, une petite boucle la depasse
            ok &= check("limite apres l'hote", limitReached(ctx, counter, "python", "for i in range(100): pass", 4990), true);
            // Le lecteur du guest rend le total (hote + compte) sans rien pouvoir changer
            Value reader = ctx.getPolyglotBindings().getMember(StatementCounter.READER_BINDING_NAME);
            counter.execute("turn", 1000, 1.0, 7);
            ctx.eval("python", "x = 1");
            long total = reader.execute().asLong();
            reader.execute("turn", Long.MAX_VALUE, 1.0, 0);
            reader.execute("reset");
            ok &= check("lecteur en lecture seule", total > 7 && reader.execute().asLong() == total && counter.execute().asLong() == total - 7, true);
        }
        return ok;
    }

    /**
     * [9] cellule native de l'hote (execute("cell", adresse, pid)) : l'hote y ecrit ses operations pendant
     * un appel du guest, comme apres une fonction de combat, sans traverser la frontiere. Relue pour le total
     * du lecteur, pour exceeded, et tous les CHECK_INTERVAL operations comptees au plus : la limite tombe
     * sans que le guest relise rien, avec ce retard au plus.
     * Branchement refuse une 2e fois, apres le premier tour, ou depuis un autre processus.
     */
    static boolean hostCell(Engine engine) {
        boolean ok = true;
        long pid = ProcessHandle.current().pid();
        try (Arena arena = Arena.ofConfined(); Context ctx = Context.newBuilder("js").engine(engine).build();
             Context late = Context.newBuilder("js").engine(engine).build()) {
            MemorySegment cell = arena.allocate(ValueLayout.JAVA_LONG);
            Value counter = ctx.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
            Value reader = ctx.getPolyglotBindings().getMember(StatementCounter.READER_BINDING_NAME);
            ok &= check("js, autre processus refuse", accepted(() -> counter.execute("cell", cell.address(), pid + 1)), false);
            ok &= check("js, cellule branchee", accepted(() -> counter.execute("cell", cell.address(), pid)), true);
            ok &= check("js, 2e branchement refuse", accepted(() -> counter.execute("cell", cell.address() + 64, pid)), false);
            Value lateCounter = late.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
            lateCounter.execute("turn", 5000, 1.0, 0);
            ok &= check("js, branchement apres le 1er tour refuse", accepted(() -> lateCounter.execute("cell", cell.address(), pid)), false);
            counter.execute("turn", 5000, 1.0, 0);
            cell.set(ValueLayout.JAVA_LONG, StatementCounter.HOST_OFFSET, 100L);
            ctx.eval("js", "x = 1");
            ok &= check("js, total du lecteur = cellule + compte", reader.execute().asLong() == 100 + counter.execute().asLong(), true);
            // La lecture du total a relu la cellule et pose le point de controle a partir de ce compte
            long armed = counter.execute().asLong();
            // 4990 operations de l'hote sur 5000 : la limite tombe a quelques operations comptees
            ctx.getBindings("js").putMember("hostCall", (ProxyExecutable) args -> {
                cell.set(ValueLayout.JAVA_LONG, StatementCounter.HOST_OFFSET, 4990L);
                return 0;
            });
            // Limite a 10 operations comptees : atteinte au prochain point de controle, CHECK_INTERVAL au plus
            ok &= check("js, limite a un point de controle", stopsOnLimit(ctx, "js", "hostCall(); for (;;) {}"), true);
            long count = counter.execute().asLong();
            // Une sonde compte d'un coup les expressions de son bloc : le depassement peut aller jusqu'a ce poids
            ok &= check("js, en retard de CHECK_INTERVAL au plus (" + count + ")", count > 10 && count <= armed + StatementCounter.CHECK_INTERVAL + 16, true);
            ok &= check("js, depassement vu par exceeded", counter.execute("exceeded").asBoolean(), true);
            ok &= check("js, host refuse une fois branchee", accepted(() -> counter.execute("host", 0)), false);
        }
        return ok;
    }

    /**
     * [7] les sondes ne sont que sur les tetes de bloc (statements, fonctions, blocs de flot de controle), et un
     * bloc sans expression propre n'en a pas : chaque forme de boucle doit quand meme repasser par une sonde
     * qui compte, sinon elle tournerait sans limite.
     */
    static boolean jsLoopsStop(Engine engine) {
        boolean ok = true;
        try (Context ctx = Context.newBuilder("js").engine(engine).build()) {
            Value counter = ctx.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
            for (String code : new String[] { "for (;;) {}", "for (;;);", "while (true) {}", "while (1);", "do {} while (true)", "a: for (;;) { continue a; }",
                    "for (const x of (function* () { for (;;) yield 1; })()) {}", "for (;;) { if (false) {} }", "try { for (;;) {} } catch (e) { for (;;) {} }" }) {
                ok &= check("js, limite : " + code, limitReached(ctx, counter, "js", code, 0), true);
            }
        }
        return ok;
    }

    /**
     * [9] en Python : les operations natives de GraalPy depassent un point de controle sans lever tant que la
     * limite est loin (elles revérifient par le compteur), et levent une fois la limite atteinte.
     */
    static boolean hostCellPython(Engine engine) {
        boolean ok = true;
        long pid = ProcessHandle.current().pid();
        try (Arena arena = Arena.ofConfined(); Context ctx = Context.newBuilder("python").engine(engine).build()) {
            MemorySegment cell = arena.allocate(ValueLayout.JAVA_LONG);
            Value counter = ctx.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
            ok &= check("python, cellule branchee", accepted(() -> counter.execute("cell", cell.address(), pid)), true);
            connectPython(ctx, counter);
            counter.execute("turn", 1_000_000_000L, 1.0, 0);
            ctx.eval("python", "l = list(range(5000))");
            long before = counter.execute().asLong();
            ok &= check("python, natif au-dela d'un point de controle sans erreur", accepted(() -> ctx.eval("python", "sum(map(abs, l * 5))")), true);
            ok &= check("python, natif compte", counter.execute().asLong() - before >= 25000, true);
            cell.set(ValueLayout.JAVA_LONG, StatementCounter.HOST_OFFSET, 1_000_000_000L - counter.execute().asLong() - 100);
            ok &= check("python, natif a la limite", stopsOnLimit(ctx, "python", "sum(map(abs, l * 5))"), true);
        }
        return ok;
    }

    /**
     * [12] sous le compteur (lw_set_operations), aucun rappel de weakref pendant le tour : lance au passage du GC, a
     * un moment qui ne depend pas de l'IA, il rendait le compte d'un tour non reproductible. Mis de cote, il part a
     * l'appel de lw_run_weakref_callbacks (fin de tour de l'hote).
     */
    static boolean weakrefCallbacksDeferred(Engine engine) {
        // Les weakref restent vivantes (sinon pas de rappel) ; temoin sans compteur : le rappel part
        String code = "import weakref, gc\nclass A: pass\nran = [0]\ndef cb(r):\n    ran[0] += 1\nrefs = []\n"
            + "for k in range(20):\n    a = A()\n    refs.append(weakref.ref(a, cb))\n    del a\n    gc.collect()\n"
            + "    for i in range(100000): pass\n    if ran[0]: break\n";
        long[] ran = new long[2];
        long late = 0;
        for (int k = 0; k < 2; k++) {
            try (Context ctx = Context.newBuilder("python").engine(engine).build()) {
                Value counter = ctx.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
                Value graalpython = ctx.eval("python", "__import__('__graalpython__')");
                Value callbacks = graalpython.getMember("lw_run_weakref_callbacks");
                if (k == 0) {
                    graalpython.getMember("lw_set_operations").execute(counter);
                }
                counter.execute("turn", Long.MAX_VALUE, 1.0, 0);
                ctx.eval("python", code);
                ran[k] = ctx.eval("python", "ran[0]").asLong();
                if (k == 0) {
                    // Fin de tour : l'hote les lance ; le fil asynchrone a pu ne pas encore vider la file du GC
                    for (int i = 0; i < 50 && late == 0; i++) {
                        ctx.eval("python", "gc.collect()");
                        try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        if (callbacks.execute(false).asBoolean()) {
                            callbacks.execute(true);
                        }
                        late = ctx.eval("python", "ran[0]").asLong();
                    }
                }
            }
        }
        return check("python, rappel de weakref differe sous le compteur (tour " + ran[0] + ", fin de tour " + late + ", temoin " + ran[1] + ")",
            ran[0] == 0 && late > 0 && ran[1] > 0, true);
    }

    /**
     * [10] temps de GC de l'isolate (execute("gc")) : en ns, croissant, et qui avance quand le guest fait
     * travailler le GC. Le guest n'a que le lecteur, qui n'a pas la commande.
     */
    static boolean gcTime(Engine engine) {
        boolean ok = true;
        try (Context ctx = Context.newBuilder("js").engine(engine).build()) {
            Value counter = ctx.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
            Value reader = ctx.getPolyglotBindings().getMember(StatementCounter.READER_BINDING_NAME);
            long before = counter.execute("gc").asLong();
            long after = before;
            // Le temps de GC est a la milliseconde : on alloue jusqu'a ce qu'il avance, 50 fois au plus
            for (int i = 0; i < 50 && after == before; i++) {
                ctx.eval("js", "for (let i = 0; i < 200; i++) { let a = []; for (let j = 0; j < 100000; j++) a.push({j}); }");
                after = counter.execute("gc").asLong();
            }
            ok &= check("[10]", "gc : temps de GC qui avance (" + before + " -> " + after + " ns)", before >= 0 && after > before, true);
            ok &= check("[10]", "gc : le lecteur du guest rend son total", reader.execute("gc").asLong() == reader.execute().asLong(), true);
        }
        return ok;
    }


    /** Vrai si la commande est acceptee : ni refusee (UnsupportedMessageException), ni repondue faux (attach). */
    static boolean accepted(Supplier<Value> action) {
        try {
            Value result = action.get();
            return !result.isBoolean() || result.asBoolean();
        } catch (PolyglotException | UnsupportedOperationException e) {
            return false;
        }
    }

    static boolean stopsOnLimit(Context ctx, String lang, String code) {
        try {
            ctx.eval(lang, code);
            return false;
        } catch (PolyglotException e) {
            return String.valueOf(e.getMessage()).contains(StatementCounter.LIMIT_MESSAGE);
        }
    }

    /** Confie le compteur a GraalPy, qui compte lui-meme le code Python : sans lui, rien n'est compte. */
    static boolean connectPython(Context ctx, Value counter) {
        return ctx.eval("python", "__import__('__graalpython__').lw_set_operations").execute(counter).asBoolean();
    }

    /** Vrai si code s'arrete sur l'erreur de l'instrument, budget de 5000 operations dont host deja faites par l'hote. */
    static boolean limitReached(Context ctx, Value counter, String lang, String code, long host) {
        counter.execute("turn", 5000, 1.0, host);
        return stopsOnLimit(ctx, lang, code);
    }

    /**
     * Operations natives de code : ses operations moins celles de baseline, le meme code sur des donnees vides
     * (memes blocs, que GraalPy compte aussi dans le compteur qu'on lui confie).
     */
    static long nativePart(Context ctx, Value counter, String code, String baseline) {
        return countPython(ctx, counter, code) - countPython(ctx, counter, baseline);
    }

    /** Operations comptees pendant code Python (compteur remis a zero, sans limite). */
    static long countPython(Context ctx, Value counter, String code) {
        counter.execute("turn", Long.MAX_VALUE, 1.0, 0);
        ctx.eval("python", code);
        return counter.execute().asLong();
    }

    static boolean check(String what, Object value, Object expected) {
        return check("[7]", what, value, expected);
    }

    static boolean check(String section, String what, Object value, Object expected) {
        boolean ok = String.valueOf(value).equals(String.valueOf(expected));
        System.out.println(section + " " + (ok ? "OK" : "KO") + ": " + what + " -> " + value + (ok ? "" : " (attendu " + expected + ")"));
        return ok;
    }

    static Engine newIsolateEngine(String lang, boolean withCounter) {
        return newIsolateEngine(lang, withCounter, Map.of());
    }

    static Engine newIsolateEngine(String lang, boolean withCounter, Map<String, String> options) {
        Engine.Builder b = Engine.newBuilder(lang)
                .allowExperimentalOptions(true)
                .option("engine.SpawnIsolate", "true")
                .option("engine.MaxIsolateMemory", "1024MB")
                .options(options);
        if (withCounter) {
            b.option("lw-statement-counter", "true");
        }
        return b.build();
    }

    /**
     * [7] plafonds des patches graaljs/graalpython : le calcul trop gros est refuse (exception dont le
     * message contient {@code expected}) ou rendu sans travail quadratique (resultat egal a
     * {@code expected}), en quelques millisecondes.
     */
    static boolean fast(Engine engine, String lang, String code, String expected, boolean refused) {
        try (Context ctx = Context.newBuilder(lang).engine(engine).build()) {
            long t = System.nanoTime();
            String got;
            boolean threw = false;
            try {
                got = ctx.eval(lang, code).toString();
            } catch (PolyglotException e) {
                got = String.valueOf(e.getMessage());
                threw = true;
            }
            long ms = (System.nanoTime() - t) / 1_000_000;
            boolean ok = threw == refused && (refused ? got.contains(expected) : got.equals(expected)) && ms < 2_000;
            System.out.println("[7 " + lang + "] " + (ok ? "OK" : "KO") + ": " + code + " -> " + got + " (" + ms + " ms)");
            return ok;
        }
    }

    static boolean refusedFast(Engine engine, String lang, String code, String message) {
        return fast(engine, lang, code, message, true);
    }

    static boolean returnsFast(Engine engine, String lang, String code, String result) {
        return fast(engine, lang, code, result, false);
    }

    /**
     * [8] boucle native sur une taille virtuelle : l'interruption du contexte doit y atterrir. Le
     * calcul doit encore tourner a l'interruption, et finir par elle, pas par une autre erreur.
     */
    static boolean interruptible(Engine engine, String lang, String code) throws Exception {
        try (Context ctx = Context.newBuilder(lang).engine(engine).build()) {
            ctx.initialize(lang);
            AtomicReference<String> end = new AtomicReference<>("en cours");
            Thread t = new Thread(() -> {
                try {
                    ctx.eval(lang, code);
                    end.set("fini sans interruption");
                } catch (PolyglotException e) {
                    end.set(e.isInterrupted() || e.isCancelled() ? "interrompu" : "erreur : " + e.getMessage());
                }
            });
            t.setDaemon(true);
            long start = System.nanoTime();
            t.start();
            Thread.sleep(300);
            boolean runningAtInterrupt = t.isAlive();
            boolean ok;
            try {
                ctx.interrupt(Duration.ofSeconds(5));
                t.join(5_000);
                ok = runningAtInterrupt && !t.isAlive() && "interrompu".equals(end.get());
            } catch (TimeoutException e) {
                ok = false;
            }
            System.out.println("[8 " + lang + "] " + (ok ? "OK" : "KO") + ": " + code + " -> " + end.get() + " en "
                    + (System.nanoTime() - start) / 1_000_000 + " ms");
            if (!ok) {
                ctx.close(true);
            }
            return ok;
        }
    }

    public static void main(String[] args) throws Exception {
        int failures = 0;
        System.out.println("=== Gate 2 : lecture hote du StatementCounter sous isolate (via bindings) ===");

        try (Engine engine = newIsolateEngine("js", true)) {
            System.out.println("[1] instruments = " + engine.getInstruments().keySet());
            Instrument instr = engine.getInstruments().get(StatementCounter.ID);
            if (instr == null) { System.out.println("FAIL [1]: instrument absent"); System.exit(1); }

            long run1, run2;
            try (Context ctx = Context.newBuilder("js").engine(engine).build()) {
                Value counter = ctx.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
                if (counter == null) { System.out.println("FAIL [2]: binding absent"); System.exit(1); }
                System.out.println("[2] OK: binding present, executable=" + counter.canExecute());
                run1 = count(ctx, counter, "js", LOOP);
            }
            try (Context ctx = Context.newBuilder("js").engine(engine).build()) {
                run2 = count(ctx, ctx.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME), "js", LOOP);
            }
            boolean deterministic = run1 == run2 && run1 > 0;
            System.out.println("[3] run1=" + run1 + " run2=" + run2 + (deterministic ? " -> DETERMINISTE" : " -> KO"));
            if (!deterministic) failures++;

            if (!countsPerContext(engine, "js", LOOP)) failures++;
            if (!jsLoopsStop(engine)) failures++;

            try (Context ctx = Context.newBuilder("js").engine(engine).build()) {
                Value counter = ctx.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
                // [4] cout d'une lecture a travers la frontiere
                counter.execute();
                long t0 = System.nanoTime();
                long sink = 0;
                for (int i = 0; i < 10_000; i++) sink += counter.execute().asLong();
                long perRead = (System.nanoTime() - t0) / 10_000;
                System.out.println("[4] cout lecture compteur ~" + perRead + " ns/lecture (sink=" + sink + ")");

                // [5] overhead du comptage (instrument actif car binding lu)
                ctx.eval(Source.create("js", LOOP)); // warmup
                long t1 = System.nanoTime();
                for (int i = 0; i < 20; i++) ctx.eval(Source.create("js", LOOP));
                System.out.println("[5] avec instrument actif: " + ((System.nanoTime() - t1) / 20 / 1000) + " us/eval");
            }

            // [6] memoire retenue par le contexte (System.usedRAM) : lue par l'hote, puis depuis un
            // appel guest -> hote (le cas reel : l'IA lit System.usedRAM pendant son tour).
            try (Context ctx = Context.newBuilder("js").engine(engine).build()) {
                Value heap = ctx.getPolyglotBindings().getMember(StatementCounter.HEAP_BINDING_NAME);
                if (heap == null) { System.out.println("FAIL [6]: binding " + StatementCounter.HEAP_BINDING_NAME + " absent"); System.exit(1); }
                long before = heap.execute().asLong();
                ctx.eval(Source.create("js", "globalThis.keep = []; for (var i = 0; i < 5000000; i++) keep.push(i); keep.length"));
                long t0 = System.nanoTime();
                long after = heap.execute().asLong();
                long us = (System.nanoTime() - t0) / 1000;
                ctx.getBindings("js").putMember("measure", (ProxyExecutable) a -> heap.execute().asLong());
                long nested = ctx.eval(Source.create("js", "measure()")).asLong();
                long stopped = heap.execute(1_000_000L).asLong();
                boolean ok = after - before > 15_000_000 && nested >= after - 1_000_000 && stopped > 1_000_000 && stopped < after;
                if (!ok) failures++;
                System.out.println("[6] " + (ok ? "OK" : "KO") + ": retenu avant=" + before + " apres=" + after + " (" + us
                        + " us) depuis le guest=" + nested + " arrete a 1 Mo=" + stopped);
            }
        }

        // [3b] aussi en Python (tags poses par patches/graalpython.patch)
        try (Engine engine = newIsolateEngine("python", true)) {
            if (!countsPerContext(engine, "python", PY_LOOP)) failures++;
        }

        // [5b] baseline : engine isolate SANS l'option -> instrument inactif
        try (Engine engine = newIsolateEngine("js", false);
             Context ctx = Context.newBuilder("js").engine(engine).build()) {
            ctx.eval(Source.create("js", LOOP)); // warmup
            long t1 = System.nanoTime();
            for (int i = 0; i < 20; i++) ctx.eval(Source.create("js", LOOP));
            System.out.println("[5b] sans instrument (option non posee): "
                    + ((System.nanoTime() - t1) / 20 / 1000) + " us/eval");
        }

        // [7] [8] plafonds des entiers et boucles natives interruptibles (patches Leek Wars)
        try (Engine engine = newIsolateEngine("js", true)) {
            // [7] limite de l'instrument : en JS aussi, la boucle s'arrete, meme attrapee
            try (Context ctx = Context.newBuilder("js").engine(engine).build()) {
                Value counter = ctx.getPolyglotBindings().getMember(StatementCounter.BINDING_NAME);
                for (String code : new String[] { "for (;;) {}", "try { for (;;) {} } catch (e) { for (;;) {} }" }) {
                    if (!check("js, limite : " + code, limitReached(ctx, counter, "js", code, 0), true)) failures++;
                }
            }
            if (!refusedFast(engine, "js", "3n ** 60000000n", "Maximum BigInt size exceeded")) failures++;
            if (!refusedFast(engine, "js", "1n << 100000000n", "Maximum BigInt size exceeded")) failures++;
            if (!refusedFast(engine, "js", "BigInt('9'.repeat(5000000))", "Maximum BigInt size exceeded")) failures++;
            if (!refusedFast(engine, "js", "eval('x;'.repeat(600000))", "Source too long to evaluate")) failures++;
            if (!refusedFast(engine, "js", "new Function('x;'.repeat(600000))", "Source too long to evaluate")) failures++;
            if (!interruptible(engine, "js", "Array.prototype.indexOf.call({length: 2**53 - 1}, 1)")) failures++;
            if (!interruptible(engine, "js", "Array.prototype.shift.call({length: 2**53 - 1})")) failures++;
            if (!returnsFast(engine, "js", "Number('0x' + 'f'.repeat(1000000))", "Infinity")) failures++;
            if (!returnsFast(engine, "js", "Number('0x' + '0'.repeat(30000) + '1')", "1")) failures++;
            if (!returnsFast(engine, "js", "1n == '9'.repeat(30000)", "false")) failures++;
            if (!returnsFast(engine, "js", "BigInt('0b' + '1'.repeat(30000)).toString(2).length", "30000")) failures++;
            if (!returnsFast(engine, "js", "eval('0b' + '1'.repeat(30000) + 'n').toString(2).length", "30000")) failures++;
            if (!hostCell(engine)) failures++;
            if (!gcTime(engine)) failures++;
        }
        try (Engine engine = newIsolateEngine("python", true)) {
            if (!refusedFast(engine, "python", "3 ** 60000000", "integer too large")) failures++;
            if (!refusedFast(engine, "python", "import math; math.factorial(10 ** 6)", "integer too large")) failures++;
            if (!refusedFast(engine, "python", "pow(7, 3 ** 20000 + 1, 3 ** 20000 + 1)", "integer too large")) failures++;
            if (!refusedFast(engine, "python", "int('f' * 4000000, 16)", "integer too large")) failures++;
            if (!interruptible(engine, "python", "max(iter(range(10 ** 10)))")) failures++;
            if (!interruptible(engine, "python", "sum(range(10 ** 12))")) failures++;
            if (!refusedFast(engine, "python", "exec('x = 0x' + 'f' * 1000000)", "integer literal too large")) failures++;
            // Attentes interdites (LwNoWait) : refusees tout de suite, chemins sans attente inchanges.
            String wait = "waiting is not allowed in Leek Wars";
            if (!refusedFast(engine, "python", "import time; time.sleep(5)", wait)) failures++;
            if (!refusedFast(engine, "python", "import threading; threading.Event().wait(5)", wait)) failures++;
            if (!refusedFast(engine, "python", "import threading; l = threading.Lock(); l.acquire(); l.acquire()", wait)) failures++;
            if (!refusedFast(engine, "python", "import _queue; _queue.SimpleQueue().get(True, 5)", wait)) failures++;
            if (!refusedFast(engine, "python", "import _queue; _queue.SimpleQueue().get()", wait)) failures++;
            if (!refusedFast(engine, "python", "import os; r, w = os.pipe(); os.read(r, 1)", wait)) failures++;
            if (!refusedFast(engine, "python", "import os; r, w = os.pipe(); [os.write(w, b'x' * 100000) for _ in range(20)]", wait)) failures++;
            if (!returnsFast(engine, "python", "(lambda p: (__import__('os').write(p[1], b'xy'), len(__import__('os').read(p[0], 5)))[1])(__import__('os').pipe())", "2")) failures++;
            if (!returnsFast(engine, "python", "(lambda l: (l.acquire(), l.acquire(True, 0))[1])(__import__('threading').Lock())", "false")) failures++;
            if (!returnsFast(engine, "python", "(lambda l: [l.acquire() for _ in range(3)][-1])(__import__('threading').RLock())", "true")) failures++;
            if (!returnsFast(engine, "python", "(lambda q: (q.put(7), q.get(True, 5))[1])(__import__('_queue').SimpleQueue())", "7")) failures++;
            if (!returnsFast(engine, "python", "(lambda e: (e.set(), e.wait(5))[1])(__import__('threading').Event())", "true")) failures++;
            // [7] operations natives (PythonContext.lwCharge) dans le compteur de l'instrument, et sa limite
            if (!nativeOperations(engine)) failures++;
            if (!hostCellPython(engine)) failures++;
            if (!weakrefCallbacksDeferred(engine)) failures++;
            if (!returnsFast(engine, "python", "hasattr(__import__('__graalpython__'), 'time_millis')", "false")) failures++;
        }

        System.out.println("=== fin Gate 2 ===");
        // Code de sortie = verdict.
        if (failures > 0) System.exit(1);
    }
}
