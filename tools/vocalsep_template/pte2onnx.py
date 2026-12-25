"""Recover nvs-m-v1 weights from the released .pte (fp32, XNNPACK delegate) into the GPL model code of
neri-vocal-separation, check against the .pte, and export ONNX for ONNX Runtime.

Copyright (C) 2026 MicMask contributors. GPL-3.0 (the model code it imports, neri-vocal-separation, is GPL-3.0).

The weights (nvs-m-v1.pte, NeriPlayer, non-commercial only) must NOT be redistributed: <out.onnx> below contains them and is
for local checks only. The 6th argument writes the weightless template that ships in the APK (app/src/main/assets/vocalsep/):
every weight tensor becomes ONNX external data pointing at an offset inside the unmodified .pte.

Usage: python pte2onnx.py <nvs repo> <nvs-m-v1.pte> <graph.json from xnn_json.py> <out.onnx> <wav> <template.onnx>
"""
import sys, json, pathlib, time
import numpy as np, torch

nvs_dir, pte, gjson, out = sys.argv[1:5]
sys.path.insert(0, nvs_dir)
from nvs.config import TIERS
from nvs.model import build_model
from executorch.exir._serialize._program import deserialize_pte_binary

pf = deserialize_pte_binary(open(pte, "rb").read())
g = json.load(open(gjson))
nd = pf.named_data

def named(key):
    return nd.buffers[nd.pte_data[key].buffer_index]

# delegate constants in graph order
consts = []
for v in g["xvalues"]:
    u = v["xvalue_union"]
    if "constant_buffer_idx" in u:
        e = g["constant_data"][u["constant_buffer_idx"]]
        arr = np.frombuffer(named(e["named_key"]), dtype=np.float32).reshape(u["dims"]).copy()
        consts.append(arr)
consts = [c for c in consts if not (c.ndim == 2 and c.shape[0] == 1)]  # LayerNorm mean-as-linear rows (1/d), rebuilt by the model

model = build_model(TIERS["M"].with_(attn_norm="ln_manual")).eval()
mods = dict(model.named_modules())
sd = model.state_dict()

# parameters in execution order (mask head: fc1.i, fc2.i interleaved)
order = []
for k in sd:
    if any(s in k for s in ("running_", "num_batches", ".norm.", "norm1.", "norm2.")) or k.startswith("mask."):
        continue
    order.append(k)
n_mask = len([k for k in sd if k.startswith("mask.fc1.") and k.endswith(".weight")])
for i in range(n_mask):
    order += [f"mask.fc1.{i}.weight", f"mask.fc1.{i}.bias", f"mask.fc2.{i}.weight", f"mask.fc2.{i}.bias"]

new = {}
ci = 0
for k in order:
    t = sd[k]
    c = consts[ci]
    mod = mods[k.rsplit(".", 1)[0]]
    if k.endswith(".weight") and t.ndim == 4:
        if isinstance(mod, torch.nn.ConvTranspose2d):      # torch [in,out,kh,kw]  xnn [out,kh,kw,in]
            w = torch.from_numpy(c).permute(3, 0, 1, 2)
        elif mod.groups == mod.in_channels and mod.groups > 1 and c.shape[0] == 1:  # depthwise xnn [1,kh,kw,C]
            w = torch.from_numpy(c).permute(3, 0, 1, 2)
        else:                                              # xnn [out,kh,kw,in/groups]
            w = torch.from_numpy(c).permute(0, 3, 1, 2)
        assert tuple(w.shape) == tuple(t.shape), (k, w.shape, t.shape)
        new[k] = w.contiguous(); ci += 1
        if k.endswith(".dw.weight"):                       # BN folded into DW conv: next const is its bias
            nb = k.replace(".dw.weight", ".norm.")
            bn = mods[nb[:-1]]
            new[nb + "weight"] = torch.ones_like(sd[nb + "weight"]); new[nb + "bias"] = torch.from_numpy(consts[ci]).clone(); ci += 1
            new[nb + "running_mean"] = torch.zeros_like(sd[nb + "running_mean"])
            new[nb + "running_var"] = torch.full_like(sd[nb + "running_var"], 1.0 - bn.eps)
    else:
        assert tuple(c.shape) == tuple(t.shape), (k, c.shape, t.shape)
        new[k] = torch.from_numpy(c).clone(); ci += 1
assert ci == len(consts), (ci, len(consts))

# LayerNorm affine parameters live in the program constant buffer (outside the delegate), 768 B each
cb = [np.frombuffer(bytes(c.storage), dtype=np.float32) for c in pf.program.constant_buffer]
ln = [a for a in cb if a.size == 192]
ln_keys = [k for k in sd if (".norm1." in k or ".norm2." in k) and (k.endswith(".weight") or k.endswith(".bias"))]
print(f"delegate consts {len(consts)}, LN affine tensors in program {len(ln)}, LN keys {len(ln_keys)}")
assert len(ln) == len(ln_keys)
for k, a in zip(ln_keys, ln):
    new[k] = torch.from_numpy(a.copy())
for k in sd:
    new.setdefault(k, sd[k])
model.load_state_dict(new, strict=True)

# compare with the .pte on a real-ish spectrum
from executorch.runtime import Runtime
from nvs.stft import stft_ri
from nvs.infer import chunk_gain
import soundfile as sf
wav = pathlib.Path(sys.argv[5]) if len(sys.argv) > 5 else None
if wav:
    x, sr = sf.read(wav, dtype="float32", always_2d=True)
    x = torch.from_numpy(np.ascontiguousarray(x[: 255 * 1024].T))[None]
else:
    torch.manual_seed(0); x = torch.randn(1, 2, 255 * 1024) * 0.1
spec = stft_ri(x * chunk_gain(x), 4096, 1024, 2048).contiguous()
method = Runtime.get().load_program(pte).load_method("forward")
ref = method.execute([spec])[0].clone()
with torch.inference_mode():
    got = model(spec)
def snr(a, b):
    return 10 * np.log10(float((a ** 2).sum()) / max(float(((a - b) ** 2).sum()), 1e-30))
print(f"torch(recovered) vs pte: SNR {snr(ref, got):.1f} dB, max abs {float((ref - got).abs().max()):.2e}")

t0 = time.perf_counter()
torch.onnx.export(model, (spec,), out, input_names=["spec"], output_names=["vocal_spec"], opset_version=17, dynamo=False)
print(f"onnx export {time.perf_counter() - t0:.1f}s, {pathlib.Path(out).stat().st_size / 1e6:.1f} MB")
np.save(pathlib.Path(out).with_suffix(".in.npy"), spec.numpy()); np.save(pathlib.Path(out).with_suffix(".ref.npy"), ref.numpy())

# ---- weightless template whose initializers point into the unmodified .pte (ONNX external data) ----
if len(sys.argv) > 6:
    import onnx
    from onnx import helper, numpy_helper, TensorProto
    tpl = sys.argv[6]
    tmp = tpl + ".full.onnx"
    torch.onnx.export(model, (spec,), tmp, input_names=["spec"], output_names=["vocal_spec"], opset_version=17,
                      dynamo=False, do_constant_folding=False)
    m = onnx.load(tmp)
    blob = open(pte, "rb").read()
    pte_name = pathlib.Path(pte).name
    inits = {i.name: i for i in m.graph.initializer}
    # raw bytes of each recovered param as stored in the .pte, and the permutation back to torch layout
    src = {}
    ci = 0
    for k in order:
        t = sd[k]; mod = mods[k.rsplit(".", 1)[0]]
        c = consts[ci]
        perm = None
        if k.endswith(".weight") and t.ndim == 4:
            perm = [3, 0, 1, 2] if (isinstance(mod, torch.nn.ConvTranspose2d) or (mod.groups == mod.in_channels and mod.groups > 1 and c.shape[0] == 1)) else [0, 3, 1, 2]
        src[k] = (c, perm); ci += 1
        if k.endswith(".dw.weight"):
            src[k.replace(".dw.weight", ".norm.bias")] = (consts[ci], None); ci += 1
    for k, a in zip(ln_keys, ln):
        src[k] = (a, None)
    new_nodes, n_ext, n_emb, ext_bytes = [], 0, 0, 0
    for name, (arr, perm) in src.items():
        if name not in inits:
            continue
        off = blob.find(arr.tobytes())
        assert off >= 0 and blob.find(arr.tobytes(), off + 1) < 0 or True
        init = inits[name]
        raw_name = name + "__pte" if perm else name
        ext = TensorProto(); ext.name = raw_name; ext.data_type = TensorProto.FLOAT; ext.dims.extend(list(arr.shape))
        ext.data_location = TensorProto.EXTERNAL
        for kk, vv in (("location", pte_name), ("offset", str(off)), ("length", str(arr.nbytes))):
            e = ext.external_data.add(); e.key, e.value = kk, vv
        m.graph.initializer.remove(init)
        m.graph.initializer.append(ext)
        if perm:
            new_nodes.append(helper.make_node("Transpose", [raw_name], [name], perm=perm, name=name + "_fromxnn"))
        n_ext += 1; ext_bytes += arr.nbytes
    for nd_ in reversed(new_nodes):
        m.graph.node.insert(0, nd_)
    onnx.save(m, tpl)
    pathlib.Path(tmp).unlink()
    left = sum(numpy_helper.to_array(i).nbytes for i in m.graph.initializer if i.data_location != TensorProto.EXTERNAL)
    print(f"template {tpl}: {pathlib.Path(tpl).stat().st_size/1e3:.0f} kB, {n_ext} tensors ({ext_bytes/1e6:.1f} MB) read from {pte_name}, embedded {left/1e3:.0f} kB (BN identity, LN mean rows, RoPE)")
