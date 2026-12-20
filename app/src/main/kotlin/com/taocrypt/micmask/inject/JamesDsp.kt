package com.taocrypt.micmask.inject

import org.json.JSONObject

/**
 * 可选 JamesDSP 引擎（libjamesdsp，James Fung，GPL-2.0 按「任一版本」随本项目以 GPL-3.0 发布；源码与许可见 app/src/main/cpp/jamesdsp/）。
 * 原生库是单独的 libmicmask_jdsp.so；加载失败时 [available] = false，声卡其余部分照常。
 * 单声道进：复制成立体声处理后取左声道。必须在同一个音频线程上调用（见 [JdspStage]）。
 */
class JamesDsp(sr: Int, block: Int = 480) {
    companion object {
        val available: Boolean by lazy { runCatching { System.loadLibrary("micmask_jdsp"); true }.getOrDefault(false) }
        @JvmStatic private external fun nCreate(sr: Int, block: Int): Long
        @JvmStatic private external fun nFree(h: Long)
        @JvmStatic private external fun nProcess(h: Long, buf: FloatArray, n: Int)
        @JvmStatic private external fun nReverb(h: Long, on: Boolean, preset: Int)
        @JvmStatic private external fun nBass(h: Long, on: Boolean, maxGain: Float)
        @JvmStatic private external fun nTube(h: Long, on: Boolean, db: Float)
        @JvmStatic private external fun nLimiter(h: Long, th: Float, rel: Float)
        @JvmStatic private external fun nPostGain(h: Long, db: Float)
        @JvmStatic private external fun nLiveprog(h: Long, on: Boolean, code: String?): Int
    }
    private var h = if (available) runCatching { nCreate(sr, block) }.getOrDefault(0L) else 0L
    val ok get() = h != 0L
    fun process(x: FloatArray, n: Int) { if (h != 0L) nProcess(h, x, n) }
    fun reverb(on: Boolean, preset: Int) { if (h != 0L) nReverb(h, on, preset) }
    fun bass(on: Boolean, maxGain: Float) { if (h != 0L) nBass(h, on, maxGain) }
    fun tube(on: Boolean, db: Float) { if (h != 0L) nTube(h, on, db) }
    fun limiter(thDb: Float, relMs: Float) { if (h != 0L) nLimiter(h, thDb, relMs) }
    fun postGain(db: Float) { if (h != 0L) nPostGain(h, db) }
    /** >0 成功；<=0 为 libjamesdsp 的错误码（脚本语法错等） */
    fun liveprog(on: Boolean, code: String?): Int = if (h != 0L) nLiveprog(h, on, code) else -100
    fun release() { if (h != 0L) { nFree(h); h = 0L } }
}

/**
 * JamesDSP 的设置（只用于虚拟声卡）。reverbPreset 为 libjamesdsp 的 progenitor 预设编号（0..）；
 * bassGain 为动态低音最大增益 dB；tubeDb 为电子管驱动 dB（-3..12）；limTh dBFS、limRel ms；post 输出增益 dB；live 为 EEL2 脚本文本。
 */
data class JdspCfg(
    val on: Boolean = false,
    val reverbOn: Boolean = false, val reverbPreset: Int = 0,
    val bassOn: Boolean = false, val bassGain: Float = 6f,
    val tubeOn: Boolean = false, val tubeDb: Float = 2f,
    val limTh: Float = -0.1f, val limRel: Float = 60f, val post: Float = 0f,
    val liveOn: Boolean = false, val liveName: String = "", val live: String = "",
) {
    fun toJson(): String = JSONObject().put("on", on).put("rv", reverbOn).put("rp", reverbPreset).put("bo", bassOn).put("bg", bassGain.toDouble())
        .put("to", tubeOn).put("td", tubeDb.toDouble()).put("lt", limTh.toDouble()).put("lr", limRel.toDouble()).put("pg", post.toDouble())
        .put("lo", liveOn).put("ln", liveName).put("lp", live).toString()
    companion object {
        const val MAGIC = 0x4A445350   // "JDSP"
        /** libjamesdsp progenitor 混响预设名（与 reverb.c 的 sf_reverb_preset 枚举顺序一致，界面用 tr() 显示） */
        val REVERB_PRESETS = listOf("默认", "小厅 1", "小厅 2", "中厅 1", "中厅 2", "大厅 1", "大厅 2", "小房间 1", "小房间 2", "中房间 1", "中房间 2",
            "大房间 1", "大房间 2", "中等早期反射 1", "中等早期反射 2", "明亮板式", "低沉板式", "长混响 1", "长混响 2")
        fun fromJson(s: String?): JdspCfg = runCatching {
            val o = JSONObject(s ?: return JdspCfg())
            JdspCfg(o.optBoolean("on"), o.optBoolean("rv"), o.optInt("rp"), o.optBoolean("bo"), o.optDouble("bg", 6.0).toFloat(),
                o.optBoolean("to"), o.optDouble("td", 2.0).toFloat(), o.optDouble("lt", -0.1).toFloat(), o.optDouble("lr", 60.0).toFloat(),
                o.optDouble("pg", 0.0).toFloat(), o.optBoolean("lo"), o.optString("ln"), o.optString("lp"))
        }.getOrDefault(JdspCfg())
    }
    fun write(d: android.os.Parcel) {
        d.writeInt(MAGIC); d.writeInt(if (on) 1 else 0); d.writeInt(if (reverbOn) 1 else 0); d.writeInt(reverbPreset)
        d.writeInt(if (bassOn) 1 else 0); d.writeFloat(bassGain); d.writeInt(if (tubeOn) 1 else 0); d.writeFloat(tubeDb)
        d.writeFloat(limTh); d.writeFloat(limRel); d.writeFloat(post); d.writeInt(if (liveOn) 1 else 0); d.writeString(live)
    }
}

fun readJdspCfg(d: android.os.Parcel): JdspCfg? {
    if (d.dataAvail() < 4) return null
    val pos = d.dataPosition()
    if (d.readInt() != JdspCfg.MAGIC) { d.setDataPosition(pos); return null }
    return runCatching {
        JdspCfg(d.readInt() != 0, d.readInt() != 0, d.readInt(), d.readInt() != 0, d.readFloat(), d.readInt() != 0, d.readFloat(),
            d.readFloat(), d.readFloat(), d.readFloat(), d.readInt() != 0, "", d.readString().orEmpty())
    }.getOrNull()
}

/**
 * 注入线程上的 JamesDSP 一级：设置从 Binder 线程放进 [pending]，在音频线程 [process] 开头取出并下发，原生对象只在音频线程碰。
 * 关着时什么也不做（不加载 .so）。
 */
class JdspStage(private val sr: Int) {
    @Volatile private var pending: JdspCfg? = null
    private var cur = JdspCfg(); private var jd: JamesDsp? = null
    /** 最近一次 liveprog 编译结果（>0 成功）；未编译 0 */
    @Volatile var liveResult = 0; private set
    fun set(c: JdspCfg) { pending = c }
    fun process(x: FloatArray, n: Int) {
        pending?.let { pending = null; apply(it) }
        if (!cur.on) return
        jd?.process(x, n)
    }
    private fun apply(c: JdspCfg) {
        val old = cur; cur = c
        if (!c.on) return
        if (jd == null) { if (!JamesDsp.available) { cur = c.copy(on = false); return }; jd = JamesDsp(sr).takeIf { it.ok } ?: run { cur = c.copy(on = false); return } }
        val j = jd!!; val first = !old.on
        if (first || old.reverbOn != c.reverbOn || old.reverbPreset != c.reverbPreset) j.reverb(c.reverbOn, c.reverbPreset)
        if (first || old.bassOn != c.bassOn || old.bassGain != c.bassGain) j.bass(c.bassOn, c.bassGain)
        if (first || old.tubeOn != c.tubeOn || old.tubeDb != c.tubeDb) j.tube(c.tubeOn, c.tubeDb)
        if (first || old.limTh != c.limTh || old.limRel != c.limRel) j.limiter(c.limTh, c.limRel)
        if (first || old.post != c.post) j.postGain(c.post)
        if (first || old.liveOn != c.liveOn || old.live != c.live) liveResult = if (c.liveOn && c.live.isNotBlank()) j.liveprog(true, c.live) else { j.liveprog(false, null); 0 }
    }
    fun release() { jd?.release(); jd = null }
}
