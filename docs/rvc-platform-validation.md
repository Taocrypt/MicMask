# 实时变声平台验收

合并自天玑 D13 与骁龙 S9.2，应用标识、版本号、签名配置及更新入口沿用主线。关于页可检查正式版和测试版，更新来源为 Taocrypt/MicMask Releases。

| 设备 | 自动调度 | 开启激进调度 |
| --- | --- | --- |
| 骁龙 | alpha.27 路径，按原设置绑定推理大核 | 同一路径，自动分配线程，ADPF 目标为块长的 35% |
| 天玑 | PR #3 路径，持续过载才尝试更长块长 | 自动档先试 250 ms，ADPF 目标为块长的 40% |
| 其他 | 主线默认 | 不显示开关 |

两种优化的高级页都可手选档位和声码器。骁龙在首读时清理模型加载期间的录音，天玑在引擎准备好后接收录音。已开始的会话保留自己的输入和播放位置。

## 构建

~~~sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
./gradlew :app:testDebugUnitTest :app:assembleDebug -PdimensityHubertNpu=true -PsnapdragonHubertPlugin=/path/to/onnxruntime-android-qnn-2.8.0.aar
~~~

默认包使用主线的 QNN 2.42.0。只验证 QNN 2.52.0 时可使用 -PsnapdragonQairt252=true。双 HTP 构建使用单独的 QNN EP 插件 AAR。高通运行库在应用内经许可从 Maven 下载。天玑实验使用本地导入的 HuBERT ZIP，目前只启用已通过离线校验的 feat9 输出。天玑的模型转换程序在 tools/mediatek-probe/conversion/build_live_kit.py。

## 真机

每次使用相同手机、音色、输入录音、音高算法和档位。连续说话后留停顿，期间切换一次音色。记录 RVC_SCHED 的绑核与 ADPF、实际声码器及 HuBERT 后端。比较首段出声、持续运行后的丢块与断流、切换前后的待播样本，以及实际收音到输出的延迟。

- 骁龙先测默认调度，再开激进调度。支持双 HTP 的设备对比单声码器 NPU 与同时开启 HuBERT NPU。两个后端都通过校验才算双 HTP 生效。
- 天玑先测 CPU，再导入 ZIP 并开启 HuBERT 实验。分别使用 RVC v1 和 v2 验证加速及自动回退。
