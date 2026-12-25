"""Extract the XNNPACK delegate flatbuffer from a .pte and dump it to JSON with flatc (input for pte2onnx.py).
Usage: python xnn_json.py <pte> <out dir>   -> <out dir>/graph.json"""
import sys, pathlib, subprocess, executorch
from executorch.exir._serialize._program import deserialize_pte_binary
from executorch.backends.xnnpack.serialization.xnnpack_graph_serialize import XNNHeader
pte, out = sys.argv[1], pathlib.Path(sys.argv[2]); out.mkdir(parents=True, exist_ok=True)
pf = deserialize_pte_binary(open(pte, "rb").read())
prog = pf.program
dl = prog.execution_plan[0].delegates
assert len(dl) == 1, len(dl)
d = dl[0]
print("delegate", d.id, d.processed.location, d.processed.index)
blob = bytes(prog.backend_delegate_data[d.processed.index].data) if d.processed.location.name == "INLINE" else None
if blob is None:
    raise SystemExit("segment delegate not handled")
h = XNNHeader.from_bytes(blob[:XNNHeader.EXPECTED_LENGTH])
fb = blob[h.flatbuffer_offset:h.flatbuffer_offset + h.flatbuffer_size]
(out / "graph.bin").write_bytes(fb)
base = pathlib.Path(list(executorch.__path__)[0])
flatc = base / "data/bin/flatc"; schema = base / "backends/xnnpack/serialization/schema.fbs"
subprocess.check_call([str(flatc), "--json", "--strict-json", "--raw-binary", "-o", str(out), str(schema), "--", str(out / "graph.bin")])
print("ok", list(out.iterdir()))
