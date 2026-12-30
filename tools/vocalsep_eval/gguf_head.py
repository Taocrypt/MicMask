"""只读 GGUF 头（元数据 + 张量目录），不需要整份文件。用法：gguf_head.py HEAD.bin"""
import struct, sys, collections
b = open(sys.argv[1], "rb").read(); o = 0
def rd(f):
    global o; v = struct.unpack_from(f, b, o); o += struct.calcsize(f); return v[0] if len(v) == 1 else v
def s():
    n = rd("<Q"); global o; v = b[o:o+n].decode("utf-8", "replace"); o += n; return v
T = {0:"<B",1:"<b",2:"<H",3:"<h",4:"<I",5:"<i",6:"<f",7:"<?",10:"<Q",11:"<q",12:"<d"}
def val(t):
    if t == 8: return s()
    if t == 9:
        et = rd("<I"); n = rd("<Q"); return [val(et) for _ in range(n)]
    return rd(T[t])
assert b[:4] == b"GGUF"; o = 4
ver = rd("<I"); nt = rd("<Q"); nkv = rd("<Q")
print("version", ver, "tensors", nt, "kv", nkv)
for _ in range(nkv):
    k = s(); t = rd("<I"); v = val(t)
    print(" kv", k, (v if not isinstance(v, list) or len(v) < 12 else f"[list {len(v)}]"))
types = collections.Counter(); tot = 0; ex = []
GT = {0:"F32",1:"F16",8:"Q8_0",24:"I8",26:"I32",30:"BF16"}
for i in range(nt):
    n = s(); nd = rd("<I"); dims = [rd("<Q") for _ in range(nd)]; t = rd("<I"); off = rd("<Q")
    c = 1
    for d in dims: c *= d
    types[GT.get(t, t)] += c; tot += c
    if i < 8 or i % 400 == 0: ex.append((n, dims, GT.get(t, t), off))
print("params total", tot, dict(types))
for e in ex: print(" ", e)
