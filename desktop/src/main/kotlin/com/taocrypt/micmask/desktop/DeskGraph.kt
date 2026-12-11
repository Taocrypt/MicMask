package com.taocrypt.micmask.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 声音设备参考图（0.1.0-alpha.6）：列出本机全部录音 / 播放设备，用户手动添加中间节点（如「RVC」「机架」），
 * 图上标出节点的建议输入（= MicMask「播放到」的设备在录音侧的对应端）和建议输出（= MicMask「输入通道」）。
 * **只作参考**：不改系统声音设置，也不碰任何第三方软件的设置；节点名只存在本机设置（graph_nodes）里。
 */
object DeskGraph {
    var nodes by mutableStateOf(load()); private set

    private fun load(): List<String> = Settings.get("graph_nodes").split('\n').map { it.trim() }.filter { it.isNotEmpty() }.take(8)
    private fun store(l: List<String>) { nodes = l; Settings.set("graph_nodes", l.joinToString("\n")) }

    fun add(name: String): Boolean {
        val n = name.trim().replace('\n', ' ').take(24)
        if (n.isEmpty() || n in nodes || nodes.size >= 8) return false
        store(nodes + n); DeskLink.addLog("声音设备参考图：添加节点「$n」"); return true
    }
    fun remove(name: String) { store(nodes - name) }
    fun move(name: String, up: Boolean) {
        val i = nodes.indexOf(name); val j = if (up) i - 1 else i + 1
        if (i < 0 || j !in nodes.indices) return
        store(nodes.toMutableList().also { it[i] = it[j]; it[j] = name })
    }

    /**
     * 播放设备在录音侧的对应端（虚拟线）：VB-CABLE「CABLE Input」↔「CABLE Output」、VoiceMeeter「Input」↔「Output」，
     * 其它虚拟声卡按名字里的 Input/Output、Playback/Recording 对调去录音设备里找；找不到返回 null。
     */
    fun captureSideOf(playName: String, ins: List<String>): String? {
        if (playName.isEmpty()) return null
        if (AudioIO.isCableInput(playName)) ins.firstOrNull { AudioIO.isCableOutput(it) }?.let { return it }
        val swaps = listOf("CABLE Input" to "CABLE Output", "Input" to "Output", "Playback" to "Recording", "In" to "Out")
        for ((a, b) in swaps) {
            if (!playName.contains(a, ignoreCase = true)) continue
            val want = playName.replace(a, b, ignoreCase = true)
            ins.firstOrNull { it.equals(want, ignoreCase = true) }?.let { return it }
            val stem = want.substringBefore('(').trim()
            ins.firstOrNull { stem.length >= 6 && it.contains(stem, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    /** 一张图的文字模型（界面与自测共用） */
    data class Model(
        /** MicMask「播放到」（收到的声音播到这里 = 第一个节点的建议输入） */
        val playTo: String,
        /** 「播放到」在录音侧的对应端（节点里选它当输入）；不是虚拟线时为空 */
        val playToCapture: String,
        /** MicMask「输入通道」（最后一个节点的建议输出接到这里，发给对方） */
        val inputLabel: String,
        val nodes: List<String>,
        /** 提示（回环、没装虚拟线等） */
        val warnings: List<String>,
    )

    fun model(playTo: String, ins: List<String>, inputKey: String, inputLabel: String, nodes: List<String> = this.nodes): Model {
        val cap = captureSideOf(playTo, ins) ?: ""
        val w = ArrayList<String>()
        val inDev = DeskLink.resolveInput(inputKey)?.name ?: when {
            inputKey.startsWith("dev:") -> inputKey.removePrefix("dev:")
            inputKey.startsWith("pulse:") -> inputKey.removePrefix("pulse:")
            else -> ""
        }
        if (nodes.isEmpty() && AudioIO.isDeviceSelectionKey(inputKey) && cap.isNotEmpty() && inDev.equals(cap, ignoreCase = true))
            w += tr("「输入通道」正好是「播放到」那条虚拟线的另一端：中间没有处理软件时，收到的声音会被原样发回去（回环）")
        if (nodes.isNotEmpty() && cap.isEmpty() && playTo.isNotEmpty() && !AudioIO.isCableInput(playTo))
            w += tr(if (DesktopPlatform.isLinux) "「播放到」不是虚拟音频端点：可在 Linux 虚拟麦克风卡片创建 PipeWire/PulseAudio 虚拟端点，再按需配置音频路由" else "「播放到」不是虚拟声卡：节点软件要从扬声器以外的地方取声音时，建议装 VB-CABLE 等虚拟线")
        if (nodes.isNotEmpty() && inputKey == "phone") w += tr("「输入通道」是「手机麦克风」：节点处理后的声音不会被发出去，请改成节点软件的输出")
        return Model(playTo, cap, inputLabel, nodes, w)
    }
}
