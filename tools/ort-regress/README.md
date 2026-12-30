# ORT 版本 CPU 对照（沙箱）

同输入（固定种子）、CPU EP、2 线程、ALL 优化，分别用两个 Python venv（onnxruntime 1.29.0 / 1.32.0）跑：
`python reg.py 129` / `python reg.py 132` → out_<tag>.npz、time_<tag>.json；`python cmp.py` 打印逐输出 SNR、是否逐位一致与耗时。
`hub.py` 对 hubert_dyn8 逐优化级别（DISABLE/BASIC/EXTENDED/ALL × 1/2 线程）对比；`ht.py` 交替测耗时。
模型路径写死为沙箱路径（hubert_dyn8 / rmvpe_q8 从 CNB 素材仓库 LFS 取，分离标准档用 tpl3 折叠图，GSV 用 gsvstream）。结果见 docs/notes/ort-qnn-fusion-eval-2026-12-29.md §5.2。
