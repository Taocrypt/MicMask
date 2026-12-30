"""汇总 run.log（RESULT 行）与 metrics.jsonl → Markdown 表。用法：summarize.py OUT_DIR
逐曲表不写曲名（曲名含艺人名，项目文档不出现真人名）：按曲名字母序编号 T01、T02…"""
import sys, json, re, os, statistics as st
d = sys.argv[1]
runs = {}
for l in open(os.path.join(d, "run.log")):
    if l.startswith("RESULT"):
        kv = dict(re.findall(r"(\w+)=([^=]+?)(?= \w+=|$)", l.strip()[7:]))
        runs[(kv["song"], kv["model"].replace(".pte", ""))] = kv
rows = [json.loads(l) for l in open(os.path.join(d, "metrics.jsonl"))]
K = ["usdr_v", "usdr_a", "museval_sdr_v", "museval_sdr_a", "museval_sir_a", "missing", "added", "hf_less", "voc_4_10k_loss"]
by = {}
for r in rows:
    m = r["est"].split(".")[-2]; by.setdefault(m, []).append(r)
print("| 指标 | " + " | ".join(by) + " |"); print("|---|" + "---:|" * len(by))
for k in K:
    print(f"| {k} | " + " | ".join(f"{st.mean(x[k] for x in v):.2f}" for v in by.values()) + " |")
for m in by:
    rs = [runs[(r['song'], m)] for r in by[m] if (r['song'], m) in runs]
    a = sum(float(x["audio_s"]) for x in rs); s = sum(float(x["sep_s"]) for x in rs)
    print(f"| {m} 耗时 s/每分钟音频 | {60*s/a:.1f}（共 {a:.0f} s 音频）| peak RSS 最大 {max(int(x['peak_rss_mb']) for x in rs)} MB |")
ids = {n: f"T{i + 1:02d}" for i, n in enumerate(sorted({r["song"] for r in rows}))}
print(); print("| 曲目 | 模型 | " + " | ".join(K) + " |"); print("|---|---|" + "---:|" * len(K))
for r in sorted(rows, key=lambda r: (r["song"], r["est"])):
    print(f"| {ids[r['song']]} | {r['est'].split('.')[-2]} | " + " | ".join(f"{r[k]:.2f}" for k in K) + " |")
