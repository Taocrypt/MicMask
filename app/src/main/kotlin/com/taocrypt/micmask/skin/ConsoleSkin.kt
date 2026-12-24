package com.taocrypt.micmask.skin

import java.io.File

/**
 * test17：调音台悬浮窗（人声 / 音效 / 伴奏那个，[com.taocrypt.micmask.ConsoleFloatService]）的皮肤。
 *
 * 复用 kX 悬浮面板的皮肤机制：皮肤就是一个普通 `.mkxs` 包（docs/skin-spec.md），由 [SkinDoc] 生成、[SkinPackage.read] 整包校验，
 * 导入 / 分享走同一套格式；调音台面板是固定布局的原生 View，只读包里 `styles.types` 的颜色类字段（不读布局控件、图片、字体）：
 *
 * | 字段 | 用途 |
 * |---|---|
 * | `background.color` / `background.radius` / `background.stroke.color` | 面板底色、圆角、描边 |
 * | `slider.fillColor` / `slider.trackColor` | 强调色（推子、选中、滑块）/ 轨道与未选中按钮底 |
 * | `label.textColor` / `meter.textColor` | 主文字 / 次要文字 |
 * | `button.textColor` | 强调色上的文字与图标 |
 * | `ball.color` / `ball.stroke.color` / `ball.iconColor` | 贴边方块底色、描边、三推子图标 |
 *
 * 内置 4 套（[BUILTIN]）：test18 起侧边方块随皮肤换色（底色 / 描边 / 图标与各自面板配色一致：青绿 = 原样、夜蓝 = 蓝、琥珀 = 橙、高对比 = 亮青底黑图标），
 * 各不相同且都不是 kX 那种深灰方块，便于区分。纯 Kotlin（不碰 Android），JVM 单测 ConsoleSkinTest。
 */
class ConsoleSkin(
    val id: String, val name: String, val builtin: Boolean,
    val panel: Int, val accent: Int, val track: Int, val text: Int, val sub: Int, val onAccent: Int,
    val ball: Int, val ballStroke: Int, val ballIcon: Int, val radius: Float, val stroke: Int,
) {
    /** 打成 .mkxs 文档（固定紧凑布局：一个名字标签，悬浮 kX 面板也能读；调音台只用 styles.types） */
    fun toDoc(newId: String = id, newName: String = name): SkinDoc {
        val d = SkinDoc.blank(newId, newName)
        fun c(v: Int) = hex(v)
        d.setBg(SkinDoc.COMPACT, "style.color", c(panel), snap = false)
        d.setType("background", "color", c(panel), snap = false)
        d.setType("background", "radius", radius.toDouble(), snap = false)
        d.setType("background", "stroke", linkedMapOf<String, Any?>("width" to 1.0, "color" to c(stroke)), snap = false)
        d.setType("slider", "fillColor", c(accent), snap = false)
        d.setType("slider", "trackColor", c(track), snap = false)
        d.setType("label", "textColor", c(text), snap = false)
        d.setType("meter", "textColor", c(sub), snap = false)
        d.setType("button", "textColor", c(onAccent), snap = false)
        d.setType("ball", "color", c(ball), snap = false)
        d.setType("ball", "stroke", linkedMapOf<String, Any?>("width" to 1.0, "color" to c(ballStroke)), snap = false)
        d.setType("ball", "iconColor", c(ballIcon), snap = false)
        return d
    }

    fun copy(id: String = this.id, name: String = this.name, panel: Int = this.panel, accent: Int = this.accent, track: Int = this.track, text: Int = this.text,
             sub: Int = this.sub, onAccent: Int = this.onAccent, ball: Int = this.ball, ballStroke: Int = this.ballStroke, ballIcon: Int = this.ballIcon,
             radius: Float = this.radius, stroke: Int = this.stroke) =
        ConsoleSkin(id, name, false, panel, accent, track, text, sub, onAccent, ball, ballStroke, ballIcon, radius, stroke)

    companion object {
        const val DEFAULT_ID = "micmask.console.teal"
        fun hex(v: Int): String = "#%08X".format(((v.toLong() and 0xFFFFFF) shl 8) or ((v.toLong() ushr 24) and 0xFF))

        private fun sk(id: String, name: String, panel: Long, accent: Long, track: Long, text: Long, sub: Long, onAccent: Long, ball: Long, ballStroke: Long, stroke: Long, ballIcon: Long = 0xFFFFFFFF) =
            ConsoleSkin(id, name, true, panel.toInt(), accent.toInt(), track.toInt(), text.toInt(), sub.toInt(), onAccent.toInt(), ball.toInt(), ballStroke.toInt(), ballIcon.toInt(), 14f, stroke.toInt())

        /** 内置皮肤：第一套 = test16 原配色（逐值相同）；test18：方块（底色 / 描边 / 图标）各套各自配色 */
        val BUILTIN = listOf(
            sk(DEFAULT_ID, "青绿", 0xF21B1F22, 0xFF2EC4B6, 0x33FFFFFF, 0xFFFFFFFF, 0xB3FFFFFF, 0xFF0B1A19, 0xE6127A70, 0x55FFFFFF, 0x662EC4B6),
            sk("micmask.console.night", "夜蓝", 0xF20E1626, 0xFF4DA3FF, 0x334DA3FF, 0xFFEAF2FF, 0xB3C9D8F0, 0xFF071223, 0xE61F5FBF, 0x88A8CFFF, 0x664DA3FF, 0xFFEAF2FF),
            sk("micmask.console.amber", "琥珀", 0xF2221A12, 0xFFFFB347, 0x33FFD9A8, 0xFFFFF4E6, 0xB3FFE2C2, 0xFF2A1A08, 0xE6C77A1A, 0x88FFD9A8, 0x66FFB347, 0xFFFFF4E6),
            sk("micmask.console.mono", "高对比", 0xFA000000, 0xFF5CF2E0, 0x4DFFFFFF, 0xFFFFFFFF, 0xCCFFFFFF, 0xFF000000, 0xF05CF2E0, 0xFFFFFFFF, 0xCCFFFFFF, 0xFF000000),
        )
        fun builtin(id: String): ConsoleSkin? = BUILTIN.firstOrNull { it.id == id }

        /** 从校验过的 .mkxs 读调音台配色；缺的字段回落内置默认 */
        fun fromResult(r: SkinPackage.Result): ConsoleSkin {
            val d = BUILTIN[0]
            val t = r.styles.types
            val bg = t["background"]
            return ConsoleSkin(r.manifest.id, r.manifest.name, false,
                bg?.color ?: r.layouts[SkinDoc.COMPACT]?.bg?.style?.color ?: d.panel,
                t["slider"]?.fillColor ?: d.accent, t["slider"]?.trackColor ?: d.track,
                t["label"]?.textColor ?: d.text, t["meter"]?.textColor ?: d.sub, t["button"]?.textColor ?: d.onAccent,
                t["ball"]?.color ?: d.ball, t["ball"]?.stroke?.color ?: d.ballStroke, t["ball"]?.iconColor ?: d.ballIcon,
                bg?.radius ?: d.radius, bg?.stroke?.color ?: d.stroke)
        }
        fun fromPackage(bytes: ByteArray): ConsoleSkin = fromResult(SkinPackage.read(bytes))
    }
}

/**
 * 调音台皮肤存储：filesDir/console_skins/<id>.mkxs（原包，导入 / 编辑器保存后整包校验通过才写入）；当前皮肤 id 记在 Prefs "cm_skin"（空 = 内置青绿）。
 * 与 kX 皮肤（filesDir/skins/）分开放，互不影响。
 */
class ConsoleSkinStore(private val dir: File) {
    private fun safe(id: String) = id.isNotEmpty() && !id.contains('/') && !id.startsWith(".") && id.length <= 64

    fun list(): List<ConsoleSkin> = ConsoleSkin.BUILTIN + (dir.listFiles { f -> f.isFile && f.name.endsWith(SkinPackage.EXT) }?.sortedBy { it.name }
        ?.mapNotNull { f -> runCatching { ConsoleSkin.fromPackage(f.readBytes()) }.getOrNull() }.orEmpty()
        .filter { s -> ConsoleSkin.builtin(s.id) == null })

    fun load(id: String): ConsoleSkin = ConsoleSkin.builtin(id) ?: (if (safe(id)) runCatching { ConsoleSkin.fromPackage(File(dir, id + SkinPackage.EXT).readBytes()) }.getOrNull() else null) ?: ConsoleSkin.BUILTIN[0]

    /** 导入 / 保存：整包校验（[SkinPackage.read]），不能占用内置 id；返回皮肤 */
    fun import(bytes: ByteArray): ConsoleSkin {
        val s = ConsoleSkin.fromPackage(bytes)
        if (ConsoleSkin.builtin(s.id) != null || s.id == SkinStore.DEFAULT_ID) throw SkinError("不能覆盖内置默认皮肤")
        if (!safe(s.id)) throw SkinError("保存皮肤失败")
        dir.mkdirs(); File(dir, s.id + SkinPackage.EXT).writeBytes(bytes)
        return s
    }
    fun save(s: ConsoleSkin): ConsoleSkin = import(s.toDoc().build().first)

    fun packageBytes(id: String): ByteArray = ConsoleSkin.builtin(id)?.toDoc()?.toZip() ?: File(dir, id + SkinPackage.EXT).takeIf { safe(id) && it.isFile }?.readBytes() ?: ConsoleSkin.BUILTIN[0].toDoc().toZip()

    fun delete(id: String) { if (ConsoleSkin.builtin(id) == null && safe(id)) File(dir, id + SkinPackage.EXT).delete() }

    /** 编辑器「复制再改」用：不和已有 id 重复的新 id */
    fun newId(): String { val ids = list().map { it.id }.toSet(); var k = 1; while ("user.console.$k" in ids) k++; return "user.console.$k" }
}
