package com.taocrypt.micmask.kx

import android.content.Context
import java.io.File

/**
 * 「kX 机架」的多套保存与切换：每套一个 JSON（[KxRack.toJson]）放在 filesDir/kx/racks/，文件名是序号，显示名在 JSON 里。
 * 当前选中的那套与总开关记在 Prefs（kx_cur / kx_on）。只在非音频线程用。
 */
class KxStore(private val ctx: Context) {
    class Entry(val id: String, val name: String, val counts: IntArray)
    /** 一个插件在 kX 卡里的一行；[pgm] 插件 id，[hasDefaults] 有插件默认值来源，[imported] / [atDefault] 当前是否等于导入值 / 默认值 */
    class Item(val name: String, val status: Int, val note: String, val tail: Int = KxUi.TAIL_NONE,
               val pgm: Int = -1, val hasDefaults: Boolean = false, val imported: Boolean = true, val atDefault: Boolean = false, val hasParams: Boolean = false)

    private val dir = File(ctx.filesDir, "kx/racks")
    private val prefs = com.taocrypt.micmask.Prefs.main(ctx)

    val lib: Map<String, KxMicrocode> by lazy { KxMicrocodeLib.load { ctx.assets.open("kxfx/microcode.txt") } }

    var on: Boolean
        get() = prefs.getBoolean("kx_on", false)
        set(v) { prefs.edit().putBoolean("kx_on", v).apply() }
    var current: String
        get() = prefs.getString("kx_cur", "").orEmpty()
        set(v) { prefs.edit().putString("kx_cur", v).apply() }

    fun list(): List<Entry> = (dir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()).sortedBy { it.name }.mapNotNull { f ->
        val r = runCatching { KxRack.fromJson(f.readText(), lib) }.getOrNull() ?: return@mapNotNull null
        Entry(f.name.removeSuffix(".json"), r.name, r.counts())
    }

    fun load(id: String): KxRack? = if (id.isEmpty()) null else runCatching { KxRack.fromJson(File(dir, "$id.json").readText(), lib) }.getOrNull()

    /** 导入一份 .kx：解析、建机架、存为新的一套并设为当前。返回新 id；文件不是 kX 设置时抛异常 */
    fun import(bytes: ByteArray, displayName: String): String {
        val doc = KxFile.parse(bytes)
        require(doc.pgms.isNotEmpty()) { "no plugins" }
        val name = displayName.substringAfterLast('/').removeSuffix(".kx").removeSuffix(".KX").take(48).ifBlank { "kX" }
        val rack = KxRack.fromDoc(name, doc, lib)
        rack.compile()   // 编译不过的不保存
        dir.mkdirs()
        val next = ((dir.listFiles()?.mapNotNull { it.name.removeSuffix(".json").toIntOrNull() }?.maxOrNull() ?: 0) + 1).toString().padStart(4, '0')
        File(dir, "$next.json").writeText(rack.toJson())
        current = next
        return next
    }

    fun save(id: String, rack: KxRack) { dir.mkdirs(); File(dir, "$id.json").writeText(rack.toJson()) }

    fun delete(id: String) {
        File(dir, "$id.json").delete()
        if (current == id) current = list().firstOrNull()?.id.orEmpty()
    }

    fun items(rack: KxRack): List<Item> = rack.slots.map { Item(it.name, it.status, it.note, KxUi.tailKind(it), it.pgm, it.defaults != null, it.isImported(), it.isDefault(), it.params.isNotEmpty() && it.status != KxRack.SKIP) }

    companion object {
        /** 机架签名：内容变了才重新下发 Image */
        fun sig(img: IntArray): Int = img.contentHashCode().let { if (it == 0) 1 else it }
    }
}
