# LiteRT／MediaTek 单阶段探针

此工具单独安装、单独运行。它用同一个固定输入先建立 LiteRT CPU 对照，再尝试通过系统已经开放的 MediaTek 接口执行 NPU 推理。MicMask 的实时声码器和 Shizuku 服务继续使用各自的性能配置。支持型号及驱动条件见 [Google LiteRT 对 MediaTek 的说明](https://developers.google.com/edge/litert/next/mediatek)。

## 构建与测试数据

从 MicMask 仓库根目录，使用 CPU 版本相同的 JDK 17、Android SDK 37 和 Gradle Wrapper 构建。第一次解析依赖需要访问 Google Maven，已有项目缓存时可加 `--offline`。默认产物为 `tools/mediatek-probe/build/outputs/apk/debug/MicMaskMediaTekProbe-debug.apk`。已检查成包内容，包含 LiteRT、JNI、MediaTek 编译/调度插件和三组依赖的许可声明。厂商驱动由设备提供。

```powershell
.\gradlew.bat -p tools/mediatek-probe assembleDebug
```

探针读取 Android 系统文件选择器所选目录下的三个文件。每个输入和输出均须为固定形状的 float32 张量。每个向量最多 200 万个元素，模型上限 256 MiB。两份向量都是小端、逐元素排列、无文件头。

| 文件 | 内容 |
| --- | --- |
| `stage.tflite` | 已通过主机数值检查的单输入、单输出阶段 |
| `input.f32` | 送给 ORT、LiteRT CPU 和 NPU 请求的同一段输入 |
| `expected.f32` | 对应窗口的桌面 ONNX Runtime CPU 参考输出 |

### 用自备的 HuBERT 权重生成测试目录

下列 PowerShell 命令从仓库根目录运行，使用 Python 3.12 和项目内的虚拟环境。最后一行可换成自己的 `hubert_dyn8.onnx` 路径。转换器使用仓库内的固定语音，提取 0、2、4 秒处开始的三个窗口，同时用桌面 ORT 与 LiteRT CPU 推理，并写出第一组输入和 ORT 参考输出。

```powershell
py -3.12 -m venv build/rvc-perf/mediatek-venv
$python = ".\build\rvc-perf\mediatek-venv\Scripts\python.exe"
& $python -m pip install --only-binary=:all: --cache-dir build/rvc-perf/pip onnx2tf==2.6.9
& $python tools/mediatek-probe/conversion/convert_hubert.py build/rvc-perf/models/hubert_dyn8.onnx build/rvc-perf/mediatek/speech
```

本次主机验证使用 Windows x64、onnx2tf 2.6.9、ONNX 1.20.1、ORT 1.26.0 与 LiteRT CPU 2.1.2。真实 HuBERT 的七层卷积前端已转换为 16,828,960 字节的模型。其输入为 16 kHz 波形 `[1,16320]`。原 ONNX 输出为 `[1,50,512]`，转换后的输出为 `[1,512,50]`。脚本显式转置参考输出后比较，三段人声的最大逐元素绝对误差为 `2.33 × 10⁻⁷`。后续接回 HuBERT 时也须恢复 Transformer 需要的轴序。

该前端有 32 个 LiteRT 内建算子，包括各 7 个 `CONV_2D` 和 `GELU`，以及归约、算术、变形和转置。完整 HuBERT v2 有两次转换尝试。直接导出时，编码器位置卷积生成了自定义 `ONNX_CONV`，桌面 LiteRT 在分配张量时报告缺少实现。将分组卷积拆成 16 个卷积再拼接后可以执行，但第一段人声的 38,400 个输出中有 38,383 个超出容差，最大绝对差约 3.698。差异成因仍待定位。转换器默认生成通过数值检查的七层前端。

转换命令会在指定目录生成三个手机输入文件及 `host-check.json`。报告保存各窗口的误差、轴序、模型算子和工具版本。手机探针使用 LiteRT 2.3.0，会在手机上重新验证 CPU 对照。

桌面上另用与 Android 探针同版本的 LiteRT 2.3.0 `CompiledModel` 验证了实际文件的输入、调用、读回与释放。第一组 25,600 个特征相对 ORT 的最大绝对误差为 `2.70 × 10⁻⁷` 以内。使用安装有 `ai-edge-litert==2.3.0` 和 NumPy 的独立 Python 环境可重跑 `check_compiled_cpu.py build/rvc-perf/mediatek/speech`。若要重现完整图的两次失败，分别给转换器传入 `--scope full` 和 `--scope full-groups`，并使用各自的空输出目录。[桌面 CompiledModel 验证脚本](conversion/check_compiled_cpu.py)

## 独立探针 APK

1. 在支持 arm64 的 Android 12 或更高版本设备上安装上面构建的探针 APK。包名为 `com.taocrypt.micmask.mtkprobe`。将以上三个文件放在手机上可选择的同一个子目录。
2. 打开「RVC NeuroPilot 实验」，点「选择实验文件夹并运行」，在系统选择器中选该子目录。独立的 `:probe` 进程先将 LiteRT CPU 输出与参考逐元素比较并保存，再请求 NPU。普通应用 UID 即可运行本探针。
3. 完成后点「复制报告」。它也保存在应用私有目录的 `files/last-probe.txt`，运行日志标签为 `RVC-MTK-PROBE`。报告记录设备、系统、进程、实际库目录、输入输出形状、创建会话耗时、首次调用耗时和随后 10 次调用的 p50／p95。输入复制、调用和读回以微秒分别报告。当前调用未启用 LiteRT 的应用编译缓存，缓存命中的加载时间需另测。
4. 数值检查要求每个元素有限，绝对差须在 `1e-4 + 1e-3 × |参考值|` 以内。系统接口不可用、运行失败或误差超限时，报告使用已经验证并保存的 CPU 输出。若连输入或 CPU 参考都无法验证，结果为 `NONE`。厂商驱动导致实验进程退出时，界面可根据已落盘的 CPU 结果报告回退。

这份报告中的耗时只覆盖给定的模型阶段。NPU 请求成功且输出通过后，节点数和分区数仍记录为未知。设备上整图覆盖、MicMask 注入进程可见性、端到端延迟、发热和音质均待真机验证。
