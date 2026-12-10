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
 */
object AutoUpdate {
    const val FIRST_DELAY_MS = 8_000L
    const val INTERVAL_MS = 12 * 3600_000L
    private const val TICK_MS = 10 * 60_000L

    /** 最近一次检查（自动或手动）发现的新版本；没有为 null */
    var found by mutableStateOf<Updater.Release?>(null); private set
    /** 待弹窗的版本（「稍后」/「跳过」后清空）；[promptManual] = 由手动检查 / 关于页「查看」打开，不受传音中延后影响 */
    var prompt by mutableStateOf<Updater.Release?>(null); private set
    var promptManual by mutableStateOf(false); private set
    /** 关于页版本行的文字（空 = 还没检查） */
    var status by mutableStateOf(if (Updater.supported) "" else Updater.unsupportedMessage); private set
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

    /** 左侧「关于」红点：只对当前平台确实可用的更新显示 */
    val badge: Boolean get() = Updater.supported && found?.let { Updater.canPresentUpdate(DesktopPlatform.osName, it) && Updater.shouldPrompt(it.version, skipped) } == true

    @Volatile private var started = false
    @Volatile private var lastAuto = 0L
    @Volatile var lastCheckAt = 0L; private set

    /** 非 Windows 平台清空任何旧的 Windows 更新状态，避免红点、关于页链接或弹窗残留。 */
    internal fun enforcePlatformSupport(osName: String = DesktopPlatform.osName): Boolean {
        if (Updater.supportedOn(osName)) return true
        found = null; prompt = null; promptManual = false
        status = Updater.unsupportedMessage
        return false
    }

    /** 启动后台定时检查（只调一次；--startup-probe / 自测不调） */
    fun start() {
        if (!enforcePlatformSupport()) return
        if (started) return
        started = true
        Thread({
            runCatching { Thread.sleep(FIRST_DELAY_MS) }
            while (true) {
                try {
                    if (Settings.getBool("upd_auto", true) && System.currentTimeMillis() - lastAuto >= INTERVAL_MS) {
                        lastAuto = System.currentTimeMillis()
                        check(manual = false)
                    }
                } catch (t: Throwable) { DeskLog.w("更新", "自动检查出错：$t") }
                runCatching { Thread.sleep(TICK_MS) }
            }
        }, "mm-upd-auto").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    /** 检查一次（阻塞，在后台线程调）。manual：关于页手动检查——显示失败原因、忽略「跳过此版本」、直接弹窗 */
    fun check(manual: Boolean) {
        if (installing) return
        if (!enforcePlatformSupport()) {
            if (manual) DeskLog.i("更新", "Linux/macOS 版不请求 Windows win-v 更新源")
            return
        }
        if (checking) { if (manual) status = tr("正在检查更新…"); return }
        checking = true
        if (manual || status.isEmpty()) status = tr("正在检查更新…")
        val ch = if (Updater.beta) "测试版" else "正式版"
        try {
            val rel = Updater.check()
            lastCheckAt = System.currentTimeMillis()
            found = rel
            if (rel == null) {
                status = tr("已是最新版本（{0}）", BuildInfo.VERSION)
                DeskLog.i("更新", "${if (manual) "手动" else "自动"}检查（$ch 通道）：已是最新 ${BuildInfo.VERSION}")
            } else {
                status = tr("发现新版本 {0}", rel.version) + (if (rel.pre) tr("（测试版）") else "")
                val show = manual || Updater.shouldPrompt(rel.version, skipped)
                DeskLog.i("更新", "${if (manual) "手动" else "自动"}检查（$ch 通道）：发现 ${rel.tag}${if (show) "" else "（已跳过此版本，不弹窗）"}")
                if (show) { promptManual = manual; prompt = rel }
            }
        } catch (t: Throwable) {
            DeskLog.w("更新", "${if (manual) "手动" else "自动"}检查失败（$ch 通道）：${t.message}")
            status = if (manual) tr("检查更新失败：{0}", t.message ?: "") else ""
        } finally { checking = false }
    }

    /** 关于页「查看」：把已发现的版本再弹出来（等同手动） */
    fun reopen() { if (Updater.supported) found?.takeIf { Updater.canPresentUpdate(DesktopPlatform.osName, it) }?.let { promptManual = true; prompt = it } }

    /** 「稍后」：关掉弹窗，红点保留；下次定时检查（约 12 小时后）或重启后再提示 */
    fun later() { if (installing) return; prompt?.let { DeskLog.i("更新", "稍后再说 ${it.version}") }; prompt = null; if (installError) { progress = ""; installError = false } }

    /** 「跳过此版本」：记住版本号，自动检查不再提示它（比它新的照样提示）；手动检查不受影响 */
    fun skip() {
        if (installing) return
        val r = prompt ?: return
        Settings.set("upd_skip", r.version); skipped = r.version
        DeskLog.i("更新", "跳过版本 ${r.version}")
        prompt = null; progress = ""; installError = false
    }

    /** 「下载并安装」：走 Updater.downloadAndInstall（测速选源 → 下载 → SHA-256 校验 → 启动带界面的安装 → 退出） */
    fun install(rel: Updater.Release) {
        if (!Updater.canPresentUpdate(DesktopPlatform.osName, rel)) { enforcePlatformSupport(); return }
        if (installing) return
        installing = true; installError = false; fraction = -1f; progress = tr("准备下载…")
        promptManual = true; prompt = rel   // 关于页点的也用弹窗显示进度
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
    internal fun testState(foundValue: Updater.Release?, promptValue: Updater.Release?, manual: Boolean, statusValue: String) {
        found = foundValue; prompt = promptValue; promptManual = manual; status = statusValue
    }
    /** 自测用：恢复「跳过此版本」原值（空则删掉设置项的值） */
    internal fun testSkip(v: String) { Settings.set("upd_skip", v); skipped = v }
}
