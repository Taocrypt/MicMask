# QNN HTP 后端垫片（feat/qnn-shim 起已接入构建）

源码已移到 `app/src/main/cpp/qnnshim/qnnshim.c`，由 app 的 CMake 编成 `libmicmask_qnnshim.so`（arm64-v8a，随 APK；QNN 库仍由用户下载、不进 APK）。
App 侧用法见 `app/src/main/kotlin/com/taocrypt/micmask/QnnShim.kt`（复制到 QNN 加载目录、JNI 探测、进程级读写锁、缓存名 _g<配置>）。
本目录只留沙箱验证脚本。以下为原型说明（仍适用）。

`qnnshim.c`（现 app/src/main/cpp/qnnshim/）：ORT QNN EP 的 `backend_path` 指向它编出的 so；它加载真正的 libQnnHtp.so，把 HTP 接口提供者函数表里的 graphCreate
就地换成包装函数，在每次 graphCreate 时按环境变量 `MM_QNN_GCFG`（如 `15=0`、`15=0,16=1`）追加 HTP 自定义图配置：

- 15 = QNN_HTP_GRAPH_CONFIG_OPTION_ADVANCED_ACTIVATION_FUSION（0 = 禁用 Conv + 高级激活融合，与 onnxruntime-qnn PR #1315 的
  `disable_htp_advanced_activation_fusion=1` 等价）
- 16 = QNN_HTP_GRAPH_CONFIG_OPTION_HIGH_PRECISION_SIGMOID（1 = 高精度 Sigmoid；ORT 未暴露）

`MM_QNN_HTP_REAL` 指定真库路径（缺省：垫片同目录的 libQnnHtp.so）。不设 `MM_QNN_GCFG` 时原样调用。
只在首次编译时起作用；从 EP 上下文缓存加载不调用 graphCreate。

单独编译（沙箱验证可编，约 12 KB；正式由 CMake 编）：
`$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang --target=aarch64-linux-android26 -O2 -fvisibility=hidden -shared -fPIC -o libmicmask_qnnshim.so app/src/main/cpp/qnnshim/qnnshim.c -ldl -llog`
x86 模拟器用：`x86_64-linux-gnu-gcc -O2 -fvisibility=hidden -shared -fPIC -I$JAVA_HOME/include -I$JAVA_HOME/include/linux -o libQnnShim.so qnnshim.c -ldl -lpthread`

`sandbox/`：x86 HTP 模拟验证用（onnxruntime-qnn v2.9.0 linux-x64 包 + onnxruntime-linux-x64 1.30.0，qemu-user 跑在 aarch64 沙箱）：
drv.c（ORT C API 驱动，插件 EP），run_small.sh / run_maskhead.sh / guard.sh（内存守护）/ cmp.py / mkcmp.py / mk_maskhead.py。
结果见 docs/notes/ort-qnn-fusion-eval-2026-12-29.md。

思路参考 zoompilot/jetlink android/qnn/htp_no_activation_fusion.c（MIT），代码为重写（不复制 QnnInterface_t，改为就地替换函数指针）。
