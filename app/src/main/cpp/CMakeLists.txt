# MicMask 原生声码器（NEON fp16 NSF-HiFiGAN dec），只出 arm64-v8a。
# 内核移植自 nasuiyile/mobile-rvc（MIT），见 vocoder/*.cpp 文件头与 notices/。
cmake_minimum_required(VERSION 3.22)
project(micmask_vocoder C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(micmask_vocoder SHARED
  cpu_affinity.cpp
  live_decimator.cpp
  vocoder/conv_f32.cpp
  vocoder/conv_f16.cpp
  vocoder/native_decoder.cpp
  vocoder/jni_vocoder.cpp
  # 进程内供音（Zygisk 模块）写入端：布局头文件与模块共用
  shm/jni_shm.cpp
  # 第 6 轮：Tailscale 插件宿主进程（:ts）加载插件前 chdir 到可写目录（见 proc/jni_proc.cpp）
  proc/jni_proc.cpp
  # 虚拟声卡输入降噪：RNNoise v0.1.1（Xiph，BSD-3，见 rnnoise/COPYING）
  rnnoise/denoise.c rnnoise/rnn.c rnnoise/rnn_data.c rnnoise/pitch.c rnnoise/kiss_fft.c rnnoise/celt_lpc.c
  rnnoise/jni_rnnoise.c
  # kX 机架：FX8010 DSP 指令解释器（自写；语义依据 kX Project 头文件与文档，见 kx/kx_engine.h）
  kx/kx_engine.cpp kx/jni_kx.cpp)
target_include_directories(micmask_vocoder PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/../../../../tools/magisk-module/native)
target_compile_options(micmask_vocoder PRIVATE -O3 -fvisibility=hidden -ffunction-sections -fdata-sections
  -Wall -Wextra -Wno-unused-parameter)
if(ANDROID_ABI STREQUAL "arm64-v8a")
  # fp16 内核只在运行时检测到 asimdhp+fphp 后才调用，库本身仍能在 ARMv8.0 上加载
  set_source_files_properties(vocoder/conv_f16.cpp PROPERTIES COMPILE_OPTIONS "-march=armv8.2-a+fp16")
endif()
set_source_files_properties(rnnoise/denoise.c rnnoise/rnn.c rnnoise/rnn_data.c rnnoise/pitch.c rnnoise/kiss_fft.c rnnoise/celt_lpc.c rnnoise/jni_rnnoise.c
  PROPERTIES COMPILE_OPTIONS "-w")
set_source_files_properties(live_decimator.cpp PROPERTIES COMPILE_OPTIONS "-ffp-contract=off")
# kX 解释器热循环：无论 CMAKE_BUILD_TYPE（debug 包为 Debug）都按 Release 级优化编译。
# test9 核对过 debug 包的 compile_commands.json：kx_engine.cpp 实际是 "-g … -O3"（目标级 -O3 排在构建类型标志之后生效），
# 这里再按源文件钉一次 -O3 并关掉 assert，防止以后改构建类型 / 工具链默认标志把它降回 -O0。
set_source_files_properties(kx/kx_engine.cpp PROPERTIES COMPILE_OPTIONS "-O3;-DNDEBUG")
target_link_libraries(micmask_vocoder PRIVATE log)
target_link_options(micmask_vocoder PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)

# 虚拟声卡可选 JamesDSP 引擎：libjamesdsp（James Fung，GPL-2.0，按「任一版本」条款以 GPL-3.0 随本项目发布；
# 个别文件另有 MIT / BSD 等许可，见各文件头与 jamesdsp/README.micmask）。单独一个 .so，加载失败时声卡照常工作。
file(GLOB_RECURSE MM_JDSP_SRC CONFIGURE_DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/jamesdsp/jdsp/*.c)
add_library(micmask_jdsp SHARED ${MM_JDSP_SRC} jamesdsp/EELStdOutExtension.c jamesdsp/jni_jamesdsp.c)
target_include_directories(micmask_jdsp PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/jamesdsp/jdsp ${CMAKE_CURRENT_SOURCE_DIR}/jamesdsp)
target_compile_options(micmask_jdsp PRIVATE -std=gnu11 -O2 -ffunction-sections -fdata-sections -w
  -Wno-error=incompatible-pointer-types -Wno-error=implicit-int -Wno-error=implicit-function-declaration -Wno-error=int-conversion)
target_link_libraries(micmask_jdsp PRIVATE log m)
target_link_options(micmask_jdsp PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)

# 虚拟声卡可选 airwindows 效果插槽：airwindows（Chris Johnson，MIT），取自 baconpaul/airwin2rack（MIT）的 AirwinConsolidated 改写版，
# 只编选中的二十几个效果（见 airwindows/README.micmask）。单独一个 .so，加载失败时声卡照常工作、界面隐藏该分组。
# 不加 -march / -ffast-math：保持 arm64-v8a 基线（armv8-a，无 SVE），并保留效果里依赖精确比较的防次正规数写法与 NaN 检查。
# -O3：沙箱对拍 23 个效果输出与 -O2 逐位相同（耗时基本不变）；另试过 -fno-math-errno / -fomit-frame-pointer，同样逐位相同但没有可测收益，不加。
# 主要提速在源码：aw_dither.h（32 位浮点抖动那行原本每样本走软件四精度 long double，改成逐位等价的快速版，单效果省约一半耗时）。
file(GLOB MM_AW_SRC CONFIGURE_DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/airwindows/autogen_airwin/*.cpp)
add_library(micmask_aw SHARED ${MM_AW_SRC} airwindows/airwin_consolidated_base.cpp airwindows/aw_core.cpp airwindows/jni_airwindows.cpp)
target_include_directories(micmask_aw PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/airwindows)
target_compile_options(micmask_aw PRIVATE -O3 -DNDEBUG -fvisibility=hidden -ffunction-sections -fdata-sections -w)
target_link_libraries(micmask_aw PRIVATE log m)
target_link_options(micmask_aw PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)

# 软件回声消除可选 LocalVQE 后端（实验）：localai-org/LocalVQE（Apache-2.0，ggml MIT），配置时按固定提交拉源码（含 ggml 子模块，
# 其 CMake 会给 ggml 打 ggml_gru 补丁）；只编 C API + 依赖的静态库（EXCLUDE_FROM_ALL，测试程序不编）。
# OpenMP 关掉（免得多带 libomp.so）；运行时 .so 或模型缺失时 App 自动退回 AEC3。
option(MM_LOCALVQE "Build LocalVQE AEC backend" ON)
if(MM_LOCALVQE AND ANDROID_ABI STREQUAL "arm64-v8a")
  include(FetchContent)
  set(CMAKE_POSITION_INDEPENDENT_CODE ON)
  FetchContent_Declare(localvqe
    GIT_REPOSITORY https://github.com/localai-org/LocalVQE.git
    GIT_TAG cf5bac96b3b1b49d6b0ca2ca2d75534785fc038c
    GIT_SUBMODULES ggml/vendor/ggml
    GIT_PROGRESS FALSE)
  FetchContent_GetProperties(localvqe)
  if(NOT localvqe_POPULATED)
    FetchContent_Populate(localvqe)
  endif()
  set(LOCALVQE_BUILD_SHARED OFF CACHE BOOL "" FORCE)
  set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
  add_subdirectory(${localvqe_SOURCE_DIR}/ggml ${CMAKE_BINARY_DIR}/localvqe EXCLUDE_FROM_ALL)
  add_library(micmask_lvqe SHARED localvqe/jni_localvqe.cpp ${localvqe_SOURCE_DIR}/ggml/localvqe_api.cpp)
  target_include_directories(micmask_lvqe PRIVATE ${localvqe_SOURCE_DIR}/ggml)
  target_compile_definitions(micmask_lvqe PRIVATE LOCALVQE_BUILD)
  target_compile_options(micmask_lvqe PRIVATE -O2 -fvisibility=hidden -w)
  target_link_libraries(micmask_lvqe PRIVATE dvqe_graph log)
  target_link_options(micmask_lvqe PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)
endif()

# QNN HTP 后端垫片（feat/qnn-shim，实验）：ORT QNN EP 的 backend_path 指向它，它加载用户下载的真 libQnnHtp.so（不随 APK 分发），
# 建图时按环境变量 MM_QNN_GCFG 追加 HTP 自定义图配置（如 15=0 关高级激活融合、16=1 高精度 Sigmoid）。只链 libdl / liblog，不含高通头文件与代码。
add_library(micmask_qnnshim SHARED qnnshim/qnnshim.c)
target_compile_options(micmask_qnnshim PRIVATE -O2 -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter)
target_link_libraries(micmask_qnnshim PRIVATE dl log)
target_link_options(micmask_qnnshim PRIVATE -Wl,-z,max-page-size=16384)
