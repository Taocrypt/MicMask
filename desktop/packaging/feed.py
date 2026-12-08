#!/usr/bin/env python3
"""电脑版发版通道（12-09 第二批 D2）：判断正式版 / 测试版，生成 update-feed 清单。

  feed.py kind <版本>                         -> 打印 stable 或 pre（版本号含 alpha / beta / rc / dev 即测试版）
  feed.py write <版本> <标签> <仓库> <dist> <说明文件> <输出目录>
                                              -> 写 win-beta.json（每次）；正式版再写 win-stable.json；打印写出的文件
  feed.py selftest                            -> CI 每次构建都跑：正式版写 stable、测试版不写 stable

正式版：GitHub Release 不标 prerelease，但仍 --latest=false（绝不顶掉安卓的 Latest）；测试版：prerelease。
手机端只读 beta.json / stable.json，与这里的 win-*.json 互不影响。
"""
import datetime, json, os, re, sys, tempfile

PRE = re.compile(r'alpha|beta|rc|dev', re.I)


def kind(ver: str) -> str:
    return 'pre' if PRE.search(ver) else 'stable'


def write(ver, tag, repo, dist, notes_file, out):
    assets = [{"name": n, "size": os.path.getsize(os.path.join(dist, n)),
               "url": f"https://github.com/{repo}/releases/download/{tag}/{n}"} for n in sorted(os.listdir(dist))]
    data = {"version": ver, "tag": tag,
            "published_at": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "notes": open(notes_file, encoding="utf-8").read(), "min_supported_version": None, "assets": assets}
    os.makedirs(out, exist_ok=True)
    # 用 / 拼路径：CI 在 Windows 的 bash 里把输出原样交给 gh，反斜杠会被 bash 当转义吃掉
    files = [out.rstrip("/\\") + "/win-beta.json"]
    json.dump(data, open(files[0], "w", encoding="utf-8"), ensure_ascii=False, indent=2)
    if kind(ver) == 'stable':
        files.append(out.rstrip("/\\") + "/win-stable.json")
        json.dump(data, open(files[1], "w", encoding="utf-8"), ensure_ascii=False, indent=2)
    return files


def selftest():
    assert kind("0.1.0-alpha.8") == 'pre' and kind("0.2.0-beta.1") == 'pre' and kind("1.0.0-rc.1") == 'pre' and kind("0.1.0-dev.99") == 'pre'
    assert kind("0.1.0") == 'stable' and kind("1.2.3") == 'stable'
    with tempfile.TemporaryDirectory() as d:
        dist = os.path.join(d, "dist"); os.makedirs(dist)
        open(os.path.join(dist, "MicMask-1.0.0-windows-x64.msi"), "wb").write(b"x" * 10)
        notes = os.path.join(d, "notes.md"); open(notes, "w", encoding="utf-8").write("说明")
        f1 = write("1.0.0", "win-v1.0.0", "o/r", dist, notes, os.path.join(d, "a"))
        assert [os.path.basename(x) for x in f1] == ["win-beta.json", "win-stable.json"], f1
        j = json.load(open(f1[1], encoding="utf-8"))
        assert j["version"] == "1.0.0" and j["assets"][0]["url"].endswith("/win-v1.0.0/MicMask-1.0.0-windows-x64.msi") and j["assets"][0]["size"] == 10
        f2 = write("0.1.0-alpha.8", "win-v0.1.0-alpha.8", "o/r", dist, notes, os.path.join(d, "b"))
        assert [os.path.basename(x) for x in f2] == ["win-beta.json"], f2
    print("feed selftest OK（正式版写 win-stable.json 且不标 prerelease；测试版只写 win-beta.json）")


if __name__ == "__main__":
    # Windows 上 stdout 默认是 cp1252，打印中文会 UnicodeEncodeError（CI 48131218453 的「Feed channel check」即因此失败，推断）
    try: sys.stdout.reconfigure(encoding="utf-8")
    except Exception: pass
    c = sys.argv[1]
    # 不带换行输出：Windows 上 print 会写 \r\n，bash 的 $(...) 只去掉 \n，留下的 \r 会让比较 / 文件名出错
    if c == "kind": sys.stdout.write(kind(sys.argv[2]))
    elif c == "write": sys.stdout.write(" ".join(write(*sys.argv[2:8])))
    elif c == "selftest": selftest()
    else: sys.exit("unknown command")
