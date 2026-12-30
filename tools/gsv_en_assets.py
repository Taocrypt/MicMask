#!/usr/bin/env python3
"""
生成 GSV 英文前端资源（packs/gsv-en-frontend/en_*，可选包，tools/gsv_en_pack.py 打包成 gsv-en-frontend-model.zip），与上游 GPT-SoVITS text/english.py 的数据完全一致：
  en_dict.txt        get_dict()（cmudict.rep + cmudict-fast.rep + engdict-hot.rep）去掉上游删除的 6 个缩写，只留第一读音
  en_names.txt       namedict_cache.pickle（只留第一读音）
  en_homographs.txt  g2p_en homographs.en + 上游对 read / complex 的修正（词\t读音1\t读音2\t词性）
  en_g2p.bin         g2p_en checkpoint20.npz（魔数 G2PEN001 + 12 个 float32 小端数组）
  en_ws_uni.txt / en_ws_bi.txt  wordsegment 1.3 的 unigrams / bigrams（按键字节序排序）
所有 .txt 都是「键\t值」并按 UTF-8 字节序排序，端侧二分查找（SortedTsv）。

用法：python3 tools/gsv_en_assets.py <GPT-SoVITS 源码根目录> <输出目录>
需要 g2p_en、wordsegment、numpy、nltk（上游 english.py 的依赖）。
"""
import os, pickle, struct, sys


def write_sorted(path, items):
    items = sorted(items, key=lambda kv: kv[0].encode("utf-8"))
    seen = set()
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        for k, v in items:
            if k in seen or "\t" in k or "\n" in k:
                continue
            seen.add(k)
            f.write(f"{k}\t{v}\n")
    print(path, len(seen), os.path.getsize(path))


def main():
    root, out = sys.argv[1], sys.argv[2]
    sys.path.insert(0, os.path.join(root, "GPT_SoVITS"))
    os.makedirs(out, exist_ok=True)
    from text import english
    g = english._g2p
    write_sorted(os.path.join(out, "en_dict.txt"), [(k, " ".join(v[0])) for k, v in g.cmu.items() if v and v[0]])
    write_sorted(os.path.join(out, "en_names.txt"), [(k, " ".join(v[0])) for k, v in g.namedict.items() if v and v[0]])
    with open(os.path.join(out, "en_homographs.txt"), "w", encoding="utf-8", newline="\n") as f:
        for k in sorted(g.homograph2features):
            p1, p2, pos = g.homograph2features[k]
            f.write(f"{k}\t{' '.join(p1)}\t{' '.join(p2)}\t{pos}\n")
    import numpy as np
    order = ["enc_emb", "enc_w_ih", "enc_w_hh", "enc_b_ih", "enc_b_hh", "dec_emb", "dec_w_ih", "dec_w_hh", "dec_b_ih", "dec_b_hh", "fc_w", "fc_b"]
    with open(os.path.join(out, "en_g2p.bin"), "wb") as f:
        f.write(b"G2PEN001")
        for k in order:
            a = np.ascontiguousarray(g.variables[k].astype("<f4"))
            f.write(a.tobytes())
    import wordsegment
    wordsegment.load()
    seg = wordsegment._segmenter
    def num(v):
        return str(int(v)) if float(v).is_integer() else repr(v)
    write_sorted(os.path.join(out, "en_ws_uni.txt"), [(k, num(v)) for k, v in seg.unigrams.items()])
    write_sorted(os.path.join(out, "en_ws_bi.txt"), [(k, num(v)) for k, v in seg.bigrams.items()])


if __name__ == "__main__":
    main()
