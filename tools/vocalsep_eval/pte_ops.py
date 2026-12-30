"""统计 .pte：执行计划里的算子、XNNPACK 委托数、委托内 XNN 节点类型与数据类型（只读结构，不导出权重）。用法：pte_ops.py X.pte"""
import sys, collections, json, subprocess, pathlib, tempfile, executorch
from executorch.exir._serialize._program import deserialize_pte_binary
from executorch.backends.xnnpack.serialization.xnnpack_graph_serialize import XNNHeader
raw = open(sys.argv[1], "rb").read()
pf = deserialize_pte_binary(raw)
prog = pf.program
ep = prog.execution_plan[0]
print("operators(non-delegated):", [o.name for o in ep.operators])
print("chains/instructions:", len(ep.chains[0].instructions), "delegates:", len(ep.delegates))
base = pathlib.Path(list(executorch.__path__)[0]); flatc = base / "data/bin/flatc"; schema = base / "backends/xnnpack/serialization/schema.fbs"
nodes = collections.Counter(); dtypes = collections.Counter(); nvals = 0
segs = getattr(pf, "mutable_data", None)
for i, d in enumerate(ep.delegates):
    loc = d.processed.location.name
    if loc == "INLINE":
        blob = bytes(prog.backend_delegate_data[d.processed.index].data)
    else:
        seg = prog.segments[d.processed.index]
        off = pf.segment_base_offset if hasattr(pf, "segment_base_offset") else None
        blob = None
        if hasattr(pf, "segments"):
            blob = bytes(pf.segments[d.processed.index]) if not isinstance(pf.segments, dict) else None
        if blob is None: print("segment delegate", i, seg.offset, seg.size); continue
    h = XNNHeader.from_bytes(blob[:XNNHeader.EXPECTED_LENGTH])
    fb = blob[h.flatbuffer_offset:h.flatbuffer_offset + h.flatbuffer_size]
    with tempfile.TemporaryDirectory() as t:
        p = pathlib.Path(t); (p / "g.bin").write_bytes(fb)
        subprocess.check_call([str(flatc), "--json", "--strict-json", "--raw-binary", "-o", t, str(schema), "--", str(p / "g.bin")], stdout=subprocess.DEVNULL)
        g = json.loads((p / "g.json").read_text())
    for n in g["xnodes"]: nodes[n["xnode_union_type"]] += 1
    for v in g["xvalues"]:
        nvals += 1
        u = v.get("xvalue_union", {}); dtypes[(v["xvalue_union_type"], u.get("tensor_value", u).get("datatype", "?") if isinstance(u, dict) else "?")] += 1
print("xnn nodes:", sum(nodes.values()), dict(nodes.most_common()))
print("xnn values:", nvals, dict(dtypes.most_common()))
