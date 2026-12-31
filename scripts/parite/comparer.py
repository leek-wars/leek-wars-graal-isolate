#!/usr/bin/env python3
"""comparer.py <ancien.tsv> <nouveau.tsv> : coûts (Cout) ou opérations et résultats (Dyn) qui diffèrent."""
import collections, sys

def lire(fichier):
    lignes = collections.defaultdict(list)
    for l in open(fichier):
        c = l.rstrip('\n').split('\t')
        cle = tuple(c[:2]) if len(c) > 3 else (c[0],)
        lignes[cle].append(c[len(cle):])
    return lignes

a, b = map(lire, sys.argv[1:3])
ecarts = [k for k in sorted(a.keys() | b.keys()) if a.get(k) != b.get(k)]
for k in ecarts:
    print(*k, a.get(k), '->', b.get(k))
print(len(a.keys() & b.keys()) - sum(k in a and k in b for k in ecarts), 'identiques,', len(ecarts), 'différents')
sys.exit(bool(ecarts))
