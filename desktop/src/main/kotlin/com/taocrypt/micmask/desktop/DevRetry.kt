package com.taocrypt.micmask.desktop

/**
 * 音频设备出错后的重试节奏与回退规则（12-09 A1，纯函数，自测覆盖；不调 tr）。
 * 睡眠唤醒、音频服务重启、驱动重载时 WASAPI 报 device lost；设备一般几秒内就能重新打开。
 *  - 第 n 次失败后等 [delayMs]：1 / 2 / 4 秒（快速重试 [QUICK] 次），之后每 10 秒一次；
 *  - 快速重试用完后才考虑临时改用系统默认设备（[fallbackAllowed]），而且只在「所选不是系统默认、不是虚拟线 / 处理链输出、
 *    系统默认本身也不是虚拟线」时：否则会把手机声音外放到扬声器，或把电脑真麦 / 别的声音发出去。
 */
object DevRetry {
    const val QUICK = 3
    const val SLOW_MS = 10_000L

    fun delayMs(fails: Int): Long = when {
        fails <= 0 -> 0L
        fails <= QUICK -> 1000L shl (fails - 1)
        else -> SLOW_MS
    }

    fun fallbackAllowed(fails: Int, wantIsDefault: Boolean, wantVirtual: Boolean, defaultVirtual: Boolean): Boolean =
        fails > QUICK && !wantIsDefault && !wantVirtual && !defaultVirtual
}
