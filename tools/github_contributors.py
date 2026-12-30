#!/usr/bin/env python3
"""直接从 GitHub 拉仓库贡献者，存成 sponsors/contributors.json，并把 sponsors/wall.json 里的贡献者一并刷新。

为什么要这一层（12-28）：贡献者原本只从 Beacon 后台来，后台（Cloudflare Workers 免费额度）每天 UTC 重置后
几个小时就用完，wall.json 快照任务又总被 GitHub 推迟到额度耗尽之后才跑，于是官网和 App 一直显示 12-25 的旧名单。
参考赞助名单（tools/afdian_sponsors.py 直接拉爱发电）的做法：不经过后台，由 .github/workflows/sponsors.yml 每 6 小时直接拉。

- 昵称、备注沿用 wall.json 里后台给的（按 login 对上），没有的再查 /users/<login>，每轮最多查 10 个。
- 机器人账号不算；匿名提交（没关联 GitHub 账号）不算，和后台一致。
- 拉取失败或结果为空：不动旧文件，退出码 1。
环境变量：GITHUB_TOKEN（Actions 自带，提高速率限制）、REPO（默认 Taocrypt/MicMask）、
         OUT（默认 sponsors/contributors.json）、WALL（默认 sponsors/wall.json）
只用标准库。自测：python3 tools/github_contributors.py --selftest
"""
import json, os, re, sys, time, urllib.request

FORMAT = 1
KEYS = ("login", "name", "avatar_url", "html_url", "contributions", "remark")
STAMP_KEYS = ("generated", "generated_at")


def is_bot(u):
    return u.get("type") == "Bot" or bool(re.search(r"\[bot\]$", u.get("login") or "", re.I))


def gh(path, token):
    h = {"Accept": "application/vnd.github+json", "User-Agent": "MicMask-contributors", "X-GitHub-Api-Version": "2022-11-28"}
    if token:
        h["Authorization"] = f"Bearer {token}"
    with urllib.request.urlopen(urllib.request.Request("https://api.github.com" + path, headers=h), timeout=30) as r:
        return json.loads(r.read().decode("utf-8") or "null")


def build(raw_users, known, lookup_name=None, name_budget=10):
    """raw_users: GitHub /contributors 的返回（多页合并）；known: login(小写) → wall.json 里的旧条目"""
    out = []
    for u in raw_users:
        if not isinstance(u, dict) or not u.get("login") or is_bot(u):
            continue
        login = u["login"]
        old = known.get(login.lower(), {})
        name = str(old.get("name") or "").strip()
        if not name and lookup_name and name_budget > 0:
            name_budget -= 1
            try:
                name = str(lookup_name(login) or "").strip()[:40]
            except Exception:
                name = ""
        r = {"login": login, "name": name or login, "avatar_url": str(u.get("avatar_url") or "")[:300],
             "html_url": str(u.get("html_url") or f"https://github.com/{login}")[:300],
             "contributions": int(u.get("contributions") or 0)}
        if old.get("remark"):
            r["remark"] = str(old["remark"])[:60]
        out.append(r)
    out.sort(key=lambda r: -r["contributions"])
    return out


def body(d):
    return json.dumps({k: v for k, v in d.items() if k not in STAMP_KEYS}, ensure_ascii=False, sort_keys=True)


def load(p):
    try:
        return json.load(open(p, encoding="utf-8"))
    except Exception:
        return None


def save(p, d):
    os.makedirs(os.path.dirname(p) or ".", exist_ok=True)
    with open(p, "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False, indent=1)
        f.write("\n")


def main():
    token, repo = os.environ.get("GITHUB_TOKEN", ""), os.environ.get("REPO", "Taocrypt/MicMask")
    out, wall_p = os.environ.get("OUT", "sponsors/contributors.json"), os.environ.get("WALL", "sponsors/wall.json")
    wall = load(wall_p)
    known = {str(o.get("login") or "").lower(): o for o in ((wall or {}).get("contributors") or []) if isinstance(o, dict)}
    try:
        users = []
        for page in range(1, 4):
            d = gh(f"/repos/{repo}/contributors?per_page=100&page={page}", token) or []
            users += d
            if len(d) < 100:
                break
        people = build(users, known, lambda login: (gh(f"/users/{login}", token) or {}).get("name"))
    except Exception as e:
        print(f"::warning::GitHub 贡献者：拉取失败：{type(e).__name__} {getattr(e, 'code', '')}，保留旧名单".strip())
        return 1
    if not people:
        print("::warning::GitHub 贡献者：返回空名单，保留旧名单")
        return 1
    now = int(time.time())
    new = {"format": FORMAT, "source": "github", "repo": repo, "contributors": people}
    old = load(out)
    if old is None or body(old) != body(new):
        new.update(generated=now, generated_at=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(now)))
        save(out, new)
        print(f"GitHub 贡献者：{len(people)} 位，已更新 {out}")
    else:
        print(f"GitHub 贡献者：{len(people)} 位，内容没变")
    # wall.json 是 App / 电脑版在后台挂掉时的兜底，贡献者一并刷新；赞助者和生成时间不动
    if isinstance(wall, dict) and isinstance(wall.get("sponsors"), list) and wall.get("contributors") != people:
        wall["contributors"] = people
        save(wall_p, wall)
        print(f"已刷新 {wall_p} 里的贡献者")
    return 0


def selftest():
    raw = [{"login": "Taocrypt", "type": "User", "contributions": 620, "avatar_url": "https://a", "html_url": "https://github.com/Taocrypt"},
           {"login": "dependabot[bot]", "type": "Bot", "contributions": 9},
           {"login": "zugsj666", "type": "User", "contributions": 8},
           {"login": "newbie", "type": "User", "contributions": 1}]
    known = {"taocrypt": {"login": "Taocrypt", "name": "淘", "remark": "作者", "contributions": 416}}
    asked = []
    r = build(raw, known, lambda l: asked.append(l) or ("小新" if l == "newbie" else ""), name_budget=1)
    assert [x["login"] for x in r] == ["Taocrypt", "zugsj666", "newbie"], r
    assert r[0]["name"] == "淘" and r[0]["remark"] == "作者" and r[0]["contributions"] == 620
    assert r[1]["name"] == "zugsj666" and r[1]["html_url"] == "https://github.com/zugsj666"
    assert asked == ["zugsj666"] and r[2]["name"] == "newbie"  # 昵称查询额度用完后回退到 login
    print("selftest ok")


if __name__ == "__main__":
    if "--selftest" in sys.argv:
        selftest()
        sys.exit(0)
    sys.exit(main())
