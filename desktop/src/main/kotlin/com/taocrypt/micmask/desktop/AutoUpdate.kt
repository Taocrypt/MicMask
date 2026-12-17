package com.taocrypt.micmask.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 自动检查更新 + 新版本弹窗的状态（关于页与弹窗共用）。
 *  - 启动：主窗口首帧、后台初始化之后再等 [FIRST_DELAY_MS]，在后台线程查一次（设置「自动检查更新」upd_auto 开时），不阻塞启动。
 *  - 长时间运行：每 [TICK_MS] 醒一次，距上次自动检查满 [INTERVAL_MS] 再查（按墙上时钟算，电脑睡眠唤醒后也能补上）。
 *  - 自动检查失败只写日志，界面不提示；手动检查（关于页「检查」）失败才显示原因。
 *  - 发现新版本：自动检查跳过「跳过此版本」记下的版本（upd_skip，比它新的照样提示）；手动检查不受影响。
 *  - 弹窗时机（Ui.kt UpdateOverlay）：同意框 / 公告 / 其它对话框优先，它们关掉后再弹；正在传音（接收端有手机连着或正在发送）时不弹，
 *    只在左侧「关于」上显示红点，传音停了（空闲）再弹。手机连着时不打断通话 / 游戏里的声音。
 *  - 12-17 强制更新：通道清单（win-beta.json / win-stable.json，按当前更新通道）里的「最低可用版本」min_supported_version（也认 minVersion），
 *    或最新版本发布说明里的「最低支持版本: x」行，高于当前版本时 [forced] 非空：弹不可关闭的更新框（无「稍后 / 跳过」，「跳过此版本」对它无效），
 *    只留「立即更新」和「退出」，下载失败可重试并保留「打开下载页」；传音中也照弹，但不自动断开传音。
 *    清单拉不到（离线 / 镜像都不通）时不拦，只写日志 —— 不能因为离线把用户锁死；也不把强制状态存盘（下次启动重新判断）。
 *    启动后约 [FIRST_DELAY_MS] 就查一次；「自动检查更新」关着时也查最低可用版本（只拉一个小清单），之后照原节奏。
 */
object AutoUpdate {
    /** 12-17：以前 8 秒；强制更新要尽早判断，改为约 1 秒（在后台线程，不阻塞启动） */
    const val FIRST_DELAY_MS = 1_000L
    const val INTERVAL_MS = 12 * 3600_000L
    private const val TICK_MS = 10 * 60_000L

    /** 最近一次检查（自动或手动）发现的新版本；没有为 null */
    var found by mutableStateOf<Updater.Release?>(null); private set
    /** 待弹窗的版本（「稍后」/「跳过」后清空）；[promptManual] = 由手动检查 / 关于页「查看」打开，不受传音中延后影响 */
    var prompt by mutableStateOf<Updater.Release?>(null); private set
    var promptManual by mutableStateOf(false); private set
    /** 关于页版本行的文字（空 = 还没检查） */
    var status by mutableStateOf(""); private set
    var checking by mutableStateOf(false); private set
    /** 下载 / 安装进行中（弹窗不可关、按钮禁用） */
    var installing by mutableStateOf(false); private set
    /** 下载进度文字（出错时是错误原因，[installError] = true） */
    var progress by mutableStateOf(""); private set
    var installError by mutableStateOf(false); private set
    /** 下载进度 0..1；-1 = 不显示进度条（测速中 / 未开始） */
    var fraction by mutableFloatStateOf(-1f); private set
    /** 「跳过此版本」记下的版本（设置项 upd_skip） */
    var skipped by mutableStateOf(Settings.get("upd_skip")); private set

    /** 正在传音：接收端有手机连着，或正在发送 / 连接中（自测可替换） */
    @Volatile var busyProbe: () -> Boolean = { DeskLink.rxPeer != null || DeskLink.txOn }
    fun busy() = runCatching { busyProbe() }.getOrDefault(false)

    /** 左侧「关于」红点：有新版本且不是被跳过的那个；必须更新时总显示 */
    val badge: Boolean get() = forced != null || found?.let { Updater.shouldPrompt(it.version, skipped) } == true

    /** 12-17 强制更新：min = 最低可用版本，rel = 要装的版本（清单 / API 里最新的；可能为 null = 只能去下载页），src = 最低版本从哪来 */
    data class Forced(val min: String, val rel: Updater.Release?, val src: String)
    /** 非空 = 当前版本已停用，必须更新（不可关闭的更新框） */
    var forced by mutableStateOf<Forced?>(null); private set
    /** 拉通道清单（自测可替换；抛异常 = 拉不到） */
    @Volatile var feedProbe: (Boolean) -> Updater.Feed = { Updater.fetchFeedFull(it) }

    /**
     * 判断要不要强制更新（阻塞，后台线程）：[rel] = 同一次检查里 GitHub API / 清单找到的最新版本（发布说明里的「最低支持版本」也算）。
     * 清单拉不到：不拦（保持本次运行里已知的结果，启动时就是不拦），写日志。返回最新的 [forced]。
     */
    fun checkForced(rel: Updater.Release? = null, beta: Boolean = Updater.beta, current: String = BuildInfo.VERSION): Forced? {
        val ch = if (beta) "测试版" else "正式版"
        val feed = try { feedProbe(beta) } catch (t: Throwable) {
            DeskLog.w("更新", "强制更新检查（$ch 通道）：拉取通道清单失败（${t.message ?: t.javaClass.simpleName}），不拦截（离线时不锁住）" +
                (forced?.let { "；沿用本次运行里已知的最低可用版本 ${it.min}" } ?: ""))
            return forced
        }
        val fromNotes = rel?.let { Updater.minFromNotes(it.notes) } ?: ""
        val min = Updater.maxMin(feed.minVersion, fromNotes)
        val src = when { min.isEmpty() -> ""; min == feed.minVersion -> "通道清单 ${if (beta) "win-beta" else "win-stable"}.json"; else -> "${rel?.tag} 发布说明" }
        val f = if (Updater.mustUpdate(current, min)) {
            val target = listOfNotNull(rel, feed.rel).filter { Updater.isNewer(it.version, current) }
                .maxWithOrNull { x, y -> if (Updater.isNewer(x.version, y.version)) 1 else if (Updater.isNewer(y.version, x.version)) -1 else 0 }
            Forced(min, target, src)
        } else null
        val prev = forced
        if (f != null && (prev == null || prev.min != f.min || prev.rel?.tag != f.rel?.tag))
            DeskLog.w("更新", "强制更新（$ch 通道）：当前版本 $current 低于最低可用版本 $min（来自 $src），已停用，需要更新" +
                (f.rel?.let { "；可更新到 ${it.version}" } ?: "；没找到可安装的新版本，只能去下载页") + "（弹不可关闭的更新框，跳过记录对它无效）")
        else if (f == null && prev != null) DeskLog.i("更新", "强制更新解除（$ch 通道）：最低可用版本 ${min.ifEmpty { "未设置" }}，当前 $current 可用")
        else if (f == null && min.isNotEmpty()) DeskLog.i("更新", "最低可用版本 $min（来自 $src），当前 $current 可用")
        forced = f
        return f
    }

    @Volatile private var started = false
    @Volatile private var lastAuto = 0L
    @Volatile var lastCheckAt = 0L; private set

    /** 启动后台定时检查（只调一次；--startup-probe / 自测不调） */
    fun start() {
        if (started) return
        started = true
        Thread({
            runCatching { Thread.sleep(FIRST_DELAY_MS) }
            while (true) {
                try {
                    if (System.currentTimeMillis() - lastAuto >= INTERVAL_MS) {
                        lastAuto = System.currentTimeMillis()
                        // 「自动检查更新」关着时也查最低可用版本（只拉通道清单，不弹普通的新版本提示）
                        if (Settings.getBool("upd_auto", true)) check(manual = false) else checkForced()
                    }
                } catch (t: Throwable) { DeskLog.w("更新", "自动检查出错：$t") }
                runCatching { Thread.sleep(TICK_MS) }
            }
        }, "mm-upd-auto").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    /** 检查一次（阻塞，在后台线程调）。manual：关于页手动检查——显示失败原因、忽略「跳过此版本」、直接弹窗 */
    fun check(manual: Boolean) {
        if (installing) return
        if (checking) { if (manual) status = tr("正在检查更新…"); return }
        checking = true
        if (manual || status.isEmpty()) status = tr("正在检查更新…")
        val ch = if (Updater.beta) "测试版" else "正式版"
        try {
            val rel = try { Updater.check() } catch (t: Throwable) { checkForced(); throw t }
            lastCheckAt = System.currentTimeMillis()
            found = rel
            checkForced(rel)
            if (rel == null) {
                status = tr("已是最新版本（{0}）", BuildInfo.VERSION)
                DeskLog.i("更新", "${if (manual) "手动" else "自动"}检查（$ch 通道）：已是最新 ${BuildInfo.VERSION}")
            } else {
                status = tr("发现新版本 {0}", rel.version) + (if (rel.pre) tr("（测试版）") else "")
                val show = manual || Updater.shouldPrompt(rel.version, skipped)
                DeskLog.i("更新", "${if (manual) "手动" else "自动"}检查（$ch 通道）：发现 ${rel.tag}${if (show) "" else "（已跳过此版本，不弹窗）"}")
                if (show && forced == null) { promptManual = manual; prompt = rel }
            }
        } catch (t: Throwable) {
            DeskLog.w("更新", "${if (manual) "手动" else "自动"}检查失败（$ch 通道）：${t.message}")
            status = if (manual) tr("检查更新失败：{0}", t.message ?: "") else ""
        } finally { checking = false }
    }

    /** 关于页「查看」：把已发现的版本再弹出来（等同手动） */
    fun reopen() { if (forced != null) return; found?.let { promptManual = true; prompt = it } }

    /** 「稍后」：关掉弹窗，红点保留；下次定时检查（约 12 小时后）或重启后再提示（必须更新时没有「稍后」） */
    fun later() { if (installing || forced != null) return; prompt?.let { DeskLog.i("更新", "稍后再说 ${it.version}") }; prompt = null; if (installError) { progress = ""; installError = false } }

    /** 「跳过此版本」：记住版本号，自动检查不再提示它（比它新的照样提示）；手动检查不受影响 */
    fun skip() {
        if (installing || forced != null) return
        val r = prompt ?: return
        Settings.set("upd_skip", r.version); skipped = r.version
        DeskLog.i("更新", "跳过版本 ${r.version}")
        prompt = null; progress = ""; installError = false
    }

    /** 「下载并安装」：走 Updater.downloadAndInstall（测速选源 → 下载 → SHA-256 校验 → 启动带界面的安装 → 退出） */
    fun install(rel: Updater.Release) {
        if (installing) return
        installing = true; installError = false; fraction = -1f; progress = tr("准备下载…")
        if (forced == null) { promptManual = true; prompt = rel }   // 关于页点的也用弹窗显示进度（必须更新时进度显示在强制更新框里）
        else DeskLog.i("更新", "强制更新：开始下载 ${rel.version}")
        Thread({
            runCatching {
                Updater.downloadAndInstall(rel) { got, total, src ->
                    fraction = if (total > 0 && got > 0) (got.toDouble() / total).toFloat().coerceIn(0f, 1f) else -1f
                    progress = if (got <= 0) src else tr("正在下载 {0}：{1} / {2} MB（{3}）", rel.version, "%.1f".format(got / 1048576.0), "%.1f".format(total / 1048576.0), src)
                }
            }.onSuccess { progress = tr("安装程序已启动，MicMask 将退出"); fraction = 1f; status = progress }
                .onFailure {
                    progress = tr("自动安装失败：{0}。可点「发布页」手动下载安装", it.message ?: it.javaClass.simpleName)
                    installError = true; fraction = -1f; status = progress; installing = false
                }
        }, "mm-upd-install").apply { isDaemon = true; start() }
    }

    /** 自测用：直接设置待弹窗的版本 / 清空 */
    internal fun testPrompt(r: Updater.Release?, manual: Boolean = false) { promptManual = manual; prompt = r; found = r }
    /** 自测用：恢复「跳过此版本」原值（空则删掉设置项的值） */
    internal fun testSkip(v: String) { Settings.set("upd_skip", v); skipped = v }
    /** 自测用：清掉强制更新状态 */
    internal fun testForced(f: Forced?) { forced = f }
}
