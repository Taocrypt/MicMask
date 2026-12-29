#!/usr/bin/env python3
# GPT-SoVITS v2ProPlus 端侧建音色模型导出（MicMask GsvVoices 用）。
# 用法：GSV_SRC=<GPT-SoVITS 仓库根> GSV_W=<lj1995/GPT-SoVITS 权重目录> python3 tools/gsv_export_refmodels.py all <测试 wav> <输出目录>
#   需要 torch / transformers<5 / onnx / onnxruntime / einops / soundfile / scipy。
#   权重目录里要有 chinese-hubert-base/、sv/pretrained_eres2netv2w24s4ep4.ckpt、v2Pro/s2Gv2ProPlus.pth。
#   导出后把权重转成 fp16 存储（加载时 Cast 回 fp32 计算，与 fp32 逐码一致；int8 动态量化会让 codes 只对上约 4 成，不可用）。
# 上游 GPT-SoVITS 为 MIT 许可；本脚本只调用其模块，不复制代码。
# 导出 GSV v2ProPlus 端侧建音色用的两个 ONNX：
#   gsv_ssl_codes.onnx : wav16k [1,N]（已在末尾补 0.3 s 静音）-> prompt codes [1,T] int64
#                        = chinese-hubert-base last_hidden_state -> ssl_proj(Conv1d 768,768,k2,s2) -> RVQ(1 层 1024) argmin
#   gsv_sv.onnx        : kaldi fbank [1,T,80]（不减均值）-> sv_emb [1,20480]  = ERes2NetV2(w24s4).forward3
# 与上游 GPT_SoVITS/inference_webui.py get_tts_wav 的参考音频流程逐项对齐，并用上游模块对拍。
import sys, os, json
import numpy as np, torch
torch.set_num_threads(2)
GSV = os.environ["GSV_SRC"]
sys.path.insert(0, f"{GSV}/GPT_SoVITS"); sys.path.insert(0, f"{GSV}/GPT_SoVITS/eres2net"); sys.path.insert(0, GSV)
W = os.environ["GSV_W"]; OUT = sys.argv[3] if len(sys.argv) > 3 else "out"; os.makedirs(OUT, exist_ok=True)
what = sys.argv[1] if len(sys.argv) > 1 else "all"

class SslCodes(torch.nn.Module):
    def __init__(self, hubert, proj, codebook):
        super().__init__(); self.hubert = hubert; self.proj = proj
        self.register_buffer("cb", codebook)                      # [1024, 768]
        self.register_buffer("cb2", (codebook ** 2).sum(1))      # [1024]
    def forward(self, wav):
        h = self.hubert(wav)["last_hidden_state"].transpose(1, 2)  # [1,768,T]
        x = self.proj(h)[0].transpose(0, 1)                         # [T',768]
        d = (x ** 2).sum(1, keepdim=True) - 2 * x @ self.cb.t() + self.cb2[None, :]
        return torch.argmin(d, dim=1)[None, :]                     # [1,T']

def load_s2():
    d = torch.load(f"{W}/v2Pro/s2Gv2ProPlus.pth", map_location="cpu", weights_only=False)
    sd = d["weight"] if "weight" in d else d
    return sd

if what in ("all", "ssl"):
    from transformers import HubertModel
    from module.quantize import ResidualVectorQuantizer
    hub = HubertModel.from_pretrained(f"{W}/chinese-hubert-base").float().eval()
    sd = load_s2()
    proj = torch.nn.Conv1d(768, 768, 2, stride=2)
    proj.load_state_dict({k[len("ssl_proj."):]: v.float() for k, v in sd.items() if k.startswith("ssl_proj.")})
    q = ResidualVectorQuantizer(dimension=768, n_q=1, bins=1024)
    q.load_state_dict({k[len("quantizer."):]: v.float() for k, v in sd.items() if k.startswith("quantizer.")}, strict=False)
    q.eval()
    cb = sd["quantizer.vq.layers.0._codebook.embed"].float()
    m = SslCodes(hub, proj, cb).eval()
    # 对拍：上游 extract_latent 路径
    import soundfile as sf, scipy.signal as ss
    wav, sr = sf.read(sys.argv[2] if len(sys.argv) > 2 else "test.wav", dtype="float32")
    if wav.ndim > 1: wav = wav.mean(1)
    w16 = ss.resample_poly(wav, 16000, sr).astype(np.float32) if sr != 16000 else wav
    w16 = np.concatenate([w16, np.zeros(9600, np.float32)])
    x = torch.from_numpy(w16)[None]
    with torch.no_grad():
        ssl = hub(x)["last_hidden_state"].transpose(1, 2)
        ref = q(proj(ssl))[1].transpose(0, 1)[0, 0]
        mine = m(x)[0]
    print("codes", ref.shape, "agree", (ref == mine).float().mean().item())
    torch.onnx.export(m, (x,), f"{OUT}/gsv_ssl_codes.onnx", input_names=["wav16k"], output_names=["codes"],
                      dynamic_axes={"wav16k": {1: "n"}, "codes": {1: "t"}}, opset_version=17, dynamo=False)
    import onnxruntime as ort
    s = ort.InferenceSession(f"{OUT}/gsv_ssl_codes.onnx", providers=["CPUExecutionProvider"])
    oc = s.run(None, {"wav16k": w16[None]})[0][0]
    print("onnx agree", (oc == ref.numpy()).mean(), "len", len(oc))
    np.save(f"{OUT}/ref_codes.npy", ref.numpy())

if what in ("all", "sv"):
    from ERes2NetV2 import ERes2NetV2
    import kaldi as Kaldi
    st = torch.load(f"{W}/sv/pretrained_eres2netv2w24s4ep4.ckpt", map_location="cpu", weights_only=False)
    em = ERes2NetV2(baseWidth=24, scale=4, expansion=4); em.load_state_dict(st); em.eval()
    class Sv(torch.nn.Module):
        def __init__(s, e): super().__init__(); s.e = e
        def forward(s, feat): return s.e.forward3(feat)
    sv = Sv(em).eval()
    import soundfile as sf, scipy.signal as ss
    wav, sr = sf.read(sys.argv[2] if len(sys.argv) > 2 else "test.wav", dtype="float32")
    if wav.ndim > 1: wav = wav.mean(1)
    w16 = ss.resample_poly(wav, 16000, sr).astype(np.float32) if sr != 16000 else wav
    with torch.no_grad():
        feat = Kaldi.fbank(torch.from_numpy(w16)[None], num_mel_bins=80, sample_frequency=16000, dither=0)[None]
        ref = sv(feat)
    print("sv", ref.shape)
    torch.onnx.export(sv, (feat,), f"{OUT}/gsv_sv.onnx", input_names=["fbank"], output_names=["sv_emb"],
                      dynamic_axes={"fbank": {1: "t"}}, opset_version=17, dynamo=False)
    import onnxruntime as ort
    s = ort.InferenceSession(f"{OUT}/gsv_sv.onnx", providers=["CPUExecutionProvider"])
    o = s.run(None, {"fbank": feat.numpy()})[0]
    r = ref.numpy()
    print("onnx maxabs", np.abs(o - r).max(), "cos", float((o * r).sum() / np.linalg.norm(o) / np.linalg.norm(r)))

def fp16_weights(src, dst):
    from onnx import helper, numpy_helper, TensorProto
    import onnx
    m = onnx.load(src)
    g = m.graph
    new_init, casts = [], []
    for init in list(g.initializer):
        if init.data_type == TensorProto.FLOAT and int(np.prod(init.dims)) >= 4096:
            a = numpy_helper.to_array(init).astype(np.float16)
            h = numpy_helper.from_array(a, init.name + "_fp16")
            new_init.append(h)
            casts.append(helper.make_node("Cast", [h.name], [init.name], to=TensorProto.FLOAT, name=init.name + "_cast"))
            g.initializer.remove(init)
    g.initializer.extend(new_init)
    for i, c in enumerate(casts): g.node.insert(i, c)
    onnx.checker.check_model(m)
    onnx.save(m, dst)
    print(dst, os.path.getsize(dst) // 1048576, "MB, casts", len(casts))

for n in ("gsv_ssl_codes", "gsv_sv"):
    p = f"{OUT}/{n}.onnx"
    if os.path.exists(p):
        fp16_weights(p, f"{OUT}/{n}.f16w.onnx"); os.replace(f"{OUT}/{n}.f16w.onnx", p)
        import hashlib; print(n, os.path.getsize(p), hashlib.sha256(open(p, "rb").read()).hexdigest())
