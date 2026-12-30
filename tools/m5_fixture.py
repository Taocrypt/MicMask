#!/usr/bin/env python3
"""M5 Lite 对拍数据（core/src/test 的 M5TokenizerTest / M5EngineTest 用）。

  tok   官方 tokenizer.json（HuggingFace tokenizers 0.22）的编码结果 → core/src/test/resources/m5_tok_fixture.json
  synth 参照实现（numpy + onnxruntime，噪声用与 Kotlin M5Noise 相同的 SplitMix64）合成几句，
        写 <out>/m5_synth_fixture.json（提示词 id、逐帧码）+ <out>/<case>.f32（PCM，小端 float32）

用法：
  python3 tools/m5_fixture.py tok   --official <ASLP-lab/M5-TTS-50M-ONNX 目录>
  python3 tools/m5_fixture.py synth --official <官方目录> --lite <M5 Lite 目录> --voice voice_cache.npz --out <目录> [--threads 4]

流程按模型文件的输入输出与 manifest / codec_cached.json 独立实现（上游代码仓库无 LICENSE，只读过流程，没有照抄）。
解码口径与上游 --stream 相同：参考码只留最后 8 帧作左上下文，先攒 4 帧、之后每 4 帧解一次，留 100 ms 尾巴，结尾的 100 ms 丢掉。
"""
import argparse, json, os, sys
import numpy as np

CB, V, HOP = 16, 2051, 1920
REF_TEXT = "诶，你今天有空吗？我们能不能聊聊这件事啊？"
TOK_CASES = [
    "傍晚的风从山口吹过来，远处的云慢慢染成了金色。", "The evening wind is blowing softly over the hills.",
    "I'm sure they'll say we've done it, isn't it? 'S 'T", "2026年12月30日，气温-3.5℃，价格¥1234567。", "12345678 和 3.14159",
    "iPhone 15 Pro Max 发布了", "e-mail: test@example.com", "https://hf-mirror.com/watertang/M5", "C:\\Users\\a\\b.txt",
    "a  b   c    d", "end with spaces   ", "   leading", "line1\nline2\r\n\n  line3", "tab\there", "emoji 😀👍🏽 and ✨",
    "日本語のテキストと한국어", "Ünïcödé çäfé naïve", "“引号”‘单引号’《书名》——破折号……", "混合English和中文mixed",
    "<\u200b|caption_begin|><\u200b|caption_end|><\u200b|accent_begin|><\u200b|accent_end|><\u200b|speaker_start|>None"
    "<\u200b|speaker_end|><\u200b|lang_begin|>Chinese<\u200b|lang_end|>" + REF_TEXT + "你好世界。",
    "<\u200b|lang_begin|>English<\u200b|lang_end|>Hello there!", "ſ's long s", "  ", "",
]
CORPUS = {
    "zh_short": ("Chinese", "傍晚的风从山口吹过来，远处的云慢慢染成了金色。"),
    "en_short": ("English", "The evening wind is blowing softly over the hills."),
}
M1 = (1 << 64) - 1


def splitmix_exp(state, n):
    """返回 (新状态, n 个 float32 指数噪声)：与 Kotlin M5Noise 逐位相同"""
    k = np.arange(1, n + 1, dtype=np.uint64)
    with np.errstate(over="ignore"):
        z = np.uint64(state) + k * np.uint64(0x9E3779B97F4A7C15)
        z = (z ^ (z >> np.uint64(30))) * np.uint64(0xBF58476D1CE4E5B9)
        z = (z ^ (z >> np.uint64(27))) * np.uint64(0x94D049BB133111EB)
        z = z ^ (z >> np.uint64(31))
    u = (z >> np.uint64(11)).astype(np.float64) * (1.0 / (1 << 53))
    e = (-np.log(1.0 - u)).astype(np.float32)
    return (state + n * 0x9E3779B97F4A7C15) & M1, np.maximum(e, np.finfo(np.float32).tiny)


def cond(added, text, lang):
    n = {t.replace("\u200b", "").strip("<|>"): t for t in added}
    return (n["caption_begin"] + n["caption_end"] + n["accent_begin"] + n["accent_end"] + n["speaker_start"] + "None" + n["speaker_end"]
            + n["lang_begin"] + lang + n["lang_end"] + text)


def tok_main(a):
    from tokenizers import Tokenizer
    import tokenizers
    tok = Tokenizer.from_file(f"{a.official}/tokenizer.json")
    out = [{"text": t, "ids": tok.encode(t).ids} for t in TOK_CASES]
    dst = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../core/src/test/resources/m5_tok_fixture.json")
    json.dump({"tokenizers": tokenizers.__version__, "cases": out}, open(dst, "w"), ensure_ascii=False, indent=0)
    print("wrote", dst, len(out))


def synth_main(a):
    import onnxruntime as ort, onnx
    from onnx import numpy_helper
    from tokenizers import Tokenizer
    tok = Tokenizer.from_file(f"{a.official}/tokenizer.json")
    added = [t["content"] for t in json.load(open(f"{a.official}/tokenizer.json"))["added_tokens"]]
    q = np.memmap(f"{a.lite}/text_embeddings.qint8.bin", np.uint8, "r"); _, rows, cols = np.frombuffer(q[4:16], "<u4")
    tsc = np.frombuffer(q, np.float32, rows, 16); tw = np.frombuffer(q, np.int8, rows * cols, 16 + 4 * rows).reshape(rows, cols)
    m = onnx.load(f"{a.lite}/depth_frame.onnx"); it = {i.name: i for i in m.graph.initializer}
    aq = numpy_helper.to_array(it["audio_embeddings.weight__qint8"]); asc = numpy_helper.to_array(it["audio_embeddings.weight__scale16"]).astype(np.float32)
    del m, it
    so = ort.SessionOptions(); so.intra_op_num_threads = a.threads; so.inter_op_num_threads = 1
    so.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL; so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    so.add_session_config_entry("session.intra_op.allow_spinning", "0"); so.add_session_config_entry("session.inter_op.allow_spinning", "0")
    S = lambda n: ort.InferenceSession(f"{a.lite}/{n}.onnx", so, providers=["CPUExecutionProvider"])
    bb, dp, cd = S("backbone"), S("depth_frame"), S("codec_decoder_cached")
    cm = json.load(open(f"{a.lite}/codec_cached.json"))
    prompt = np.load(a.voice)["codes"].astype(np.int64)
    res = {"ref_text": REF_TEXT, "voice_codes": prompt.reshape(-1).tolist(), "seed": a.seed, "threads": a.threads, "ort": ort.__version__, "cases": []}
    os.makedirs(a.out, exist_ok=True)
    for name, (lang, text) in CORPUS.items():
        ids = np.array(tok.encode(cond(added, REF_TEXT + text, lang)).ids)
        temb = tw[ids].astype(np.float32) * tsc[ids][:, None]
        rows_ = prompt + 1 + np.arange(CB) * V
        pre = (aq[rows_].astype(np.float32) * asc[rows_]).sum(1)
        hidden = np.concatenate((temb, pre), 0)[None].astype(np.float32)
        past = np.empty((8, 2, 1, 2, 0, 64), np.float32); L = hidden.shape[1]; pos = np.arange(L, dtype=np.int64)[None]
        state = a.seed & M1
        cst = dict(off=0, past=np.zeros((cm["layers"], 2, 1, cm["kv_heads"], 0, cm["head_dim"]), np.float32),
                   st=[np.zeros(x["shape"], np.float32) for x in cm["states"]])
        def cdec(c):
            c = np.ascontiguousarray(c.T[None], np.int64)
            pcm, cst["past"], *cst["st"] = cd.run(None, dict(zip(cm["inputs"], [c, np.array([cst["off"]], np.int64), cst["past"], *cst["st"]])))
            cst["off"] += c.shape[-1]; return pcm.reshape(-1)
        gen = []; out = []; pending = np.empty(0, np.float32); decoded = 0; P = len(prompt); cstart = max(0, P - 8)
        def decode_new():
            nonlocal decoded
            cs = cstart + cst["off"]
            newc = np.concatenate((prompt[cs:], np.array(gen[max(cs, P) - P:], np.int64).reshape(-1, CB)), 0)
            pcm = np.concatenate([cdec(newc[i:i + 4]) for i in range(0, len(newc), 4)])
            r = pcm[(P + decoded - cs) * HOP:]; decoded = len(gen); return r
        for i in range(min(500, 2048 - L)):
            last, past = bb.run(None, dict(hidden=hidden, positions=pos, past=past))
            state, noise = splitmix_exp(state, CB * V)
            c, hidden = dp.run(None, dict(hidden=last, noise=noise.reshape(CB, 1, V), allow_eos=np.array([i > 6])))
            if np.all(c == 0): break
            gen.append(np.clip(c[0] - 1, 0, 2047)); pos = pos[:, -1:] + 1
            if len(gen) - decoded >= 4:
                pending = np.concatenate((pending, decode_new()))
                if len(pending) > 2400: out.append(pending[:-2400]); pending = pending[-2400:]
        if len(gen) > decoded: pending = np.concatenate((pending, decode_new()))
        if len(pending) > 2400: out.append(pending[:-2400])
        pcm = np.concatenate(out).astype("<f4"); pcm.tofile(f"{a.out}/{name}.f32")
        res["cases"].append({"name": name, "lang": lang, "text": text, "prompt_ids": ids.tolist(), "frames": len(gen),
                             "codes": np.array(gen).reshape(-1).tolist(), "samples": int(len(pcm))})
        print(name, "frames", len(gen), "samples", len(pcm), flush=True)
    json.dump(res, open(f"{a.out}/m5_synth_fixture.json", "w"), ensure_ascii=False)


if __name__ == "__main__":
    p = argparse.ArgumentParser(); p.add_argument("mode", choices=["tok", "synth"])
    p.add_argument("--official", default="/workspace/work/m5"); p.add_argument("--lite", default="/workspace/work/m5lite")
    p.add_argument("--voice"); p.add_argument("--out"); p.add_argument("--threads", type=int, default=4); p.add_argument("--seed", type=int, default=1234)
    a = p.parse_args()
    tok_main(a) if a.mode == "tok" else synth_main(a)
