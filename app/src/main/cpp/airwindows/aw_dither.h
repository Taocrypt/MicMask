// MicMask 修补（自写，GPL-3.0 随本项目）：airwindows 32 位浮点抖动那一行的逐位等价快速版。
//
// 原式（各效果 processReplacing 末尾，L / R 各一次）：
//     inputSample += ((double(fpd)-uint32_t(0x7fffffff)) * C * pow(2,expon+62));     // C = 5.5e-36l 或 3.553e-44l（long double）
// arm64 上 long double 是 IEEE 四精度（113 位尾数），没有硬件支持：每个样本每个声道要走 3 次软件四精度运算
// （__multf3 / __addtf3 / __trunctfdf2）外加一次 pow()，在手机小核上占了单个效果的大半耗时。
//
// 快速路径（Ziv 式「先算近似、离舍入边界够远就采用，否则回退原式」）：
//   1. Ph = A × double(C) × 2^(expon+62)（双精度近似；2^n 直接拼位，不调 pow），与原式里的四精度值相差 ≤ 2^-50.5 |Ph|；
//   2. TwoSum 得到 x + Ph 的精确和 s + e（s = 双精度舍入结果，|e| ≤ ulp(s)/2）；
//   3. 原式结果 = 把「x + 四精度抖动值」先舍入到四精度、再舍入到双精度。只要 s + e 离 s 两侧的舍入中点足够远
//      （距离 > 2^-46 |Ph| + 2^-100 |s|，覆盖近似误差和四精度那一次舍入），两次舍入都落回 s，结果逐位等于 s；
//   4. 否则（概率约 1/65536 样本，或 s 为 0 / 2 的整数次幂 / 次正规 / 非有限）原样执行原式。
//   另：x 恰为 ±0 时直接按「一次四精度乘法再转双精度」算（见函数内注释，同样逐位相同），否则 x = 0 时第 3 步的判据永远不满足、每样本都走原式。
// 所以输出与原式逐位相同（沙箱 bench 23 个效果输出哈希与改前一致，另有随机 / 边界值逐一对拍，见 work/awtest/dither_check.cpp）。
// 只在 long double 至少 113 位尾数时启用快速路径；其它平台（long double = double 或 x87 80 位）一律走原式。
#pragma once

#include <cfloat>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace mmaw {

inline double ditherSlow(double x, uint32_t fpd, int expon, long double c)
{
    x += ((double(fpd) - uint32_t(0x7fffffff)) * c * pow(2, expon + 62));
    return x;
}

// c 必须是原式里的 long double 常量本身（5.5e-36l / 3.553e-44l），chi = (double)c
inline double dither(double x, uint32_t fpd, int expon, long double c, double chi)
{
#pragma clang fp contract(off)
#if LDBL_MANT_DIG >= 113
    const int n = expon + 62;
    if (n > -1000 && n < 1000) {
        uint64_t pb = (uint64_t)(n + 1023) << 52;
        double p2;
        std::memcpy(&p2, &pb, 8);
        // x 恰为 ±0（门 / 静音类效果输出整段 0 时）：原式 = 0 + 四精度(A×C)×2^n，加 0 不改值（A = 0 时两边都是 +0），
        // 乘 2 的整数次幂与舍入可交换（此处不会上 / 下溢），所以 = double(四精度(A×C)) × 2^n：一次软件四精度乘法，省掉 pow 与加法。
        if (x == 0.0)
            return (double)((long double)(double(fpd) - uint32_t(0x7fffffff)) * c) * p2;
        const double ph = ((double(fpd) - 2147483647.0) * chi) * p2;
        const double s = x + ph;
        const double bb = s - x;
        const double e = (x - (s - bb)) + (ph - bb);
        uint64_t sb;
        std::memcpy(&sb, &s, 8);
        const uint64_t ex = (sb >> 52) & 0x7ff;
        if (ex > 53 && ex < 0x7ff && (sb & 0xfffffffffffffULL) != 0) {
            uint64_t ub = (ex - 52) << 52;   // ulp(s)
            double ulp;
            std::memcpy(&ulp, &ub, 8);
            const double dist = std::fabs(std::fabs(e) - 0.5 * ulp);
            const double margin = std::fabs(ph) * 0x1p-46 + std::fabs(s) * 0x1p-100;
            if (dist > margin)
                return s;
        }
    }
#else
    (void)chi;
#endif
    return ditherSlow(x, fpd, expon, c);
}

// 变体（Compresaturator 的写法）：inputSample += static_cast<int32_t>(fpd) * C * pow(2,expon+62);（C = 5.960464655174751e-36L）
// 抖动量的整数部分是 int32_t(fpd)（而不是 fpd - 0x7fffffff），其余同上；误差分析不变（整数在双精度里精确，C 与 2^n 同样处理）。
inline double ditherSlowI32(double x, uint32_t fpd, int expon, long double c)
{
    x += static_cast<int32_t>(fpd) * c * pow(2, expon + 62);
    return x;
}

inline double ditherI32(double x, uint32_t fpd, int expon, long double c, double chi)
{
#pragma clang fp contract(off)
#if LDBL_MANT_DIG >= 113
    const int n = expon + 62;
    if (n > -1000 && n < 1000) {
        uint64_t pb = (uint64_t)(n + 1023) << 52;
        double p2;
        std::memcpy(&p2, &pb, 8);
        if (x == 0.0)   // 同上
            return (double)((long double)static_cast<int32_t>(fpd) * c) * p2;
        const double ph = (double(static_cast<int32_t>(fpd)) * chi) * p2;
        const double s = x + ph;
        const double bb = s - x;
        const double e = (x - (s - bb)) + (ph - bb);
        uint64_t sb;
        std::memcpy(&sb, &s, 8);
        const uint64_t ex = (sb >> 52) & 0x7ff;
        if (ex > 53 && ex < 0x7ff && (sb & 0xfffffffffffffULL) != 0) {
            uint64_t ub = (ex - 52) << 52;   // ulp(s)
            double ulp;
            std::memcpy(&ulp, &ub, 8);
            const double dist = std::fabs(std::fabs(e) - 0.5 * ulp);
            const double margin = std::fabs(ph) * 0x1p-46 + std::fabs(s) * 0x1p-100;
            if (dist > margin)
                return s;
        }
    }
#else
    (void)chi;
#endif
    return ditherSlowI32(x, fpd, expon, c);
}

} // namespace mmaw

// 各 Proc.cpp 里替换原式用：MMAW_DITHER(inputSampleL, fpdL, 5.5e-36l)
#define MMAW_DITHER(X, FPD, C) X = mmaw::dither(X, FPD, expon, C, (double)(C))
#define MMAW_DITHER_I32(X, FPD, C) X = mmaw::ditherI32(X, FPD, expon, C, (double)(C))
