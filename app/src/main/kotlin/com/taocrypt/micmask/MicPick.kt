package com.taocrypt.micmask

import android.media.AudioDeviceInfo

/**
 * 3.0.x：输入通道「指定设备」（ai_mic = 4）的共用规则，App 界面、传音开麦（LinkHub）和注入进程（pickMic）都用这一份。
 * 设备编号每次插拔都会变，所以按「类型|名称」记住（[key]）；找不到同名设备就找同类型的，再找不到由调用方回退「自动」。
 * 外接输入的「自动」优先级：USB 耳机 > USB 设备（OTG 声卡多报这个）> USB 配件 > 有线耳机 > 线路输入。
 */
object MicPick {
    /** 22 USB 耳机、11 USB 设备、12 USB 配件、3 有线耳机、5 模拟线路、6 数字线路 */
    val EXT_TYPES = listOf(AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL)

    fun key(d: AudioDeviceInfo): String = "${d.type}|${d.productName}"

    /** 当前接着的外接输入（不含机身麦、蓝牙、注入通道），同一类型同名只留一个 */
    fun ext(mics: Collection<AudioDeviceInfo>): List<AudioDeviceInfo> =
        mics.filter { it.type in EXT_TYPES }.distinctBy { key(it) }.sortedBy { EXT_TYPES.indexOf(it.type) }

    /** 「自动」选的外接输入，没有返回 null（调用方再用机身麦） */
    fun auto(mics: Collection<AudioDeviceInfo>): AudioDeviceInfo? =
        EXT_TYPES.firstNotNullOfOrNull { t -> mics.firstOrNull { it.type == t } }

    fun typeOf(key: String): Int = key.substringBefore('|').toIntOrNull() ?: -1
    fun nameOf(key: String): String = key.substringAfter('|', "")

    /** 按保存的 key 找设备：同类型同名 → 同类型；都没有返回 null */
    fun find(mics: Collection<AudioDeviceInfo>, key: String): AudioDeviceInfo? {
        if (key.isEmpty()) return null
        val t = typeOf(key); val n = nameOf(key)
        return mics.firstOrNull { it.type == t && it.productName?.toString() == n } ?: mics.firstOrNull { it.type == t }
    }

    /** 类型的中文名（界面再经 tr 翻译） */
    fun typeLabel(t: Int): String = when (t) {
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB 设备"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB 配件"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> "线路输入"
        else -> "外接设备"
    }

    /** 日志用：「USB 设备 UP2」 */
    fun describe(key: String): String = typeLabel(typeOf(key)) + nameOf(key).let { if (it.isBlank()) "" else " $it" }

    /** 日志用：ai_mic 的名字 */
    fun modeLabel(mode: Int, key: String = ""): String = when (mode) {
        1 -> "机身麦"; 2 -> "耳机麦"; 3 -> "蓝牙耳机"; 4 -> "指定设备（${describe(key)}）"; else -> "自动"
    }
}
