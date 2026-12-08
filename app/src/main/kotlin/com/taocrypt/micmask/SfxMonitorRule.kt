package com.taocrypt.micmask

/**
 * 2.1.4-alpha.4：送麦时「送麦时外放」要不要在 App 里用媒体流再放一份给自己听（纯规则，不调 tr()，有 JVM 单测）。
 *
 * 注入服务的耳返 / 录制预览自 alpha.58 起只取人声（InjectorService.voiceTap 在 mixSfx 之前），音效只进麦克风，
 * 所以耳返开着也听不到音效。旧逻辑「耳返开 + 在送麦 → 跳过本地外放」会让两头都听不到（12-08 真机实测）。
 * 现在只看开关本身；[MONITOR_HAS_SFX] 只在将来耳返真的混入音效时才改为 true，届时才需要跳过以免重复播放。
 */
object SfxMonitorRule {
    /** 注入服务耳返里是否含音效：alpha.58 起不含（voiceTap 在 mixSfx 之前） */
    const val MONITOR_HAS_SFX = false

    /**
     * [monSwitch] 当前素材对应的「送麦时外放」开关（音效包 / 本地音频各一个）；
     * [earMonitor] 实时耳返开关；[injLive] 注入通道在运行（在送麦）。返回 true = 本地再放一份
     */
    fun playLocal(monSwitch: Boolean, earMonitor: Boolean, injLive: Boolean): Boolean =
        monSwitch && !(MONITOR_HAS_SFX && earMonitor && injLive)

    /** 日志用：本地听到音效的途径 */
    fun localPath(monSwitch: Boolean, earMonitor: Boolean, injLive: Boolean): String = when {
        playLocal(monSwitch, earMonitor, injLive) -> "App 媒体流外放"
        monSwitch -> "耳返"
        else -> "无（送麦时外放关）"
    }
}
