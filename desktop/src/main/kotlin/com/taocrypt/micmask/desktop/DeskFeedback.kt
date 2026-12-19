package com.taocrypt.micmask.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 12-17 软件内反馈（**未真机**）：界面照手机 ui2/BeaconUi.kt 的反馈页（只读手机代码，未改手机），提交走 [DeskBeacon.sendFeedback]。
 *  - 入口：关于页 / 日志页「导出日志」旁的「反馈问题」，托盘菜单「反馈问题…」；后台没启用（构建没注入 secrets）时灰掉并说明。
 *  - 问题描述必填 2–2000 字；联系方式选填；「附带日志」默认勾：用导出日志同一套打包（同样脱敏），超过附件额度时只保留最新日志的末尾部分；
 *    可选加截图（文件选择器，png / jpg / webp / gif，最多 4 个）。附件合计不超过 12 MB、单个不超过 8 MB（同后台）。
 *  - 提交中显示进度（打包日志 / 上传中）；成功提示「已提交，感谢反馈」；失败写明原因（网络 / 413 太大 / 429 太频繁 / 未启用后台）并保留「导出日志手动发送」。
 *  - 日志 tag「反馈」只记结果、字数、附件数和大小，不记内容。
 *  - 12-17 fb405（照手机 BeaconUi 716–725 / 824–825）：失败串匹配 405 时弹「反馈提交失败」，按钮「去腾讯频道」（系统浏览器开 [QqChannel.WEB]，
 *    打不开复制频道号）/「导出日志」（直接导出到桌面并选中）/「知道了」；已填内容不清空。
 */
/**
 * 12-17 fb405：官方腾讯频道（与手机 QqLinks.CHANNEL_WEB / AboutLinks.QQ_CHANNEL_NO 同一地址，只读手机代码核对过字符串一致）。
 * 旧短链 pd.qq.com/s/0u1o5c1sow 统一换成这条与 QQ 网页「加入频道」一致的 qunpro/share 长链接。
 */
object QqChannel {
    const val NO = "MicMask001"
    /** 关于页：打不开浏览器时的提示 */
    var note by mutableStateOf("")
    const val WEB = "https://pd.qq.com/qqweb/qunpro/share?_wv=3&_wwv=128&appChannel=share" +
        "&attaContentID=52e2f61d5f1b4354a3fc33b79c39a447&biz=ka&businessType=9&from=246610" +
        "&inviteCode=2ShAXwM1bvp&mainSourceId=share&subSourceId=others"

    /** 用系统浏览器打开频道网页；打不开（没有默认浏览器 / Desktop 不支持）就复制频道号，返回 false，调用方提示「已复制频道号」 */
    fun open(): Boolean {
        val ok = openUrlOk(WEB)
        if (!ok) { copyText(NO); DeskLog.w("系统", "打开腾讯频道网页失败，已复制频道号 $NO") }
        return ok
    }
}

object FeedbackUi {
    var open by mutableStateOf(false)
    fun show() { Ui.show(); open = true }
    const val MAX_SHOTS = 4
    val SHOT_EXT = setOf("png", "jpg", "jpeg", "webp", "gif")

    /** 失败原因（纯函数，界面文字；自测覆盖代码分类） */
    fun errorCode(err: String?): String = when {
        err == null -> "unknown"
        err == "network" -> "network"
        err == "disabled" -> "disabled"
        err == "content_length" -> "content_length"
        err == "too_many_files" -> "too_many_files"
        err == "file_missing" -> "file_missing"
        err.contains("file_too_large") || Regex("""(^|\D)413(\D|$)""").containsMatchIn(err) -> "too_large"
        Regex("""(^|\D)429(\D|$)""").containsMatchIn(err) -> "too_frequent"
        is405(err) -> "svc405"
        else -> "other"
    }

    /** 12-17 fb405：反馈后台返回 405（照手机 BeaconUi：错误串匹配 (^|\D)405(\D|$)）→ 弹窗引导去腾讯频道「bug反馈」板块 */
    fun is405(err: String?): Boolean = err != null && Regex("""(^|\D)405(\D|$)""").containsMatchIn(err)

    fun errorText(err: String?): String = when (errorCode(err)) {
        "network" -> tr("网络错误：连不上反馈后台，请检查网络后重试")
        "disabled" -> tr("这个版本没有启用反馈后台")
        "content_length" -> tr("问题描述需要 {0}–{1} 字", DeskBeacon.FB_MIN, DeskBeacon.FB_MAX)
        "too_many_files" -> tr("附件太多（最多 {0} 个）", DeskBeacon.FB_MAX_FILES)
        "file_missing" -> tr("附件文件不存在了，请重新添加")
        "too_large" -> tr("附件太大（单个不超过 8 MB、合计不超过 12 MB）：去掉一些截图或不附带日志再试")
        "too_frequent" -> tr("提交太频繁（429），请过几分钟再试")
        "svc405" -> tr("反馈服务暂时无法接收（405）。请到腾讯频道的「bug反馈」板块反馈，附上日志（日志页可导出）更好定位问题。")
        else -> tr("提交失败：{0}", err ?: "?")
    }

    /**
     * 反馈用的日志 zip（临时文件）：先按导出日志打包（同样脱敏）；超过 [limit] 就只放系统信息、检查连接结果和最新一个日志文件的末尾，
     * 末尾长度逐次减半直到放得下。[limit] 太小（< 64 KB）抛异常。
     */
    fun zipForFeedback(limit: Long): File {
        require(limit >= 64L shl 10) { "附件额度不足" }
        val f = File.createTempFile("micmask-feedback-", ".zip").apply { deleteOnExit() }
        DeskLog.exportZip(f)
        if (f.length() <= limit) return f
        val newest = DeskLog.logFiles().firstOrNull()
        var tail = limit * 4   // 文本日志压缩比一般 5–10 倍
        repeat(8) {
            ZipOutputStream(f.outputStream().buffered()).use { z ->
                z.putNextEntry(ZipEntry("system-info.txt")); z.write(DeskLog.systemInfo().toByteArray(Charsets.UTF_8)); z.closeEntry()
                ConnCheck.lastText.takeIf { it.isNotEmpty() }?.let { z.putNextEntry(ZipEntry("check.txt")); z.write(DeskLog.redact(it).toByteArray(Charsets.UTF_8)); z.closeEntry() }
                z.putNextEntry(ZipEntry("trimmed.txt")); z.write("日志太大（超过附件额度），只附带最新日志文件的最后约 ${tail / 1024} KB；完整日志请用「导出日志」\n".toByteArray(Charsets.UTF_8)); z.closeEntry()
                if (newest != null) {
                    z.putNextEntry(ZipEntry("logs/" + newest.name))
                    java.io.RandomAccessFile(newest, "r").use { raf ->
                        val start = (raf.length() - tail).coerceAtLeast(0)
                        raf.seek(start)
                        val b = ByteArray((raf.length() - start).toInt()); raf.readFully(b)
                        val text = String(b, Charsets.UTF_8).let { if (start > 0) it.substringAfter('\n') else it }
                        text.lineSequence().forEach { z.write((DeskLog.redact(it) + "\n").toByteArray(Charsets.UTF_8)) }
                    }
                    z.closeEntry()
                }
            }
            if (f.length() <= limit) { DeskLog.i("反馈", "日志打包超过附件额度，已截短为最新日志末尾约 ${tail / 1024} KB（${f.length() / 1024} KB）"); return f }
            tail /= 2
        }
        throw IllegalStateException(tr("日志太大，截短后仍超过附件额度"))
    }
}

@Composable
internal fun FeedbackDialog() {
    var content by remember { mutableStateOf("") }
    var contact by remember { mutableStateOf("") }
    var withLog by remember { mutableStateOf(true) }
    var shots by remember { mutableStateOf(listOf<File>()) }
    /** 上传用的文件（压缩后的临时文件或原图）→ 用户选的原图路径（判重用） */
    val srcOf = remember { HashMap<File, String>() }
    var busy by remember { mutableStateOf(false) }
    var stage by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }
    var done by remember { mutableStateOf(false) }
    // 12-17 fb405：405 弹窗（照手机）；表单状态都在上面 remember 里，弹窗关掉后已填内容原样保留
    var fb405 by remember { mutableStateOf(false) }
    var fbNote by remember { mutableStateOf("") }
    var exporting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val enabled = DeskBeacon.feedbackEnabled()
    val n = content.trim().length
    // 12-19（用户定）：问题描述规则同手机导出日志（DeskTextCheck = 手机 LogExportCheck）：至少 20 个有效字，不能用重复的字或句子凑字数
    val chk = remember(content) { DeskTextCheck.check(tr("反馈"), content) }
    var tried by remember { mutableStateOf(false) }
    fun close() { if (!busy) FeedbackUi.open = false }
    if (fb405) {
        Overlay({ if (!exporting) fb405 = false }) {
            Text(tr("反馈提交失败"), fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text(tr("反馈服务暂时无法接收（405）。请到腾讯频道的「bug反馈」板块反馈，附上日志（日志页可导出）更好定位问题。"), fontSize = S14)
            Hint(tr("你填写的内容已保留，关掉这个提示后还在。"))
            if (fbNote.isNotEmpty()) Hint(fbNote)
            TextButton(tr("去腾讯频道"), modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = {
                fbNote = if (QqChannel.open()) tr("已在浏览器打开腾讯频道 {0}，进入「bug反馈」板块发帖", QqChannel.NO)
                else tr("没能打开浏览器，已复制频道号 {0}，请在 QQ 里搜索加入", QqChannel.NO)
            })
            TextButton(if (exporting) tr("正在导出…") else tr("导出日志"), enabled = !exporting, modifier = Modifier.fillMaxWidth(), onClick = {
                exporting = true
                scope.launch {
                    // 直接导出到「导出日志」的保存位置（默认桌面）并在资源管理器里选中；问题描述用已填的反馈内容，表单不动
                    val r = withContext(Dispatchers.IO) { runCatching { DeskLog.exportWithReport(tr("反馈"), content + (if (contact.isNotBlank()) "\n\n联系方式：" + contact else ""), "") } }
                    exporting = false
                    r.onSuccess { fbNote = tr("已导出：{0}", it.absolutePath); DeskLog.i("反馈", "405 弹窗里导出日志：${it.name}") }
                        .onFailure { fbNote = tr("导出失败：{0}", it.message ?: it.javaClass.simpleName); DeskLog.e("反馈", "405 弹窗里导出日志失败：${it.message}") }
                }
            })
            TextButton(tr("知道了"), enabled = !exporting, modifier = Modifier.fillMaxWidth(), onClick = { fb405 = false })
        }
        return
    }
    // 写了描述时点遮罩 / Esc 不关（避免整段描述丢掉），用「取消」关
    Overlay({ if (content.isBlank() || done) close() }) {
        Text(tr("反馈问题"), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        if (!enabled) Hint(tr("这个版本没有启用反馈后台，暂时不能在软件里提交；请用「导出日志」把 zip 发给作者"), errC())
        if (done) {
            Text(tr("已提交，感谢反馈"), fontSize = S14, color = androidx.compose.ui.graphics.Color(0xFF2EB84F))
            TextButton(tr("关闭"), onClick = { FeedbackUi.open = false }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
            return@Overlay
        }
        TextField(value = content, onValueChange = { content = it.take(DeskBeacon.FB_MAX) }, label = tr("遇到的具体问题（必填，至少 20 字）"),
            singleLine = false, minLines = 4, maxLines = 10, modifier = Modifier.fillMaxWidth())
        Hint(tr("{0} / {1} 字", n, DeskBeacon.FB_MAX))
        reasonHint(chk)?.let { if (tried || content.isNotBlank()) Hint(it, errC()) }
        TextField(value = contact, onValueChange = { contact = it.replace("\n", " ").take(100) }, label = tr("联系方式（选填：QQ / 邮箱，方便回复你）"), singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            top.yukonga.miuix.kmp.basic.Checkbox(state = androidx.compose.ui.state.ToggleableState(withLog), onClick = { if (!busy) withLog = !withLog })
            Text(tr("附带日志（与「导出日志」相同，已脱敏，不含声音和配对码）"), Modifier.padding(start = 8.dp), fontSize = S13)
        }
        shots.forEach { f ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("· ${f.name}（${f.length() / 1024} KB）", Modifier.weight(1f), fontSize = S12, color = sub())
                Link(tr("移除"), enabled = !busy) { shots = shots - f; srcOf.remove(f) }
            }
        }
        if (shots.size < FeedbackUi.MAX_SHOTS) Link(tr("添加截图（{0}/{1}）", shots.size, FeedbackUi.MAX_SHOTS), enabled = !busy) {
            val f0 = chooseFile(false, "")
            // 12-19（用户定）：上传前在本地压缩（ShotCompress：长边不超过 2560、JPEG 质量 92，文字保持清晰；压不小就用原图）
            val f = if (f0 != null && f0.extension.lowercase() in FeedbackUi.SHOT_EXT && srcOf.values.none { it == f0.absolutePath }) ShotCompress.compress(f0) else f0
            when {
                f == null || f0 == null -> Unit
                f0.extension.lowercase() !in FeedbackUi.SHOT_EXT -> err = tr("只支持 png / jpg / webp / gif 图片")
                srcOf.values.any { it == f0.absolutePath } -> Unit
                f.length() > DeskBeacon.FB_MAX_FILE -> err = tr("这张图超过 8 MB")
                else -> { shots = shots + f; srcOf[f] = f0.absolutePath; err = "" }
            }
        }
        Hint(tr("单个附件不超过 8 MB，合计不超过 12 MB；日志过大时自动只保留最近的部分。"))
        if (busy) Hint(stage)
        if (err.isNotEmpty()) {
            Hint(err, errC())
            Link(tr("导出日志手动发送")) { FeedbackUi.open = false; ExportUi.open = true }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(tr("取消"), onClick = ::close, enabled = !busy, modifier = Modifier.weight(1f))
            TextButton(if (busy) tr("提交中…") else tr("提交反馈"), enabled = enabled && !busy && n <= DeskBeacon.FB_MAX, modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary(), onClick = {
                    tried = true
                    if (!chk.ok) return@TextButton
                    busy = true; err = ""
                    scope.launch {
                        val files = ArrayList<File>(shots)
                        var logFile: File? = null
                        if (withLog) {
                            val limit = minOf(DeskBeacon.FB_MAX_FILE, DeskBeacon.FB_MAX_TOTAL - shots.sumOf { it.length() })
                            if (limit >= (64L shl 10)) {
                                stage = tr("正在打包日志…")
                                withContext(Dispatchers.IO) { runCatching { FeedbackUi.zipForFeedback(limit) } }
                                    .onSuccess { logFile = it; files += it }.onFailure { DeskLog.w("反馈", "打包日志失败：${it.message}") }
                            } else DeskLog.w("反馈", "截图已占满附件额度，不附带日志")
                        }
                        stage = tr("正在上传…")
                        val r = withContext(Dispatchers.IO) { DeskBeacon.sendFeedback(content, contact.ifBlank { null }, files, mapOf("log" to (logFile != null), "shots" to shots.size)) }
                        logFile?.let { runCatching { it.delete() } }
                        busy = false; stage = ""
                        if (r.ok) { done = true; DeskBeacon.track("feedback", mapOf("log" to (logFile != null), "shots" to shots.size)) }
                        else {
                            err = FeedbackUi.errorText(r.err)
                            if (FeedbackUi.is405(r.err)) { DeskLog.w("反馈", "反馈：提交失败 ${r.err}，弹窗引导去腾讯频道 bug反馈 板块"); fbNote = ""; fb405 = true }
                        }
                    }
                })
        }
        Hint(tr("提交即表示同意上传以上内容用于排查问题。"))
    }
}

/** 12-19：问题描述不合格时的提示（文案同手机 LogPage 导出对话框）；合格返回 null */
internal fun reasonHint(c: DeskTextCheck.Result): String? = when (c.issue) {
    DeskTextCheck.Issue.NONE -> null
    DeskTextCheck.Issue.TITLE_EMPTY -> tr("请填写标题")
    DeskTextCheck.Issue.REASON_SHORT -> tr("遇到的具体问题至少 {0} 字（现在 {1} 字，标点和空格不算）", DeskTextCheck.MIN_REASON, c.reasonCount)
    DeskTextCheck.Issue.REASON_REPEAT -> tr("请不要用重复的字或句子凑字数，具体说说遇到了什么、怎么复现")
}

/**
 * 12-19（用户定）：反馈截图上传前本地压缩，画质优先、文字要清楚（手机端同规则，见手机 ShotCompress.kt）：
 *  - 原图不超过 1 MB 且长边不超过 2560 px：不动；GIF（可能是动图）、webp（Java 自带解码器读不了）不动。
 *  - 否则长边缩到 2560 px 以内（只缩不放，双三次插值），透明部分铺白底，存 JPEG 质量 92（截图文字仍清楚）。
 *  - 压出来不比原图小就用原图。压缩失败（读不了 / 写不了）也用原图，只记日志。
 */
object ShotCompress {
    const val MAX_SIDE = 2560
    const val QUALITY = 0.92f
    const val SKIP_BYTES = 1L shl 20

    /** 目标尺寸（纯函数，自测覆盖）：长边超过 [MAX_SIDE] 时等比缩到 [MAX_SIDE]，否则原样 */
    fun target(w: Int, h: Int): Pair<Int, Int> {
        val m = maxOf(w, h)
        if (m <= MAX_SIDE || m <= 0) return w to h
        val k = MAX_SIDE.toDouble() / m
        return maxOf(1, Math.round(w * k).toInt()) to maxOf(1, Math.round(h * k).toInt())
    }

    fun compress(src: File): File {
        val ext = src.extension.lowercase()
        if (ext == "gif" || ext == "webp") return src
        return runCatching {
            val img = javax.imageio.ImageIO.read(src) ?: return src
            if (src.length() <= SKIP_BYTES && maxOf(img.width, img.height) <= MAX_SIDE) return src
            val (w, h) = target(img.width, img.height)
            val out = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val g = out.createGraphics()
            try {
                g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_QUALITY)
                g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
                g.color = java.awt.Color.WHITE; g.fillRect(0, 0, w, h)
                g.drawImage(img, 0, 0, w, h, null)
            } finally { g.dispose() }
            val dir = java.nio.file.Files.createTempDirectory("micmask-shot-").toFile().apply { deleteOnExit() }
            val dst = File(dir, src.nameWithoutExtension.take(60) + ".jpg").apply { deleteOnExit() }
            val wr = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next()
            try {
                javax.imageio.ImageIO.createImageOutputStream(dst).use { ios ->
                    wr.output = ios
                    val p = wr.defaultWriteParam.apply { compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT; compressionQuality = QUALITY }
                    wr.write(null, javax.imageio.IIOImage(out, null, null), p)
                }
            } finally { wr.dispose() }
            if (dst.length() in 1 until src.length()) {
                DeskLog.i("反馈", "截图已压缩：${img.width}x${img.height} ${src.length() / 1024} KB → ${w}x$h ${dst.length() / 1024} KB")
                dst
            } else { dst.delete(); src }
        }.getOrElse { DeskLog.w("反馈", "截图压缩失败，用原图：${it.message}"); src }
    }
}
