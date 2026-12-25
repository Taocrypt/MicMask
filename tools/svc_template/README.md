# svc_template：手机导入 so-vits-svc .pth 的模板包（AGPL-3.0）

本目录的脚本按 **AGPL-3.0** 分发（见 `app/src/main/assets/svckit/LICENSE-AGPL-3.0.txt`），生成的
`app/src/main/assets/svckit/svckit.zip` 也是 AGPL-3.0（来源与修改见同目录 `NOTICE.md`）。脚本运行时 import 你自己 clone 的
so-vits-svc，本仓库不含 so-vits-svc 的代码。

    git clone -b 4.1-Stable https://github.com/svc-develop-team/so-vits-svc
    pip install torch onnx numpy          # 导出只用到这些；其它依赖没装时加 --stub-missing
    python make_svckit.py --svc ./so-vits-svc --out ./kit --notice-dir ../../app/src/main/assets/svckit \
        --pack ../../app/src/main/assets/svckit/svckit.zip [--stub-missing] [--commit <tarball 时手写提交号>]

当前包：4.1-Stable `730930d337d171479eadf305f96cbed4bb393e77`，torch 2.4.1 CPU、onnx 1.16.2，8 份模板
`v768_44k_{one,one_vol,mix,mix_vol}`（vec768l12）与 `v256_44k_{one,one_vol,mix,mix_vol}`（vec256l9，2026-12-22 用 `--reuse` 追加，
v768 四份字节不变；同环境重新生成 v768 四份与已发布的逐字节相同），44.1 kHz、hop 512，单 / 多说话人 × 无 / 有音量嵌入。
so-vits-svc 4.0 的默认配置（ssl_dim = gin_channels = 256、没有 speech_encoder）与 4.1 vec256l9 的 state_dict 键和形状完全相同，用 v256 模板。

- `make_svckit.py`：随机权重按官方 `onnx_export.py` 的方式导出（opset 16、同输入输出与动态维），导出前去 weight norm，导出后剥离全部权重，
  写 `<key>.plan` 配方（`R 初始化器名 pth键 算法 维度`；算法 plain / wn / T / spk / spkmap）。
- `fill_ref.py`：同一填充算法的 Python 参考（`python fill_ref.py <kit> <G.pth> <config.json> <out.onnx>`），用来和官方导出对照。
- 手机端实现：`core/.../SvcPthImport.kt`（配置核对、读 pth、按配方写 ONNX）、`core/.../SvcImportPlan.kt`（选文件 / zip 分组）、
  `app/.../SvcModels.kt`（导入流程）。
- `make_aux_fixtures.py`（阶段 B4）：生成 core 单测 `SvcAuxTest` 的夹具（小号 kmeans .pt 新旧两种格式、feature_and_index.pkl、单独 .index，
  以及官方 `Svc.get_unit_f0` 在占比 0.5 下的混合结果）。聚类 / 检索文件在手机上直接读，不需要电脑端转换脚本；
  手机端实现：`core/.../SvcAux.kt`（读文件、对说话人、聚类 / 检索混合）、`core/.../PickleStream.kt`（流式 pickle）。
