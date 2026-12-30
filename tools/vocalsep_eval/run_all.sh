#!/bin/sh
# 用法：sh run_all.sh <模型目录> <MUSDB18-HQ test 目录> <输出目录> [曲名…]
# 对每首完整曲依次跑 nvs-m-v1 与 nvs-p-v5（同机同条件交替），输出人声估计 .npy、RESULT 行（耗时/峰值 RSS），再算指标写 metrics.jsonl。
# 需要：python（torch、executorch==1.5.1、soundfile、museval），NVS_SRC 指向 neri-vocal-separation 源码（提交 f957f88）。
M=$1; D=$2; O=$3; shift 3
H=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$O"
for s in "$@"; do
  for m in nvs-m-v1 nvs-p-v5; do python "$H/sep.py" "$M/$m.pte" "$D/$s" 0 99999 "$O/$s.$m.npy" 0.06 2>&1 | grep RESULT >> "$O/run.log"; done
done
for s in "$@"; do python "$H/metrics.py" "$D/$s" 0 99999 "$O/$s.nvs-m-v1.npy" "$O/$s.nvs-p-v5.npy" 2>/dev/null | grep '^{' >> "$O/metrics.jsonl"; done
python "$H/summarize.py" "$O"
