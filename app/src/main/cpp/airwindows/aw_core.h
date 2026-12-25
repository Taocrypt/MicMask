// MicMask：airwindows 效果的最小包装（不依赖 JNI，沙箱测试程序与 JNI 共用）。
// 效果源码来自 baconpaul/airwin2rack（MIT）里的 airwindows（Chris Johnson，MIT），见同目录 README.micmask / LICENSE。
// 不用 AirwinRegistry（静态注册对象的初始化顺序问题，而且会把全部 500 多个效果都链接进来），这里按名字直接实例化选中的类。
#pragma once

#include "airwin_consolidated_base.h"

namespace mmaw {

// 按效果名（与 airwindows 原名一致，区分大小写）新建一个实例，已 setSampleRate(sr)；名字不认识返回 nullptr。
AirwinConsolidatedBase *create(const char *name, float sr);
// 参数个数（实例里取不到时用注册表里的 kNumParameters）
int numParams(const char *name);
// 内置效果名列表（以 nullptr 结尾）
const char *const *names();

// 单声道处理包装：L=R 送入，输出取 (L+R)/2。scratch 为调用方预先分配的 3 块 n 长缓冲（不在音频线程分配）。
struct Mono {
    AirwinConsolidatedBase *fx = nullptr;
    int cap = 0;
    float *inR = nullptr, *outL = nullptr, *outR = nullptr;
    Mono(AirwinConsolidatedBase *f, int maxBlock);
    ~Mono();
    Mono(const Mono &) = delete;
    Mono &operator=(const Mono &) = delete;
    // 原地处理 buf[0..n)；n 超过 maxBlock 时按 maxBlock 分段。返回本次被置零的非法样本数（NaN / Inf / 超大值）
    int process(float *buf, int n);
};

} // namespace mmaw
