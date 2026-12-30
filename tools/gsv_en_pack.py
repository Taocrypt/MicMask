#!/usr/bin/env python3
"""
打包可选的 GSV 英文前端（gsv-en-frontend-model.zip）：packs/gsv-en-frontend/ 下的 en_* + SHA256SUMS + README.txt，平铺进 zip，
App 里「模型管理 → 导入模型」按 SHA256SUMS 校验后装到 TTS 模型目录。数据由 tools/gsv_en_assets.py 生成（输出目录给 packs/gsv-en-frontend）。

用法：python3 tools/gsv_en_pack.py [输出 zip，默认 gsv-en-frontend-model.zip]
会先重写 SHA256SUMS（按 EnglishG2p.FILES 的顺序）。zip 条目时间固定，同样的输入得到同样的 zip。
"""
import hashlib, os, sys, zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "packs", "gsv-en-frontend")
FILES = ["en_dict.txt", "en_names.txt", "en_homographs.txt", "en_g2p.bin", "en_ws_uni.txt", "en_ws_bi.txt"]


def sha256(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else "gsv-en-frontend-model.zip"
    with open(os.path.join(SRC, "SHA256SUMS"), "w", newline="\n") as f:
        for n in FILES:
            f.write(f"{sha256(os.path.join(SRC, n))}  {n}\n")
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for n in FILES + ["SHA256SUMS", "README.txt"]:
            zi = zipfile.ZipInfo(n, date_time=(2026, 12, 30, 0, 0, 0))
            zi.compress_type = zipfile.ZIP_DEFLATED
            zi.external_attr = 0o644 << 16
            with open(os.path.join(SRC, n), "rb") as f:
                z.writestr(zi, f.read(), compresslevel=9)
    print(out, os.path.getsize(out), sha256(out))


if __name__ == "__main__":
    main()
