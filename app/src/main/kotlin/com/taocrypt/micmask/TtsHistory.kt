package com.taocrypt.micmask

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * TTS 生成历史（阶段 C2-21）：最近的合成结果连同文本、后端、音色 / 语气、种子和参数；
 * TTS 页可一键复用种子与参数、复制文案、分享 / 导出 WAV。
 *
 * 和「常用语音」（[TtsLibrary]，LFU 收藏、给送麦用）分开：历史按时间倒序，只留最近的，满了从最旧的删。
 * 上限 [MAX] 条、WAV 合计 [MAX_BYTES]（32 kHz 16 位约 64 KB/秒，100 MB 约 27 分钟）。
 *
 * 落盘：`<外部私有目录>/tts_history/index.json`（数组，新的在前）+ 每条一个 WAV 副本 `<id>.wav`。
 * 索引坏了就当空的，不影响合成。
 */
object TtsHistory {
    const val MAX = 30
    const val MAX_BYTES = 100L shl 20

    private const val INDEX = "index.json"

    data class Entry(
        val id: String,
        val time: Long,
        val text: String,
        val backend: String,
        /** GSV 语气 key / M5 音色名 / 远程为 "-" */
        val voice: String,
        val seed: Long,
        val temperature: Float,
        val topK: Int,
        val topP: Float,
        val repetition: Float,
        /** 切句方式 id（[TtsText.Cut]）、段间停顿、GSV 首段切短 */
        val cut: String,
        val pauseMs: Int,
        val leadChunk: Boolean,
        val seconds: Float,
        val elapsedMs: Long,
        val firstChunkMs: Long,
        val fileName: String,
    ) {
        fun toJson(): JSONObject = JSONObject().put("id", id).put("time", time).put("text", text).put("backend", backend).put("voice", voice)
            .put("seed", seed).put("temperature", temperature.toDouble()).put("topK", topK).put("topP", topP.toDouble())
            .put("repetition", repetition.toDouble()).put("cut", cut).put("pauseMs", pauseMs).put("leadChunk", leadChunk)
            .put("seconds", seconds.toDouble()).put("elapsedMs", elapsedMs).put("firstChunkMs", firstChunkMs).put("file", fileName)

        companion object {
            fun fromJson(o: JSONObject) = Entry(
                id = o.getString("id"), time = o.optLong("time"), text = o.optString("text"), backend = o.optString("backend", TtsHub.GSV),
                voice = o.optString("voice", "calm"), seed = o.optLong("seed", -1L),
                temperature = o.optDouble("temperature", 1.0).toFloat(), topK = o.optInt("topK", 15), topP = o.optDouble("topP", 1.0).toFloat(),
                repetition = o.optDouble("repetition", 1.35).toFloat(), cut = o.optString("cut", TtsText.Cut.DEFAULT.id),
                pauseMs = o.optInt("pauseMs", TtsText.PAUSE_MS), leadChunk = o.optBoolean("leadChunk", true),
                seconds = o.optDouble("seconds", 0.0).toFloat(), elapsedMs = o.optLong("elapsedMs"), firstChunkMs = o.optLong("firstChunkMs"),
                fileName = o.getString("file"),
            )
        }
    }

    fun dir(ctx: Context): File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "tts_history").also { it.mkdirs() }
    fun file(ctx: Context, e: Entry): File = File(dir(ctx), e.fileName)

    @Synchronized fun list(ctx: Context): List<Entry> {
        val d = dir(ctx)
        return read(d).filter { File(d, it.fileName).isFile }
    }

    /** 收一条：WAV 拷进历史目录，超上限从最旧的删；返回新条目（失败为 null） */
    @Synchronized fun add(ctx: Context, src: File, e: Entry): Entry? {
        if (!src.isFile) return null
        val d = dir(ctx)
        val dst = File(d, e.id + ".wav")
        runCatching { src.copyTo(dst, overwrite = true) }.onFailure { L.w("TtsHistory 拷贝失败：${it.message}"); return null }
        val ne = e.copy(fileName = dst.name)
        val rows = (listOf(ne) + read(d).filter { it.id != ne.id && File(d, it.fileName).isFile }).toMutableList()
        trim(rows) { File(d, it.fileName).length() }.forEach { File(d, it.fileName).delete() }
        write(d, rows)
        // 索引外的 WAV（崩溃残留）顺手删掉
        val keep = rows.map { it.fileName }.toSet()
        d.listFiles()?.forEach { if (it.name.endsWith(".wav") && it.name !in keep) it.delete() }
        return ne
    }

    @Synchronized fun remove(ctx: Context, id: String) {
        val d = dir(ctx)
        val rows = read(d)
        rows.filter { it.id == id }.forEach { File(d, it.fileName).delete() }
        write(d, rows.filter { it.id != id })
    }

    @Synchronized fun clear(ctx: Context) { dir(ctx).listFiles()?.forEach { it.delete() } }

    /** 按条数和总字节从最旧的（列表末尾）删，至少留最新一条；返回删掉的 */
    fun trim(rows: MutableList<Entry>, max: Int = MAX, maxBytes: Long = MAX_BYTES, size: (Entry) -> Long): List<Entry> {
        val gone = ArrayList<Entry>()
        var bytes = rows.sumOf(size)
        while (rows.size > max || (rows.size > 1 && bytes > maxBytes)) {
            val v = rows.removeAt(rows.lastIndex)
            bytes -= size(v); gone.add(v)
        }
        return gone
    }

    private fun read(d: File): List<Entry> {
        val f = File(d, INDEX)
        if (!f.isFile) return emptyList()
        return runCatching {
            val a = JSONArray(f.readText())
            (0 until a.length()).mapNotNull { runCatching { Entry.fromJson(a.getJSONObject(it)) }.getOrNull() }
        }.onFailure { L.w("TtsHistory 索引读取失败：${it.message}") }.getOrDefault(emptyList())
    }

    private fun write(d: File, rows: List<Entry>) {
        runCatching {
            val a = JSONArray(); rows.forEach { a.put(it.toJson()) }
            val tmp = File(d, "$INDEX.tmp"); tmp.writeText(a.toString())
            if (!tmp.renameTo(File(d, INDEX))) { File(d, INDEX).writeText(a.toString()); tmp.delete() }
        }.onFailure { L.w("TtsHistory 索引写入失败：${it.message}") }
    }
}
