#!/usr/bin/env python3
"""
打包 GSV 可选多音字模型（G2PW）给 MicMask 导入：g2pw.onnx（int8 动态量化）+ g2pw_meta.txt。

用法：
  python3 tools/gsv_g2pw_pack.py <G2PWModel 目录> <输出目录> [--no-quant]

  G2PWModel 来自上游 GPT-SoVITS 的 G2PWModel.zip（HF XXXXRT/GPT-SoVITS-Pretrained，
  或 ModelScope kamiorinn/g2pw 的 G2PWModel_1.1.zip），里面的 g2pW.onnx 是 fp32（约 606 MiB）。
  需要 onnxruntime（量化）与 opencc-python-reimplemented（取 s2tw 词典）。

g2pw_meta.txt 分节：
  #poly         POLYPHONIC_CHARS.txt 原样（字<TAB>注音调）
  #bopomofo     bopomofo_to_pinyin_wo_tune_dict.json 展开（注音<TAB>拼音）
  #st_phrases   OpenCC STPhrases.txt
  #st_chars     OpenCC STCharacters.txt
  #tw_variants  OpenCC TWVariants.txt
量化：MatMul / Gemm / Gather 权重 uint8（QUInt8，按张量；QInt8 一致率略低）。在 144 句多音字测试集上与上游 fp32 一致率见 notes。
"""
import hashlib, json, os, sys, zipfile


def main():
    src, out = sys.argv[1], sys.argv[2]
    quant = "--no-quant" not in sys.argv
    os.makedirs(out, exist_ok=True)
    onnx_out = os.path.join(out, "g2pw.onnx")
    if quant:
        from onnxruntime.quantization import quantize_dynamic, QuantType
        quantize_dynamic(os.path.join(src, "g2pW.onnx"), onnx_out,
                         op_types_to_quantize=["MatMul", "Gemm", "Gather"], weight_type=QuantType.QUInt8)
    else:
        import shutil
        shutil.copyfile(os.path.join(src, "g2pW.onnx"), onnx_out)

    import opencc
    dd = os.path.join(os.path.dirname(opencc.__file__), "dictionary")
    lines = ["#poly"]
    lines += [l for l in open(os.path.join(src, "POLYPHONIC_CHARS.txt"), encoding="utf-8").read().strip().split("\n")]
    lines.append("#bopomofo")
    bopo = json.load(open(os.path.join(src, "bopomofo_to_pinyin_wo_tune_dict.json"), encoding="utf-8"))
    lines += [f"{k}\t{v}" for k, v in bopo.items()]
    for sec, fn in (("st_phrases", "STPhrases.txt"), ("st_chars", "STCharacters.txt"), ("tw_variants", "TWVariants.txt")):
        lines.append("#" + sec)
        for l in open(os.path.join(dd, fn), encoding="utf-8"):
            l = l.strip()
            if l:
                lines.append(l)
    meta = os.path.join(out, "g2pw_meta.txt")
    with open(meta, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")

    sums = []
    for fn in ("g2pw.onnx", "g2pw_meta.txt"):
        p = os.path.join(out, fn)
        h = hashlib.sha256(open(p, "rb").read()).hexdigest()
        sums.append(f"{h}  {fn}")
        print(fn, os.path.getsize(p), h)
    with open(os.path.join(out, "SHA256SUMS"), "w") as f:
        f.write("\n".join(sums) + "\n")


if __name__ == "__main__":
    main()
