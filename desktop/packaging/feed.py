#!/usr/bin/env python3
"""电脑版发版通道（12-09 第二批 D2）：判断正式版 / 测试版，生成 update-feed 清单。

  feed.py kind <版本>                         -> 打印 stable 或 pre（版本号含 alpha / beta / rc / dev 即测试版）
  feed.py write <版本> <标签> <仓库> <dist> <说明文件> <输出目录> [--min <最低可用版本>]
                                              -> 写 win-beta.json（每次）；正式版再写 win-stable.json；打印写出的文件
  feed.py selftest                            -> CI 每次构建都跑：正式版写 stable、测试版不写 stable、最低可用版本默认不写

强制更新（12-17）：清单字段 min_supported_version（与手机端 update.json 同名；App 也认 minVersion）= 最低可用版本，
低于它的电脑版弹不可关闭的更新框（只有「立即更新 / 退出」）。默认 null = 不强制。设置方法（任选其一，取较高的）：
  - 发版时在 desktop/CHANGELOG.md 该版本小节里写一行「最低支持版本: 0.1.0-alpha.9」（也认 min-version / min_supported_version / minVersion，
    可写成 <!-- 最低支持版本: … --> 不显示在发布页；这一行会从清单的 notes 里去掉）；
  - 或 feed.py write … --min 0.1.0-alpha.9，或环境变量 MM_MIN_VERSION。
beta 与 stable 两个通道各写各的：这次写哪个清单就带哪个（测试版只写 win-beta.json，正式版两个都写）。
要只给已发布的清单加 / 改最低版本：下载 update-feed 里的 win-*.json，改 min_supported_version，再 gh release upload update-feed … --clobber。

正式版：GitHub Release 不标 prerelease，但仍 --latest=false（绝不顶掉安卓的 Latest）；测试版：prerelease。
手机端只读 beta.json / stable.json，与这里的 win-*.json 互不影响。
"""
import datetime, json, os, re, sys, tempfile

PRE = re.compile(r'alpha|beta|rc|dev', re.I)
# 说明里的最低版本行（同手机 CI build.yml 的写法）
MIN_RE = re.compile(r'^[ \t]*(?:<!--[ \t]*)?(?:[-*][ \t]*)?(?:最低支持版本|最低可用版本|min-version|min_supported_version|minVersion)[ \t]*[:：][ \t]*(?:win-v|[vV])?([0-9][0-9A-Za-z.-]*)', re.M)
VER_RE = re.compile(r'^[0-9]+(\.[0-9]+){0,2}(-[0-9A-Za-z.]+)?$')


def min_from_notes(notes: str):
    """返回 (最低版本或 None, 去掉最低版本行的说明)"""
    m = MIN_RE.search(notes)
    rest = "\n".join(l for l in notes.split("\n") if not MIN_RE.match(l))
    return (m.group(1).rstrip(".-") if m else None), rest


def ver_key(v: str):
    """与 App Updater.verKey 相同：数字段 + alpha<beta<rc<dev<正式 + 预发布序号（12-17 起 dev 测试构建排在同核心 rc 之后、正式版之前）"""
    core, _, pre = v.partition('-')
    pre = pre.lower()
    c = [int(x) if x.isdigit() else 0 for x in core.split('.')][:3]
    c += [0] * (3 - len(c))
    rank = 5 if not pre else 4 if pre.startswith('dev') else 3 if pre.startswith('rc') else 2 if pre.startswith('beta') else 1 if pre.startswith('alpha') else 0
    n = re.search(r'\d+', pre)
    return c + [rank, int(n.group()) if n else 0]


def kind(ver: str) -> str:
    return 'pre' if PRE.search(ver) else 'stable'


def write(ver, tag, repo, dist, notes_file, out, min_ver=None):
    assets = [{"name": n, "size": os.path.getsize(os.path.join(dist, n)),
               "url": f"https://github.com/{repo}/releases/download/{tag}/{n}"} for n in sorted(os.listdir(dist))]
    from_notes, notes = min_from_notes(open(notes_file, encoding="utf-8").read())
    cands = [v.strip().removeprefix("win-v").lstrip("vV") for v in (min_ver, os.environ.get("MM_MIN_VERSION"), from_notes) if v and v.strip()]
    for v in cands:
        if not VER_RE.match(v):
            raise SystemExit(f"最低可用版本格式不对：{v}")
    mv = max(cands, key=ver_key) if cands else None
    if mv and ver_key(mv) > ver_key(ver):
        raise SystemExit(f"最低可用版本 {mv} 比本次发布的 {ver} 还新：所有人都会被强制更新却没有可装的版本")
    data = {"version": ver, "tag": tag,
            "published_at": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "notes": notes, "min_supported_version": mv, "assets": assets}
    os.makedirs(out, exist_ok=True)
    # 用 / 拼路径：CI 在 Windows 的 bash 里把输出原样交给 gh，反斜杠会被 bash 当转义吃掉
    files = [out.rstrip("/\\") + "/win-beta.json"]
    json.dump(data, open(files[0], "w", encoding="utf-8"), ensure_ascii=False, indent=2)
    if kind(ver) == 'stable':
        files.append(out.rstrip("/\\") + "/win-stable.json")
        json.dump(data, open(files[1], "w", encoding="utf-8"), ensure_ascii=False, indent=2)
    return files


def selftest():
    os.environ.pop("MM_MIN_VERSION", None)
    assert ver_key("0.1.0-dev.69") > ver_key("0.1.0-alpha.8") and ver_key("0.1.0-dev.1") > ver_key("0.1.0-rc.9") and ver_key("0.1.0") > ver_key("0.1.0-dev.99") and ver_key("0.1.1-alpha.1") > ver_key("0.1.0-dev.99")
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
        assert j["min_supported_version"] is None, "默认不写最低可用版本（不强制）"
        f2 = write("0.1.0-alpha.8", "win-v0.1.0-alpha.8", "o/r", dist, notes, os.path.join(d, "b"))
        assert [os.path.basename(x) for x in f2] == ["win-beta.json"], f2
        assert json.load(open(f2[0], encoding="utf-8"))["min_supported_version"] is None
        # --min：测试版通道
        f3 = write("0.1.0-alpha.9", "win-v0.1.0-alpha.9", "o/r", dist, notes, os.path.join(d, "c"), "v0.1.0-alpha.8")
        assert json.load(open(f3[0], encoding="utf-8"))["min_supported_version"] == "0.1.0-alpha.8"
        # 说明里的最低版本行：取较高的，并从 notes 去掉；正式版两个通道都带
        open(notes, "w", encoding="utf-8").write("说明\n<!-- 最低支持版本: 0.9.0 -->\n- 修复")
        f4 = write("1.0.0", "win-v1.0.0", "o/r", dist, notes, os.path.join(d, "e"), "0.8.0")
        for x in f4:
            jj = json.load(open(x, encoding="utf-8"))
            assert jj["min_supported_version"] == "0.9.0" and "最低支持版本" not in jj["notes"] and "修复" in jj["notes"], jj
        # 比本次发布还新 / 格式不对：拒绝
        for bad in ("1.0.1", "abc"):
            try:
                write("1.0.0", "win-v1.0.0", "o/r", dist, notes, os.path.join(d, "f"), bad); raise AssertionError("应拒绝 " + bad)
            except SystemExit:
                pass
        assert ver_key("0.1.0-alpha.9") < ver_key("0.1.0-beta.1") < ver_key("0.1.0-dev.68") < ver_key("0.1.0")
    print("feed selftest OK（正式版写 win-stable.json 且不标 prerelease；测试版只写 win-beta.json；最低可用版本默认 null、--min / 说明行可写）")


if __name__ == "__main__":
    # Windows 上 stdout 默认是 cp1252，打印中文会 UnicodeEncodeError（CI 48131218453 的「Feed channel check」即因此失败，推断）
    try: sys.stdout.reconfigure(encoding="utf-8")
    except Exception: pass
    c = sys.argv[1]
    # 不带换行输出：Windows 上 print 会写 \r\n，bash 的 $(...) 只去掉 \n，留下的 \r 会让比较 / 文件名出错
    if c == "kind": sys.stdout.write(kind(sys.argv[2]))
    elif c == "write":
        a = sys.argv[2:]
        mv = None
        if "--min" in a:
            i = a.index("--min"); mv = a[i + 1]; a = a[:i] + a[i + 2:]
        sys.stdout.write(" ".join(write(*a[:6], min_ver=mv)))
    elif c == "selftest": selftest()
    else: sys.exit("unknown command")
