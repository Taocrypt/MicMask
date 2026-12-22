package com.taocrypt.micmask.ui2

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.taocrypt.micmask.L
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.skin.SkinDoc
import com.taocrypt.micmask.skin.SkinError
import com.taocrypt.micmask.skin.SkinLayout
import com.taocrypt.micmask.skin.SkinParam
import com.taocrypt.micmask.skin.SkinRes
import com.taocrypt.micmask.skin.SkinStore
import com.taocrypt.micmask.skin.SkinView
import com.taocrypt.micmask.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * App 内调音台「样式编辑器」（全屏对话框，test10 起）：布局固定为默认调音台，不增删 / 拖动控件；按控件类别改样式
 * （styles.types.<类别>：颜色 / 渐变 / 圆角 / 描边 / 阴影 / 字体 / 换图多状态），以及控制台背景（颜色、渐变、图片 / GIF / 动态 WebP / APNG / MP4、
 * 透明度、圆角）。实时预览用固定布局，直接用 [SkinView] 渲染打好的包（与悬浮调音台同一套渲染与校验），保存为 .mkxs 并启用。
 * [copyFrom]：null = 新建（复制内置默认皮肤）；否则复制该皮肤再改；[editInPlace] = 覆盖原皮肤（仅用户导入 / 制作的）。
 * 旧的自由布局皮肤照常导入显示；在这里编辑它只改样式类与背景，原布局原样保留。
 */
@Composable
fun SkinEditorDialog(vm: MainViewModel, copyFrom: String?, editInPlace: Boolean, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var doc by remember { mutableStateOf<SkinDoc?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var rev by remember { mutableIntStateOf(0) }
    var lay by remember { mutableStateOf(SkinDoc.COMPACT) }
    var sel by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<Pair<SkinRes, SkinLayout>?>(null) }
    var busy by remember { mutableStateOf(false) }
    /** 属性面板重建计数：只在撤销 / 重做 / 拖动结束 / 增删控件时 +1（输入框里打字只刷新预览，不重建面板，免得丢焦点） */
    var panelGen by remember { mutableIntStateOf(0) }
    val bump: () -> Unit = { rev++ }

    LaunchedEffect(Unit) {
        doc = withContext(Dispatchers.IO) {
            runCatching {
                val ids = vm.skinIds()
                if (copyFrom == null) {
                    // 新建 = 复制内置默认皮肤（固定布局），只改样式与背景
                    var n = 1; while ("my.skin$n" in ids) n++
                    SkinDoc.fromPackage(vm.skinBytes(SkinStore.DEFAULT_ID) ?: throw SkinError("找不到文件：{0}", SkinStore.DEFAULT_ID)).also { it.id = "my.skin$n"; it.name = tr("我的皮肤 {0}", n) }
                } else {
                    val d = SkinDoc.fromPackage(vm.skinBytes(copyFrom) ?: throw SkinError("找不到文件：{0}", copyFrom))
                    if (!editInPlace) {
                        val base = (if (copyFrom == SkinStore.DEFAULT_ID) "micmask" else d.id).take(50)
                        var n = 1; while ("$base.copy$n" in ids || "$base.copy$n" == SkinStore.DEFAULT_ID) n++
                        d.id = "$base.copy$n"; d.name = tr("{0}（副本）", d.name).take(64)
                    }
                    d
                }
            }.onFailure { L.e("皮肤编辑器：打开失败", it); err = (it as? SkinError)?.let { e -> tr(e.key, *e.args) } ?: it.message }.getOrNull()
        }
        rev++
    }
    // 实时预览：改动 150 ms 后打包 + 校验 + 解码，成功就换上；校验不过显示原因，保留上一张预览
    LaunchedEffect(rev, lay) {
        val d = doc ?: return@LaunchedEffect
        delay(150)
        val r = withContext(Dispatchers.Default) {
            runCatching {
                val mem = HashMap<String, ByteArray>()
                val res = com.taocrypt.micmask.skin.SkinPackage.read(d.toZip()) { n, b -> mem[n] = b }
                val l = res.layouts[lay] ?: res.layouts.getValue(SkinDoc.COMPACT)
                SkinRes(SkinStore.Loaded(res, null, mem), SkinStore.builtin(ctx).r.styles.types, false) to l
            }
        }
        r.onSuccess { val old = preview; preview = it; err = null; old?.first?.release() }
            .onFailure { e -> err = (e as? SkinError)?.let { tr(it.key, *it.args) } ?: e.message }
    }

    // 选图 / 选视频：把结果交给 pendingPick（属性面板里哪个字段要图）
    var pendingPick by remember { mutableStateOf<((String) -> Unit)?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { u ->
        val cb = pendingPick; pendingPick = null
        val d = doc
        if (u != null && cb != null && d != null) scope.launch {
            val path = withContext(Dispatchers.IO) {
                runCatching {
                    val name = runCatching { ctx.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } }.getOrNull() ?: "media"
                    val bytes = ctx.contentResolver.openInputStream(u)!!.use { s -> s.readBytes().also { require(it.size <= com.taocrypt.micmask.skin.SkinPackage.MAX_FILE) { tr("文件过大") } } }
                    val mime = ctx.contentResolver.getType(u).orEmpty()
                    val ext = name.substringAfterLast('.', "").lowercase().ifEmpty { mime.substringAfter('/').replace("jpeg", "jpg") }
                    val nm = name.substringBeforeLast('.') + "." + ext
                    runCatching { d.addMedia(nm, bytes) }.getOrElse { e -> shrinkImage(bytes, ext)?.let { d.addMedia(name.substringBeforeLast('.') + ".png", it) } ?: throw e }
                }.onFailure { e -> err = (e as? SkinError)?.let { tr(it.key, *it.args) } ?: e.message }.getOrNull()
            }
            if (path != null) { cb(path); bump() }
        }
    }
    fun pickMedia(mime: String, cb: (String) -> Unit) { pendingPick = cb; pick.launch(mime) }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Column(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background).statusBarsPadding().navigationBarsPadding()) {
            val d = doc
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(tr("关闭"), onClick = onClose)
                Text(if (copyFrom == null) tr("新建皮肤") else tr("编辑皮肤"), Modifier.weight(1f).padding(start = 8.dp), fontSize = 16.sp)
                TextButton(tr("撤销"), onClick = { if (d?.undo() == true) { if (sel != null && d.control(lay, sel!!) == null) sel = null; panelGen++; bump() } }, enabled = d?.canUndo == true && rev >= 0)
                TextButton(tr("重做"), onClick = { if (d?.redo() == true) { panelGen++; bump() } }, enabled = d?.canRedo == true && rev >= 0)
                TextButton(tr("保存"), enabled = d != null && !busy, onClick = {
                    val dd = d ?: return@TextButton
                    busy = true
                    scope.launch {
                        val e = withContext(Dispatchers.IO) { runCatching { vm.saveEditedSkin(dd.build().first) }.getOrElse { x -> (x as? SkinError)?.let { tr(it.key, *it.args) } ?: x.message } }
                        busy = false
                        if (e == null) { android.widget.Toast.makeText(ctx, tr("皮肤已保存并启用"), android.widget.Toast.LENGTH_SHORT).show() } else err = e
                    }
                }, colors = ButtonDefaults.textButtonColorsPrimary())
                TextButton(tr("分享"), enabled = d != null && !busy, onClick = {
                    val dd = d ?: return@TextButton
                    scope.launch {
                        val e = withContext(Dispatchers.IO) { runCatching { vm.saveEditedSkin(dd.build().first) }.getOrElse { x -> (x as? SkinError)?.let { tr(it.key, *it.args) } ?: x.message } }
                        if (e == null) vm.shareSkin(dd.id) else err = e
                    }
                })
            }
            if (d == null) { Text(err ?: tr("正在打开…"), Modifier.padding(16.dp)); return@Column }
            Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((k, t) in listOf(SkinDoc.COMPACT to tr("紧凑态"), SkinDoc.RACK to tr("展开机架页"))) {
                    TextButton(t, onClick = { d.ensureLayout(k); lay = k; sel = null; bump() }, colors = if (lay == k) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors())
                }
            }
            err?.let { Text("⚠ $it", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), fontSize = 12.sp, color = MiuixTheme.colorScheme.error) }
            // —— 实时预览（固定布局，不可点选拖动）——
            val (lw, lh) = d.size(lay)
            BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), contentAlignment = Alignment.TopCenter) {
                val maxW = minOf(maxWidth.value, 380f); val maxH = 300f
                val sc = minOf(maxW / lw.toFloat(), maxH / lh.toFloat())
                val boxW = (lw * sc).toFloat().dp; val boxH = (lh * sc).toFloat().dp
                Box(Modifier.size(boxW, boxH).background(Color(0xFF3A3A3C))) {
                    preview?.let { (res, l) ->
                        AndroidView(factory = { c -> android.widget.FrameLayout(c) }, modifier = Modifier.size(boxW, boxH), update = { fl ->
                            if (fl.tag !== l) {
                                fl.removeAllViews()
                                fl.addView(SkinView(fl.context, res, l, PreviewHost, sc), android.widget.FrameLayout.LayoutParams(-2, -2))
                                fl.tag = l
                            }
                        })
                    }
                }
            }
            // —— 控件类别 ——
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((k, t) in STYLE_CATS) TextButton(t(), onClick = { sel = k; panelGen++ },
                    colors = if ((sel ?: "background") == k) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors())
            }
            // —— 属性面板 ——
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.runtime.key(panelGen, sel, lay) {
                    val cat = sel ?: "background"
                    if (cat == "background") BgPanel(d, lay, bump, ::pickMedia, rev)
                    else {
                        Text(catHint(cat), fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                        StylePanel({ k -> d.getType(cat, k) }, { k, v -> d.setType(cat, k, v); bump() }, cat, ::pickMedia)
                    }
                }
            }
        }
    }
}

/** 可改样式的控件类别（styles.types 的键）与显示名；background = 控制台背景（按布局） */
private val STYLE_CATS: List<Pair<String, () -> String>> = listOf(
    "background" to { tr("背景") }, "knob" to { tr("旋钮") }, "slider" to { tr("滑块") }, "button" to { tr("按钮") }, "toggle" to { tr("开关") },
    "meter" to { tr("电平表") }, "label" to { tr("文字") }, "ball" to { tr("侧边收起方块") }, "list" to { tr("插件行") }, "search" to { tr("搜索框") })
private fun catHint(c: String) = when (c) {
    "button" -> tr("锁头、菜单、最小化、上一套 / 下一套等图标按钮")
    "toggle" -> tr("电源（总开关）等开关")
    "label" -> tr("机架名、状态行、参数名等文字")
    "ball" -> tr("收起后贴屏幕边的小方块（预览里不显示，保存后在悬浮窗里生效）；尺寸 size = [宽, 高] dp")
    "list" -> tr("展开页的插件标题行、参数行与其中的滑块 / 开关")
    "search" -> tr("展开页面板内的搜索框（预览里不显示，保存后在悬浮窗里生效）")
    else -> tr("应用到默认调音台里所有这一类控件；控件自己写了的样式优先")
}



/** 图片超出 2048 边长 / 不是静态图时：静态图缩到 2048 以内转 PNG，动图不能缩（返回 null，交给原错误提示） */
private fun shrinkImage(b: ByteArray, ext: String): ByteArray? {
    if (ext == "gif" || ext == "apng") return null
    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size, o)
    if (o.outWidth <= 0) return null
    var ss = 1; while (o.outWidth / ss > 2048 || o.outHeight / ss > 2048) ss *= 2
    val bmp = android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = ss }) ?: return null
    return java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it); bmp.recycle() }.toByteArray()
}

/** 预览用的假数据源：参数在中间、电平 60%，文字显示示例 */
private object PreviewHost : SkinView.Host {
    override fun param(p: SkinParam) = SkinView.PV(tr("参数"), 0.5f, "0.0 dB", false, true) { }
    override fun actionOn(a: String): Boolean? = when (a) { "kx.on" -> true; "mixer.lock" -> false; else -> null }
    override fun act(a: String) {}
    override fun meter(m: String) = 0.6f
    override fun text(v: String, p: SkinParam?) = when (v) {
        "rack.name" -> tr("示例机架（名字很长时会滚动显示）"); "param.name" -> tr("参数"); "param.value" -> "0.0 dB"; "kx.gain" -> tr("估计增益 {0} dB", "+0.0")
        "kx.latency" -> tr("延迟 {0}{1} ms", tr("约 "), 42); "kx.load" -> tr("负载 {0}%（峰 {1}%）", 18, 31)
        else -> tr("运行中") + " · " + tr("负载 {0}%（峰 {1}%）", 18, 31)
    }
    override fun builtinText(t: String) = when (t) { "@app" -> tr("打开 App"); else -> t }
    override fun rows(): List<SkinView.Row> = listOf(
        SkinView.Row.Actions(listOf(SkinView.Act(tr("全部折叠"), true) {}, SkinView.Act(tr("全部展开"), false) {}, SkinView.Act(tr("整套恢复导入值"), true) {})),
        SkinView.Row.Title("Reverb R", tr("混响"), true, {}, folded = false, fold = {}, restore = {}, key = "1"),
        SkinView.Row.Param(SkinView.PV(tr("湿声"), 0.4f, "-6.0 dB", false, true) {}),
        SkinView.Row.Param(SkinView.PV(tr("干声"), 0.8f, "0.0 dB", false, true) {}),
        SkinView.Row.Title("Delay B · 一个名字非常长的回声插件实例", tr("回声"), false, {}, folded = true, fold = {}, restore = {}, key = "2"),
    )
    override fun drag(phase: Int, rawX: Float, rawY: Float) {}
}

// ———— 属性面板 ————
private val COLOR = Regex("#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})")

@Composable
private fun Field(label: String, value: String, onSet: (String?) -> Unit, valid: (String) -> Boolean = { true }) {
    var t by remember(value) { mutableStateOf(value) }
    val ok = t.isEmpty() || valid(t)
    Column {
        TextField(value = t, onValueChange = { v -> t = v; if (v.isEmpty()) onSet(null) else if (valid(v)) onSet(v) }, label = label, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (!ok) Text(tr("格式不对"), fontSize = 11.sp, color = MiuixTheme.colorScheme.error)
    }
}
@Composable
private fun ColorField(label: String, v: Any?, onSet: (String?) -> Unit) = Field("$label (#RRGGBB / #RRGGBBAA)", v as? String ?: "", onSet) { COLOR.matches(it) }
@Composable
private fun NumField(label: String, v: Any?, lo: Double, hi: Double, onSet: (Double?) -> Unit) =
    Field("$label（$lo–$hi）", (v as? Number)?.let { n -> if (n.toDouble() == Math.rint(n.toDouble())) n.toLong().toString() else n.toString() } ?: "", { s -> onSet(s?.toDoubleOrNull()) }) { it.toDoubleOrNull()?.let { d -> d in lo..hi } == true }

@Composable
private fun Chips(label: String, options: List<Pair<String, String>>, cur: String?, onPick: (String?) -> Unit, allowNone: Boolean = false) {
    Text(label, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (allowNone) TextButton(tr("无"), onClick = { onPick(null) }, colors = if (cur == null) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors())
        for ((v, t) in options) TextButton(t, onClick = { onPick(v) }, colors = if (cur == v) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors())
    }
}

@Composable
private fun ImgField(label: String, v: Any?, pick: (String, (String) -> Unit) -> Unit, onSet: (String?) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("$label：" + ((v as? String) ?: tr("无")), Modifier.weight(1f), fontSize = 13.sp)
        TextButton(tr("选图"), onClick = { pick("image/*") { onSet(it) } })
        if (v != null) TextButton(tr("清除"), onClick = { onSet(null) })
    }
}

@Composable
private fun StylePanel(get: (String) -> Any?, set: (String, Any?) -> Unit, type: String, pick: (String, (String) -> Unit) -> Unit) {
    Text(tr("样式"), fontSize = 15.sp)
    ColorField(tr("底色"), get("color")) { set("color", it) }
    if (type in setOf("knob", "slider", "meter", "toggle", "xy", "list")) {
        ColorField(tr("轨道色"), get("trackColor")) { set("trackColor", it) }
        ColorField(tr("填充色"), get("fillColor")) { set("fillColor", it) }
        ColorField(tr("滑块 / 帽颜色"), get("thumbColor")) { set("thumbColor", it) }
        NumField(tr("轨道粗细 dp"), get("trackWidth"), 0.0, 256.0) { set("trackWidth", it) }
        NumField(tr("滑块帽直径 dp"), get("thumbSize"), 0.0, 512.0) { set("thumbSize", it) }
        NumField(tr("刻度数"), get("tickCount"), 0.0, 64.0) { set("tickCount", it) }
    }
    if (type in setOf("button", "toggle", "ball", "search")) ColorField(tr("图标颜色"), get("iconColor")) { set("iconColor", it) }
    if (type == "ball") {
        @Suppress("UNCHECKED_CAST") val sz = (get("size") as? List<*>)?.map { (it as? Number)?.toDouble() }
        NumField(tr("宽 dp"), sz?.getOrNull(0), 16.0, 64.0) { v -> set("size", if (v == null) null else listOf(v, sz?.getOrNull(1) ?: 56.0)) }
        NumField(tr("高 dp"), sz?.getOrNull(1), 24.0, 120.0) { v -> set("size", if (v == null) null else listOf(sz?.getOrNull(0) ?: 26.0, v)) }
    }
    ColorField(tr("文字颜色"), get("textColor")) { set("textColor", it) }
    NumField(tr("字体大小"), get("fontSize"), 4.0, 96.0) { set("fontSize", it) }
    Chips(tr("对齐"), listOf("left" to tr("左"), "center" to tr("居中"), "right" to tr("右")), get("align") as? String, { set("align", it) }, allowNone = true)
    NumField(tr("圆角 dp"), get("radius"), 0.0, 1024.0) { set("radius", it) }
    NumField(tr("描边宽 dp"), get("stroke.width"), 0.0, 32.0) { set("stroke.width", it) }
    ColorField(tr("描边色"), get("stroke.color")) { set("stroke.color", it) }
    NumField(tr("阴影 Y 偏移"), get("shadow.dy"), -64.0, 64.0) { set("shadow.dy", it) }
    NumField(tr("阴影模糊"), get("shadow.blur"), 0.0, 64.0) { set("shadow.blur", it) }
    ColorField(tr("阴影色"), get("shadow.color")) { set("shadow.color", it) }
    // 渐变：两种颜色 + 角度 + 类型
    @Suppress("UNCHECKED_CAST") val g = get("gradient") as? Map<String, Any?>
    val gc = (g?.get("colors") as? List<*>)?.map { it as? String }
    Chips(tr("渐变"), listOf("linear" to tr("线性"), "radial" to tr("径向"), "sweep" to tr("扫描")), g?.get("type") as? String, { t ->
        set("gradient", t?.let { mapOf("type" to it, "colors" to listOf(gc?.getOrNull(0) ?: "#3482FF", gc?.getOrNull(1) ?: "#AF52DE"), "angle" to ((g?.get("angle") as? Number)?.toDouble() ?: 90.0)) })
    }, allowNone = true)
    if (g != null) {
        ColorField(tr("渐变起色"), gc?.getOrNull(0)) { c -> if (c != null) set("gradient.colors", listOf(c, gc?.getOrNull(1) ?: c)) }
        ColorField(tr("渐变止色"), gc?.getOrNull(1)) { c -> if (c != null) set("gradient.colors", listOf(gc?.getOrNull(0) ?: c, c)) }
        NumField(tr("渐变角度"), g["angle"], -360.0, 360.0) { set("gradient.angle", it) }
    }
    NumField(tr("不透明度"), get("opacity"), 0.0, 1.0) { set("opacity", it) }
    if (type == "label") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("跑马灯（放不下时滚动）"), Modifier.weight(1f), fontSize = 14.sp)
            Switch(checked = get("marquee") == true, onCheckedChange = { set("marquee", if (it) true else null) })
        }
        NumField(tr("滚动速度 dp/s"), get("marqueeSpeed"), 5.0, 200.0) { set("marqueeSpeed", it) }
    }
    Text(tr("换图"), fontSize = 15.sp)
    when (type) {
        "knob", "slider", "meter" -> {
            ImgField(tr("轨道"), get("track"), pick) { set("track", it) }
            ImgField(if (type == "knob") tr("旋钮帽（随值旋转）") else tr("滑块帽"), get("thumb"), pick) { set("thumb", it) }
            ImgField(tr("填充"), get("fill"), pick) { set("fill", it) }
            ImgField(tr("刻度"), get("ticks"), pick) { set("ticks", it) }
        }
        "xy" -> ImgField(tr("滑块帽"), get("thumb"), pick) { set("thumb", it) }
        "button", "ball" -> { ImgField(tr("常态图"), get("states.normal"), pick) { set("states.normal", it) }; ImgField(tr("按下图"), get("states.pressed"), pick) { set("states.pressed", it) } }
        "search", "list" -> Text(tr("此类不支持换图"), fontSize = 12.sp)
        "toggle" -> { ImgField(tr("开状态图"), get("states.on"), pick) { set("states.on", it) }; ImgField(tr("关状态图"), get("states.off"), pick) { set("states.off", it) } }
        else -> ImgField(tr("图片"), get("image"), pick) { set("image", it) }
    }
}

@Composable
private fun BgPanel(d: SkinDoc, lay: String, bump: () -> Unit, pick: (String, (String) -> Unit) -> Unit, rev: Int) {
    if (rev < 0) return
    Field(tr("皮肤名称"), d.name, { v -> if (v != null && v.isNotBlank()) { d.snapshot(); d.name = v.take(64); bump() } })
    Field(tr("作者"), d.manifest["author"] as? String ?: "", { v -> d.snapshot(); d.manifest["author"] = v.orEmpty().take(64); bump() })
    Text(tr("背景"), fontSize = 15.sp)
    val bg = d.bg(lay)
    ImgField(tr("背景图（可 GIF / 动态 WebP / APNG）"), bg["image"], pick) { d.setBg(lay, "image", it); bump() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(tr("背景视频（MP4，无声循环）") + "：" + ((bg["video"] as? String) ?: tr("无")), Modifier.weight(1f), fontSize = 13.sp)
        TextButton(tr("选视频"), onClick = { pick("video/mp4") { d.setBg(lay, "video", it); bump() } })
        if (bg["video"] != null) TextButton(tr("清除"), onClick = { d.setBg(lay, "video", null); bump() })
    }
    Chips(tr("铺放"), listOf("cover" to tr("铺满裁切"), "contain" to tr("完整显示"), "stretch" to tr("拉伸")), bg["fit"] as? String, { d.setBg(lay, "fit", it); bump() }, allowNone = true)
    @Suppress("UNCHECKED_CAST") val st = bg["style"] as? Map<String, Any?>
    StylePanel({ k -> k.split('.').fold(st as Any?) { o, kk -> (o as? Map<*, *>)?.get(kk) } }, { k, v -> d.setBg(lay, "style.$k", v); bump() }, "background", pick)
}

private fun valueName(v: String) = when (v) {
    "rack.name" -> tr("机架名"); "param.name" -> tr("参数名"); "param.value" -> tr("参数值"); "kx.gain" -> tr("增益估计"); "kx.state" -> tr("运行状态")
    "kx.latency" -> tr("实时延迟"); else -> tr("负载")
}
