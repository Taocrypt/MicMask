#!/usr/bin/env python3
"""把 M5 Lite 模型打成 MicMask「导入模型」能直接导入的 zip（发版传网盘 / CNB 用，不随 APK）。

  micmask-m5-lite-model.zip     m5/ 下 7 个合成文件 + LICENSE + NOTICE + README.md（watertang/M5-TTS-50M-ONNX-iOS-Lite @0718f4d8）
  micmask-m5-encoder-model.zip  m5/codec_encoder.onnx + LICENSE + NOTICE（ASLP-lab/M5-TTS-50M-ONNX @6a009494，建音色用，可选）
每个 zip 根目录有 SHA256SUMS（按文件名校验，App 导入时逐个比对）。文件大小与 sha256 必须与 app 的 M5AssetStore 一致，脚本会核对。
另写 m5-hashes.json：模型仓库 models.json 同目录 m5/hashes.json 的草稿（models.json 本身不改，同 meanvc2 / vocalsep 约定；
仓库里存一份 docs/tts/m5-hashes.draft.json）。

用法：python3 tools/m5_pack.py --lite <Lite 目录> --official <官方目录> --out <输出目录>
"""
import argparse, hashlib, json, os, re, sys, zipfile

LITE = ["manifest.json", "codec_cached.json", "tokenizer.bin", "text_embeddings.qint8.bin", "backbone.onnx", "depth_frame.onnx",
        "codec_decoder_cached.onnx", "LICENSE", "NOTICE"]
README = """M5-TTS 50M Lite 离线模型（MicMask 文字转语音实验后端）

导入：MicMask → 文字转语音 → 模型管理 → 导入模型，选这个 zip（会按 SHA256SUMS 校验）。
来源：watertang/M5-TTS-50M-ONNX-iOS-Lite revision 0718f4d85d0ea81d87400e8c31d091ecaaa67b2e（Apache-2.0，Weight-Only INT8），
上游 ASLP-lab/M5-TTS-50M-ONNX revision 6a009494173b36257c1dc8611625956de08b27f3（Apache-2.0）；
codec 来自 Qwen3-TTS 12Hz tokenizer（Copyright 2026 The Qwen team, Alibaba Group and the HuggingFace Inc. team, Apache-2.0）。
许可全文见 m5/LICENSE，声明见 m5/NOTICE。文件未作任何修改。
建音色另需 micmask-m5-encoder-model.zip（官方 codec_encoder.onnx）。
"""
README_ENC = """M5-TTS 建音色编码器（MicMask 文字转语音实验后端，可选）

导入：MicMask → 文字转语音 → 模型管理 → 导入模型，选这个 zip。
来源：ASLP-lab/M5-TTS-50M-ONNX revision 6a009494173b36257c1dc8611625956de08b27f3 的 codec_encoder.onnx（Apache-2.0，未修改）；
codec 来自 Qwen3-TTS 12Hz tokenizer（Copyright 2026 The Qwen team, Alibaba Group and the HuggingFace Inc. team, Apache-2.0）。
许可全文与声明见 m5/LICENSE、m5/NOTICE（与 Lite 仓库附带的相同）。
"""


def sha(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""): h.update(b)
    return h.hexdigest()


def pinned(app_src):
    """从 M5AssetStore.kt 读钉住的 文件名 → (大小, sha256)"""
    t = open(app_src, encoding="utf-8").read()
    return {(n or "codec_encoder.onnx"): (int(sz.replace("_", "")), h)
            for n, sz, h in re.findall(r'Spec\((?:"([^"]+)"|M5Engine\.ENCODER), ([\d_]+)L, "([0-9a-f]{64})"', t)}


def pack(out, files, readme):
    sums = []
    with zipfile.ZipFile(out, "w", zipfile.ZIP_STORED, allowZip64=True) as z:
        for name, path in files:
            z.write(path, "m5/" + name); sums.append(f"{sha(path)}  m5/{name}")
        z.writestr("README.md", readme)
        z.writestr("SHA256SUMS", "\n".join(sums) + "\n")
    return sha(out), os.path.getsize(out)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--lite", default="/workspace/work/m5lite"); p.add_argument("--official", default="/workspace/work/m5"); p.add_argument("--out", default=".")
    a = p.parse_args()
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    pin = pinned(os.path.join(root, "app/src/main/kotlin/com/taocrypt/micmask/M5AssetStore.kt"))
    lite = [(n, os.path.join(a.lite, n)) for n in LITE]
    enc = [("codec_encoder.onnx", os.path.join(a.official, "codec_encoder.onnx")), ("LICENSE", os.path.join(a.lite, "LICENSE")), ("NOTICE", os.path.join(a.lite, "NOTICE"))]
    for n, path in lite + enc:
        sz, h = os.path.getsize(path), sha(path)
        if pin.get(n) != (sz, h): sys.exit(f"{n}: 与 M5AssetStore 钉的不一致 {pin.get(n)} vs {(sz, h)}")
    for name, files, rd in [("micmask-m5-lite-model.zip", lite, README), ("micmask-m5-encoder-model.zip", enc, README_ENC)]:
        h, sz = pack(os.path.join(a.out, name), files, rd)
        print(f"{name}  {sz} B  sha256 {h}")
    roles = {n: "m5" for n in LITE[:7]} | {"LICENSE": "m5-legal", "NOTICE": "m5-legal", "codec_encoder.onnx": "m5-clone"}
    hj = {"version": 1,
          "_comment": "草稿：放在模型仓库 models.json 同目录的 m5/hashes.json（models.json 不改）；url 相对本文件，可换成 LFS 直链。"
                      "来源 watertang/M5-TTS-50M-ONNX-iOS-Lite@0718f4d8（Apache-2.0）+ ASLP-lab/M5-TTS-50M-ONNX@6a009494 的 codec_encoder.onnx；LICENSE / NOTICE 必须一起放。",
          "files": [{"path": n, "url": n, "sha256": pin[n][1], "size": pin[n][0], "role": roles[n]} for n in roles]}
    with open(os.path.join(a.out, "m5-hashes.json"), "w", encoding="utf-8") as f: json.dump(hj, f, ensure_ascii=False, indent=1); f.write("\n")
    print("m5-hashes.json written")
