import functools
A = 1 + 2
B = -5
def f1(a, b): a, b = b, a; return a
def f2(): a, b = 1, 2; c, d = [1, 2]; e, g = [1, -2]; h, i = (3, A); return a
def f3(x): return x is None or x is not None and not (x in (1, 2)) and x not in [1, 2, 3]
def f4(x):
    if x is None: return 1
    while x is not None: x = None
    if not x is None: pass
    return [y for y in range(3) if y is not None]
def f5():
    for i in range(3): pass
    for i, j in [(1, 2), (3, 4)]: pass
    for (i, (j, k)) in []: pass
    for z in [1, -2, 3]: pass
    for z in {1, 2}: pass
    for z in (1, (2, -3), 'a'): pass
    for A.b in []: pass
def f6(x): return "%s" % (x,) + "%r" % ('a',) + "%s" % (-1,) + "%d" % (x,) + "%s %s" % (x, 1)
def f7(): return (1, 2, (3, 4), -1, 2 ** 3, 'a' * 3, 'abc'[1], (1, 2)[0], ~1, not 1, 1j + 2, b'a' + b'b')
def f8(): return [1, 2], [-1, 2], [1, (2, 3)], {1, 2}, {1: -2}, [], (), {}
class C:
    x: int = -1
    __slots__ = ()
    def m(self): return super().__init__()
    def n(self): return super().m(1, 2, k=3) if self else super().x
    def o(self): y = super(C, self).m; return super(C, self).m(1)
    def p(self, *a, **k): return self.m(*a, **k), self.m(1), self.m(k=1), self.p(1, **k, z=2)
def f9(p):
    match p:
        case 1 | -2: return 1
        case 1 + 2j: return 2
        case [a, b, *c] if not a: return a
        case [a, b] if a is None: return b
        case {'k': v, -1: w, A.b: z, **r} if v > 1: return v
        case C(x=1, y=q) if q: return q
        case str() as s: return s
        case None | True: return 3
        case A.b.c: return 4
        case (1, _): return 5
        case _: return 6
def f10(x):
    def g():
        a = yield 1
        b = (yield) + 2
        yield from [1, 2]
        for i in range(3):
            c, d = (yield i), 1
        return a
    return [i for i in g() if i if i > 1 for j in range(i)], {k: v for k, v in []}, {i for i in ()}, (i for i in g() if i)
def f11(a):
    del a[0], a
    x = 1; del x
    pass
    -1
    (1, 2)
    1 + 1
    "doc"
    global A
    assert A, "m" + 'n'
    assert (A)
    try:
        raise ValueError("x")
    except (ValueError, TypeError) as e:
        return 1
    except KeyError: pass
    except: pass
    else: x = 1
    finally:
        for q in (1,):
            continue
def f12(x, y=1 + 2, *z, k=-1):
    x += 1; x.a += 2; x[1:2] -= 3; x[-1] *= 2
    x = y = z = 0
    a, *b = z
    if (n := x + 1) > 1 and n < 5 < 6 <= 7 is None: return n
    return 1 if x else -2 if not y else 3
def f13(x): return f"{x}", f"{x!r:>{y}}", f"a{x}b{1 + 2}", 'a' 'b', f"{x:.2f}"
def f14(*a):
    with open('x') as f, open('y') as (g, h): pass
    return lambda x, y=2: x + y, __debug__, (__debug__, 1), x[1:2], x[1:2, ::3], x[...], x < y < z, not (x < y), not not x
@functools.lru_cache(maxsize=None)
def f15(n: int) -> 'int': return n if n < 2 else f15(n - 1) + f15(n - 2)
async def f16(x):
    async for i in x: pass
    async with x as y: pass
    return [i async for i in x], await x
type Alias = int | None
def f17[T: int](x: T) -> T: return x
class D[T]: pass
def f18():
    try: pass
    except* ValueError as e: pass
    while True:
        if 1: break
    else: return 2
    return 1 << 10, 10 // 3, 7 % 3, 1.5 * 2, 'a' + 'b', "x" % (), 2 ** 200, 'a' * 10000
def y1(): a = yield 1
def y2(): b = (yield) + 2
def y3(): yield from [1, 2]
def y4():
    for i in [1]: yield i
def y5():
    c, d = (yield 3), 1
def y6():
    c, d = (yield 3), x
def y7():
    for i in [1]: c = (yield i)
def y8():
    x = yield from [1, 2]
def y9():
    [1, (yield 2)]
def y10(x):
    match x:
        case 1: yield 1
        case 2: yield 2
        case _: yield 3
def y11(x):
    if x: yield 1
    elif 2: yield 2
    else: yield 3
def y12():
    a, b, c = 1, (yield 2), (yield 3)
def y13():
    super().f((yield 1))
def y14():
    try: yield 1
    except ValueError: yield 2
    except TypeError: yield 3
    finally: yield 4
def y15(): yield
def y16(x): return x is None and (yield 1)
def y17():
    if (yield 1) is None: pass
def y18():
    while not (yield 1) is None: pass
def y19():
    x = not (yield 1) in [1]
def y20():
    if not (yield 1) == 2: pass
class Y:
    def y21(self): super(Y, (yield 1)).f((yield 2))
    def y22(self): return super(Y, (yield 1)).x
def y23(p):
    match p:
        case 1 if not (yield 1): pass
        case 2 if (yield 1) is not None: pass
        case 3: x = "%s" % ((yield 1),)
