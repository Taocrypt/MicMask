package com.taocrypt.micmask.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale

/**
 * 电脑版 Beacon（统计 / 公告 / 赞赏墙），与手机端同一后台、同一 App（读同一个公告源），接口照手机端 beacon/Beacon.kt：
 *   GET  {base}/v1/{appId}/config?lang=&ch=windows&track=&iid=   公告（不带 ver：电脑版版本号与手机 versionCode 不可比，版本条件对电脑版不生效）
 *   GET  {base}/v1/{appId}/sponsors                              赞赏墙
 *   POST {base}/v1/{appId}/events  {iid,sid,ver,vn,ch,os,dev,lang,plat,ev:[…]}
 *   请求头 X-Client-Key。
 * 平台维度：后台目前没有「平台」字段，电脑版用渠道 ch=windows 区分（统计按渠道分组；公告在后台条件里选渠道
 * 「windows」= 只给电脑版，选「github」= 只给手机版，不选 = 都显示）；另外每条事件带 plat=windows，请求体带 plat 字段，后台以后加平台维度可直接用。
 * 客户端还会过滤公告里的 platforms / plat 字段（数组或逗号分隔，后台以后加了就生效）：写了且不含 windows 的不显示。
 *
 * 开关：BEACON_URL / BEACON_APP_ID / BEACON_KEY 构建时注入（CI：secrets.BEACON_URL、secrets.BEACON_APP_ID、secrets.DESKTOP_BEACON_KEY）。
 * 任何一个为空 → [enabled]=false：不发任何请求，界面只显示「未启用」，不显示任何占位数据。
 * 统计（照手机 BeaconHub + beacon SDK 的 ESSENTIAL 机制）：
 *  - 基础统计 = 手机 beacon SDK 的 ESSENTIAL 清单：$launch（启动）、$notice_view / $notice_click（公告曝光/点击）、
 *    $slot_view / $slot_click（推荐位曝光/点击）。首启同意弹窗点「确定」（同意当前版本说明 [CONSENT_VERSION]）后就上报，
 *    不受「匿名使用统计」开关限制（用户 2026-11-29 决定，与手机一致）；只带随机安装 ID、版本、系统语言，os/dev 留空，
 *    事件属性里也不带 osv/arch（统计关时 $launch 只带 plat；以前排队的也在上报前去掉）。
 *    $notice_ack（已读）/ $notice_mute（不再提示）不在手机 ESSENTIAL 里，同手机仍只在打开匿名统计时上报。
 *  - 完整统计：同意框里勾选（默认勾）或设置里打开「匿名使用统计」。
 *  - 公告、赞赏墙不需要统计同意（与手机一致）。
 * 赞助者（照手机 BeaconHub）：config.sponsor {until,iat,sig} 用内置公钥验签（签名内容含 appId 和本机 installId），
 *   有效期内推荐位全部不显示；爱发电下单 custom_order_id=<appId>:<installId> 付款后自动绑定；[bindSponsor] 用订单号手动绑定。
 *   设备 ID = [installId]（Settings beacon_iid），config 的 iid、下单 custom_order_id、绑定请求的 iid、验签用的 iid 都是它。
 */
object DeskBeacon {
    /** 自测可覆盖（指向本机模拟服务）；正式运行用构建注入的值 */
    @Volatile var testOverride: Triple<String, String, String>? = null
    private val url get() = testOverride?.first ?: BuildInfo.BEACON_URL
    private val appId get() = testOverride?.second ?: BuildInfo.BEACON_APP_ID
    private val key get() = testOverride?.third ?: BuildInfo.BEACON_KEY
    val enabled get() = url.isNotBlank() && appId.isNotBlank() && key.isNotBlank()
    private val base get() = url.trimEnd('/') + "/v1/" + appId
    const val CHANNEL = "windows"
    const val PLATFORM = "windows"
    /** 同意框版本：2 = 加基础统计（启动、公告/推荐位曝光与点击，同意即开启）的说明，v1 同意过的用户重新确认一次（同手机 alpha94 做法） */
    const val CONSENT_VERSION = 2

    /** 请求计数（自测验证「未启用时不发任何请求」） */
    @Volatile var requests = 0; private set

    // ------------------------------------------------ 同意 / 统计开关

    var analytics by mutableStateOf(Settings.getBool("beacon_analytics", false)); private set
    fun enableAnalytics(v: Boolean) {
        analytics = v; Settings.setBool("beacon_analytics", v)
        if (!v) synchronized(queue) { loadQueue(); dropQueued(); saveQueue() }
    }
    /** 已同意的说明版本（Compose 状态：同意框据此立即关闭，与网络、config 拉取无关） */
    var consentVer by mutableStateOf(Settings.getInt("beacon_consent", 0)); private set
    /** 需要弹同意框：启用了后台且没确认过当前版本说明。读 [consentVer]，点「确定」后界面立即重组 */
    val consentNeeded get() = enabled && consentVer < CONSENT_VERSION
    fun acceptConsent(stats: Boolean) {
        Settings.setInt("beacon_consent", CONSENT_VERSION); consentVer = CONSENT_VERSION
        enableAnalytics(stats); track("\$launch", launchProps())
    }
    /** 基础统计（[ESSENTIAL]）是否开启：同意过当前版本说明即开，不看统计开关 */
    val essentialOn get() = enabled && consentVer >= CONSENT_VERSION
    /** 同意即上报的基础事件（与手机 beacon SDK 的 ESSENTIAL 相同，见文件头） */
    val ESSENTIAL = setOf("\$launch", "\$notice_view", "\$notice_click", "\$slot_view", "\$slot_click")
    /** 只有基础统计时要去掉的事件属性（系统版本 / 架构；同手机基础统计不带机型、系统版本） */
    private val FULL_ONLY_PROPS = listOf("osv", "arch")
    private fun allowed(name: String) = analytics || (essentialOn && name in ESSENTIAL)

    val installId: String by lazy {
        Settings.get("beacon_iid").takeIf { Regex("^[A-Za-z0-9_-]{16,64}$").matches(it) }
            ?: Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) }).also { Settings.set("beacon_iid", it) }
    }
    private val sessionId = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(12).also { SecureRandom().nextBytes(it) })

    // ------------------------------------------------ HTTP

    class Resp(val code: Int, val body: String, val etag: String?)
    private fun req(u: String, method: String = "GET", body: String? = null, etag: String? = null): Resp {
        requests++
        val c = URL(u).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method; c.connectTimeout = 8000; c.readTimeout = 10000; c.useCaches = false
            c.setRequestProperty("X-Client-Key", key)
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "MicMask-Desktop/${BuildInfo.VERSION}")
            if (etag != null) c.setRequestProperty("If-None-Match", etag)
            if (body != null) {
                val b = body.toByteArray(Charsets.UTF_8)
                c.doOutput = true; c.setRequestProperty("Content-Type", "application/json; charset=utf-8"); c.setFixedLengthStreamingMode(b.size)
                c.outputStream.use { it.write(b) }
            }
            val code = c.responseCode
            val st = if (code >= 400) c.errorStream else if (code == 304) null else c.inputStream
            return Resp(code, st?.use { String(it.readBytes(), Charsets.UTF_8) } ?: "", c.getHeaderField("ETag"))
        } finally { c.disconnect() }
    }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ------------------------------------------------ 公告

    data class Button(val text: String, val url: String?)
    data class Notice(
        val id: Long, val title: String, val body: String, val buttons: List<Button>, val style: String, val frequency: String,
        val priority: Int, val rev: Long, val force: String, val ackSeconds: Int, val kind: String, val end: Long?,
    )

    private val cacheFile get() = File(Settings.dir, "beacon_config.json")
    @Volatile var config: JSONObject? = null; private set
    /** 最近一次拉配置是否失败（界面：「暂时无法加载」） */
    var configFailed by mutableStateOf(false); private set
    /** 配置刷新计数（Compose 观察） */
    var configRev by mutableStateOf(0); private set

    /** 自测用：清掉内存里的配置（模拟首次启动、后台不可达）；同意状态只改内存里的 Compose 状态，自测结束再还原 */
    fun testResetConfig() { config = null; configFailed = false }
    fun testSetConsent(v: Int) { consentVer = v }

    @Volatile private var lastFetch = 0L
    /** 拉配置（带 ETag；离线用缓存）。在 IO 线程调用 */
    fun fetchConfig() {
        if (!enabled) return
        lastFetch = System.currentTimeMillis()
        if (config == null) runCatching { config = JSONObject(cacheFile.readText()) }
        val q = "lang=${enc(Locale.getDefault().toLanguageTag())}&ch=$CHANNEL&track=${if (Updater.isPre(BuildInfo.VERSION)) "beta" else "stable"}&iid=${enc(installId)}&plat=$PLATFORM"
        val r = runCatching { req("$base/config?$q", etag = Settings.get("beacon_etag").ifEmpty { null }.takeIf { config != null }) }.getOrNull()
        when (r?.code) {
            200 -> runCatching { val j = JSONObject(r.body); config = j; cacheFile.writeText(r.body); Settings.set("beacon_etag", r.etag ?: ""); configFailed = false }
                .onFailure { configFailed = config == null }
            304 -> configFailed = false
            else -> { configFailed = config == null; DeskLog.log('W', "系统", "公告配置拉取失败：${r?.code ?: "网络错误"}") }
        }
        configRev++
    }

    /** 当前有效的全部公告（已按平台过滤、过期的去掉） */
    fun notices(c: JSONObject? = config): List<Notice> {
        val arr = c?.optJSONArray("notices") ?: return emptyList()
        val now = System.currentTimeMillis()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.filter { forWindows(it) }.map { o ->
            val bs = o.optJSONArray("buttons") ?: JSONArray()
            Notice(o.optLong("id"), o.optString("title"), o.optString("body"),
                (0 until bs.length()).mapNotNull { bs.optJSONObject(it) }.map { Button(it.optString("text"), it.optString("url").ifEmpty { null }) },
                o.optString("style", "dialog"), o.optString("frequency", "once"), o.optInt("priority"), o.optLong("rev"),
                o.optString("force", "none"), o.optInt("ackSeconds"), o.optString("kind", "normal"),
                if (o.has("end") && !o.isNull("end")) o.optLong("end") else null)
        }.filter { it.end == null || it.end > now }.sortedByDescending { it.priority }
    }

    /** 公告的平台字段（platforms / plat，数组或逗号分隔）：没写 = 所有平台；写了就必须含 windows / desktop */
    fun forWindows(o: JSONObject): Boolean {
        val raw = o.opt("platforms") ?: o.opt("plat") ?: return true
        val list = when (raw) {
            is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
            else -> raw.toString().split(',')
        }.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return list.isEmpty() || "windows" in list || "desktop" in list || "all" in list
    }

    /** 本次启动要弹的公告（频率规则同手机：once 同版本只一次、daily 每天一次、every_launch 每次启动；阻断 > 强制阅读 > 普通） */
    private val shownThisLaunch = HashSet<Long>()
    fun pending(): List<Notice> {
        val today = System.currentTimeMillis() / 86_400_000L
        return notices().filter {
            when {
                it.force == "block" -> true
                it.force == "ack" -> Settings.get("bn_ack_${it.id}") != it.rev.toString() && it.id !in shownThisLaunch
                Settings.get("bn_mute_${it.id}") == it.rev.toString() -> false
                it.frequency == "once" -> Settings.get("bn_once_${it.id}") != it.rev.toString()
                it.frequency == "daily" -> Settings.get("bn_day_${it.id}") != today.toString()
                else -> it.id !in shownThisLaunch
            }
        }.sortedBy { when (it.force) { "block" -> 0; "ack" -> 1; else -> 2 } }
    }
    fun blocking(): Notice? = notices().firstOrNull { it.force == "block" }
    /** 距上次拉配置超过 [ms] 才重拉（关于页打开时用：付款后不用重启也能看到赞助生效） */
    fun refreshIfStale(ms: Long) { if (enabled && System.currentTimeMillis() - lastFetch > ms) runCatching { fetchConfig() } }
    fun markShown(n: Notice) {
        shownThisLaunch += n.id
        Settings.set("bn_once_${n.id}", n.rev.toString()); Settings.set("bn_day_${n.id}", (System.currentTimeMillis() / 86_400_000L).toString())
        track("\$notice_view", mapOf("notice" to n.id))
    }
    fun markAcked(n: Notice) { Settings.set("bn_ack_${n.id}", n.rev.toString()); track("\$notice_ack", mapOf("notice" to n.id)) }
    fun markMuted(n: Notice) { Settings.set("bn_mute_${n.id}", n.rev.toString()); track("\$notice_mute", mapOf("notice" to n.id)) }
    fun clicked(n: Notice, button: String) = track("\$notice_click", mapOf("notice" to n.id, "button" to button))

    // ------------------------------------------------ 推荐位（照手机 BeaconHub / BeaconUi 的自营推荐位）
    // 位置：about（关于页）、home_bottom（传音页底部），与手机同名，后台一条推荐位不写 platforms 时两端都显示，写了按平台过滤。
    // 规则同手机：每个位置每次启动挑一次（最高优先级组内按 weight 加权随机）；曝光 $slot_view 按「日期|id|位置」当天只报一次；
    // 关闭只隐藏这一条到当天本地 24:00，同位置有别的条目就换下一条；点击报 $slot_click 后用浏览器打开。
    // 上报：$slot_view / $slot_click 是基础统计，同意框确认后即报，不受统计开关限制（同手机）；赞助者（[isSponsor]）不显示任何推荐位（同手机）。
    data class Slot(val id: Long, val position: String, val title: String, val subtitle: String, val image: String?, val url: String?, val weight: Int, val priority: Int)
    private val picked = HashMap<String, Slot>()
    private val sessionSeen = HashSet<String>()
    var slotRev by mutableStateOf(0); private set
    private fun today() = java.text.SimpleDateFormat("yyyyMMdd", Locale.US).format(java.util.Date())

    fun slots(c: JSONObject? = config): List<Slot> {
        val arr = c?.optJSONArray("slots") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.filter { forWindows(it) }.map { o ->
            Slot(o.optLong("id"), o.optString("position"), o.optString("title"), o.optString("subtitle"),
                o.optString("image").ifBlank { null }?.takeIf { it != "null" }, o.optString("url").ifBlank { null }?.takeIf { it != "null" },
                o.optInt("weight", 1), o.optInt("priority"))
        }.filter { it.title.isNotBlank() }
    }

    private fun dismissedToday(): Set<String> { val d = today() + "|"; return Settings.get("slot_dismiss_ids").split(',').filter { it.startsWith(d) }.map { it.removePrefix(d) }.toSet() }

    /** 这个位置本次启动显示的推荐（没有/已关闭/未启用 → null）。读 configRev / slotRev，配置刷新或关闭后界面自动重组 */
    fun slot(position: String): Slot? {
        @Suppress("UNUSED_VARIABLE") val r = slotRev + configRev
        if (!enabled) return null
        if (isSponsor) return null
        val c = config ?: return null
        val gone = dismissedToday()
        return synchronized(picked) {
            val cur = picked[position]
            if (cur != null && "${cur.id}|$position" !in gone && slots(c).any { it.id == cur.id }) cur
            else pick(slots(c).filter { it.position == position && "${it.id}|$position" !in gone }).also { if (it != null) picked[position] = it else picked.remove(position) }
        }
    }

    /** 最高优先级组内按权重随机（纯函数，rnd 给自测固定） */
    fun pick(list: List<Slot>, rnd: Double = Math.random()): Slot? {
        if (list.isEmpty()) return null
        val top = list.maxOf { it.priority }
        val cands = list.filter { it.priority == top }
        var r = (rnd * cands.sumOf { maxOf(1, it.weight) }).toInt()
        for (s in cands) { r -= maxOf(1, s.weight); if (r < 0) return s }
        return cands.last()
    }

    fun slotViewed(s: Slot, position: String) {
        val k = "${s.id}|$position"
        synchronized(sessionSeen) { if (!sessionSeen.add(k)) return }
        val d = today()
        val cur = Settings.get("slot_seen").split(',').filter { it.startsWith("$d|") }
        if ("$d|$k" in cur) return
        Settings.set("slot_seen", (cur + "$d|$k").joinToString(","))
        track("\$slot_view", mapOf("slot" to s.id, "pos" to position))
    }

    fun dismissSlot(s: Slot, position: String) {
        val d = today()
        Settings.set("slot_dismiss_ids", (Settings.get("slot_dismiss_ids").split(',').filter { it.startsWith("$d|") } + "$d|${s.id}|$position").joinToString(","))
        slotRev++
    }

    fun openSlot(s: Slot, position: String) {
        track("\$slot_click", mapOf("slot" to s.id, "pos" to position))
        s.url?.let { openUrl(it) }
    }

    // ------------------------------------------------ 赞赏墙

    /** 12-19：补齐手机弹幕要用的字段（头像、金额、首次 / 最近赞助、到期、提交次数）；旧名单没有这些字段时为 0 / 空 */
    data class Entry(val name: String, val tier: String?, val active: Boolean, val contributor: Boolean, val remark: String?,
                     val avatar: String = "", val amount: Double = 0.0, val since: Long = 0, val last: Long = 0, val expire: Long = 0, val commits: Int = 0)
    data class Plan(val id: String, val title: String, val price: String)
    data class Wall(val count: Int, val total: Double, val sponsors: List<Entry>, val contributors: List<Entry>, val plans: List<Plan> = emptyList())

    private val wallCacheFile get() = File(Settings.dir, "sponsors_cache.json")
    /** 本机缓存名单对应的时间（Unix 秒）：实时拿到的记拉取时间，快照记快照生成时间 */
    private const val WALL_AT = "sponsors_cache_at"
    /** 最近一次 [sponsors] 用的是本地缓存（联网都失败了） */
    @Volatile var wallFromCache = false
    /** 最近一次 [sponsors] 的来源与名单对应的时间（Unix 秒）；不是 LIVE 时界面显示「数据更新于 …」 */
    @Volatile var wallSrc = WallSrc.LIVE
    @Volatile var wallAsOf = 0L

    /** 能当名单用的 JSON：对象且带 sponsors 数组 */
    private fun wallOk(t: String) = runCatching { JSONObject(t).optJSONArray("sponsors") != null }.getOrDefault(false)

    /** GitHub 上的名单：raw 走 [Updater.fetchGhNewest]（直连 / 用户镜像 / 候选镜像），jsDelivr 直接取 */
    private fun ghWall(u: String): String? =
        if (u.startsWith("https://raw.githubusercontent.com/")) Updater.fetchGhNewest(u, ::wallOk)
        else {
            val c = URL(u).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 8000; c.readTimeout = 8000; c.useCaches = false
                c.setRequestProperty("User-Agent", "MicMask-Desktop/${BuildInfo.VERSION}")
                if (c.responseCode == 200) c.inputStream.use { it.readBytes() }.takeIf { it.size <= (2 shl 20) }?.let { String(it, Charsets.UTF_8) } else null
            } finally { c.disconnect() }
        }

    /**
     * 拉赞赏墙（12-24 起同手机 SponsorSnap）：后台接口（实时，需构建时配了密钥）→ GitHub 快照 wall.json → 旧的爱发电名单 sponsors.json → 本地缓存；
     * 快照比本地缓存旧时用本地缓存。联网拿到的都写缓存并记下时间（GitHub 名单没有档位时沿用缓存里的档位）。
     * 全都没有才抛异常（界面显示「暂时无法加载」）。后台返回空表就是空表 —— 不编造任何名字。
     */
    fun sponsors(): Wall {
        val cachedText = runCatching { wallCacheFile.readText() }.getOrNull()
        val cached = cachedText?.let { runCatching { JSONObject(it) }.getOrNull() }
        val p = SponsorSnap.load(
            live = {
                if (!enabled) null
                else runCatching { req("$base/sponsors") }.onFailure { DeskLog.w("赞赏", "名单接口失败：${it.message}，改用 GitHub 名单") }.getOrNull()?.let { r ->
                    if (r.code == 200) r.body else { DeskLog.w("赞赏", "名单接口 HTTP ${r.code}，改用 GitHub 名单"); null }
                }
            },
            snapshots = SponsorSnap.SNAPSHOT_URLS.map { u -> { ghWall(u) } },
            cache = { cachedText?.let { it to (Settings.get(WALL_AT).toLongOrNull() ?: 0L) } },
            valid = ::wallOk,
            now = System.currentTimeMillis() / 1000,
        ) ?: throw IllegalStateException("名单联网失败且没有本地缓存")
        val j = JSONObject(p.text)
        if (SponsorSnap.shouldStore(p)) {
            if ((j.optJSONArray("plans")?.length() ?: 0) == 0) cached?.optJSONArray("plans")?.let { j.put("plans", it) }
            runCatching { wallCacheFile.writeText(j.toString()); Settings.set(WALL_AT, p.asOf.toString()) }
        }
        if (p.src != WallSrc.LIVE) DeskLog.w("赞赏", "名单用${if (p.src == WallSrc.SNAPSHOT) "GitHub 快照" else "本地缓存"}（时间 ${p.asOf}）")
        wallFromCache = p.src == WallSrc.CACHE
        wallSrc = p.src; wallAsOf = p.asOf
        return parseWall(j)
    }

    /** 头像：avatar 优先；没有时填了 QQ 号就用 QQ 官方头像接口（同手机 SponsorWall.avatarOf） */
    private fun avatarOf(o: JSONObject): String = o.optString("avatar").ifBlank {
        o.optString("qq").filter { it.isDigit() }.takeIf { it.length in 5..12 }?.let { "https://q1.qlogo.cn/g?b=qq&nk=$it&s=100" } ?: ""
    }

    fun parseWall(j: JSONObject): Wall {
        val now = System.currentTimeMillis() / 1000
        fun arr(k: String) = j.optJSONArray(k)?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } ?: emptyList()
        val sp = arr("sponsors").mapNotNull { o ->
            val name = o.optString("name").trim(); if (name.isEmpty()) return@mapNotNull null
            val c = o.optString("kind", "sponsor") == "contributor"
            val exp = o.optLong("expire", 0)
            Entry(name, if (c) null else o.optString("tier").ifEmpty { null }, c || exp == 0L || exp > now, c, o.optString("remark").ifEmpty { null },
                avatar = avatarOf(o), amount = o.optDouble("amount", 0.0), since = o.optLong("since", 0), last = o.optLong("last", 0), expire = exp)
        }
        val gh = arr("contributors").mapNotNull { o ->
            val name = o.optString("name").ifEmpty { o.optString("login") }.trim(); if (name.isEmpty()) return@mapNotNull null
            Entry(name, null, true, true, o.optString("remark").ifEmpty { null }, avatar = avatarOf(o).ifEmpty { o.optString("avatar_url") }, commits = o.optInt("contributions", 0))
        }
        val plans = arr("plans").mapNotNull { o -> Plan(o.optString("id").trim(), o.optString("title").trim(), o.optString("price").trim()).takeIf { it.id.isNotEmpty() && it.title.isNotEmpty() } }
        return Wall(j.optInt("count"), j.optDouble("total", 0.0), sp, gh, plans)
    }

    /** 爱发电链接：启用时带 custom_order_id=<app>:<设备 ID>（与手机 SDK sponsorOrderUrl 同格式，付款后自动绑定本机）；planId 空 = 自选金额；未启用给作者主页 */
    fun donateUrl(planId: String? = null): String = if (enabled)
        "https://afdian.com/order/create?" + (if (planId.isNullOrBlank()) "" else "plan_id=${enc(planId)}&") + "product_type=0&custom_order_id=${enc("$appId:$installId")}"
        else "https://afdian.com/a/taocrypt"

    // ------------------------------------------------ 赞助者（照手机 BeaconHub / beacon SDK Sponsors.kt）

    /** 服务端赞助签名公钥（SPKI DER base64，与手机 SponsorSig.DEFAULT_KEY 相同）；自测可替换 */
    private const val SPONSOR_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEo9nVkReXAI+NQT0vG91+i9yLrk7Qt3ZGrPeB8hlyZgoxOQFsAUX5idzJg9NgehsK6ozxmXXLUtHgWogLXvdmSg=="
    @Volatile var testSponsorKey: String? = null
    @Volatile private var sigMemo: Pair<String, Boolean>? = null

    /** 本机赞助到期（毫秒）：最近一次 config 的 sponsor 字段验签通过且未过期才返回，否则 0。读 [configRev]，配置刷新后界面跟着变 */
    val sponsorUntil: Long get() {
        @Suppress("UNUSED_VARIABLE") val r = configRev
        if (!enabled) return 0
        val s = config?.optJSONObject("sponsor") ?: return 0
        val until = s.optLong("until"); val iat = s.optLong("iat"); val sig = s.optString("sig")
        if (until <= System.currentTimeMillis() || sig.isEmpty()) return 0
        val k = "$appId|$installId|$until|$iat|$sig"
        val ok = sigMemo?.takeIf { it.first == k }?.second ?: verifySponsor(testSponsorKey ?: SPONSOR_KEY, appId, installId, until, iat, sig).also { sigMemo = k to it }
        return if (ok) until else 0
    }
    /** 赞助者：有效期内隐藏所有推荐位 */
    val isSponsor: Boolean get() = sponsorUntil > System.currentTimeMillis()

    /** 签名内容同服务端 signSponsor / 手机 SponsorSig："beacon-sponsor-v1\n<app>\n<iid>\n<until>\n<iat>"，ECDSA P-256 SHA-256，sig 为 base64url 的 r‖s */
    fun verifySponsor(publicKey: String, app: String, iid: String, until: Long, iat: Long, sig: String): Boolean = runCatching {
        val raw = Base64.getUrlDecoder().decode(sig.trimEnd('='))
        if (raw.size != 64) return false
        val key = java.security.KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)))
        val v = java.security.Signature.getInstance("SHA256withECDSA")
        v.initVerify(key)
        v.update("beacon-sponsor-v1\n$app\n$iid\n$until\n$iat".toByteArray(Charsets.UTF_8))
        v.verify(p1363ToDer(raw))
    }.getOrDefault(false)

    private fun p1363ToDer(raw: ByteArray): ByteArray {
        fun int(b: ByteArray) = java.math.BigInteger(1, b).toByteArray().let { byteArrayOf(0x02, it.size.toByte()) + it }
        val body = int(raw.copyOfRange(0, 32)) + int(raw.copyOfRange(32, 64))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    /** 订单号绑定结果：ok / not_found / limit / expired / rate_limited / bad_request / not_configured / network（同手机 BeaconHub.BindResult） */
    data class BindResult(val code: String, val until: Long = 0, val maxDevices: Int = 3, val evicted: Int = 0, val nextAt: Long = 0)

    /** 用爱发电订单号把本机（[installId]）绑定为赞助设备；成功后去掉 ETag 重拉 config（拿到签名的赞助状态）。在 IO 线程调用 */
    fun bindSponsor(orderNo: String): BindResult {
        if (!enabled) return BindResult("not_configured")
        val body = JSONObject().put("iid", installId).put("order_no", orderNo.trim()).toString()
        val r = runCatching { req("$base/sponsors/bind", "POST", body) }.getOrNull() ?: return BindResult("network")
        val j = runCatching { JSONObject(r.body) }.getOrNull() ?: JSONObject()
        if (r.code == 200 && j.optBoolean("ok", true)) {
            Settings.set("beacon_etag", "")
            runCatching { fetchConfig() }
            return BindResult("ok", j.optLong("until"), j.optInt("max_devices", 3), j.optInt("evicted"))
        }
        return BindResult(j.optString("error").ifEmpty { "network" }, nextAt = j.optLong("next_at", 0))
    }

    // ------------------------------------------------ 统计

    private val queue = ArrayList<JSONObject>()
    private val queueFile get() = File(Settings.dir, "beacon_queue.json")
    @Volatile private var loaded = false

    /** 统计开时带 Windows 版本 / 架构；只有基础统计时只带 plat（track 会自动加） */
    private fun launchProps(): Map<String, Any?> = if (analytics) mapOf("osv" to (System.getProperty("os.version") ?: ""), "arch" to (System.getProperty("os.arch") ?: "")) else emptyMap()

    /** 启动：拉公告、记 $launch、每 60 秒上报一次。未启用时什么都不做 */
    fun start() {
        if (!enabled) return
        Thread({
            runCatching { fetchConfig() }
            if (!consentNeeded) track("\$launch", launchProps())
            var n = 0
            while (true) {
                try { Thread.sleep(60_000) } catch (_: InterruptedException) { break }
                runCatching { flush() }
                n++
                // 阻断公告期间每分钟重拉（维护结束/公告下线后自动解除）；平时每 6 小时重拉一次（托盘常驻时公告、赞助状态也能更新）
                if (blocking() != null || n % 360 == 0) runCatching { fetchConfig() }
            }
        }, "beacon").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    /** 记录事件（启用 + 打开统计才排队；基础事件 [ESSENTIAL] 同意过说明即排队）。只传类别与数值，不传用户内容 */
    fun track(name: String, props: Map<String, Any?> = emptyMap()) {
        if (!enabled || !allowed(name)) return
        val p = JSONObject().put("plat", PLATFORM)
        for ((k, v) in props.entries.take(9)) when (v) { is String -> p.put(k, v.take(100)); is Number, is Boolean -> p.put(k, v); else -> {} }
        synchronized(queue) {
            loadQueue()
            queue.add(JSONObject().put("n", name).put("t", System.currentTimeMillis()).put("p", p))
            while (queue.size > 500) queue.removeAt(0)
            saveQueue()
        }
    }

    /** 按当前开关删掉队列里不允许上报的事件（同手机 SDK dropQueued） */
    private fun dropQueued() { val full = analytics; val ess = essentialOn; queue.removeAll { !full && !(ess && it.optString("n") in ESSENTIAL) } }

    fun flush() {
        if (!enabled) return
        val full = analytics
        if (!full && !essentialOn) return
        if (!full) synchronized(queue) { loadQueue(); val n = queue.size; dropQueued(); if (queue.size != n) saveQueue() }
        while (true) {
            val batch = synchronized(queue) { loadQueue(); queue.take(50) }
            if (batch.isEmpty()) return
            // 只有基础统计时去掉事件里的系统版本 / 架构（统计开时排进队列、后来关掉的 $launch）
            val ev = if (full) JSONArray(batch) else JSONArray(batch.map { e ->
                val p = e.optJSONObject("p"); if (p == null || FULL_ONLY_PROPS.none { p.has(it) }) e
                else JSONObject(e.toString()).also { c -> FULL_ONLY_PROPS.forEach { c.getJSONObject("p").remove(it) } }
            })
            // 只有基础统计时 os 只报「Windows」不带版本，dev 留空
            val body = JSONObject().put("iid", installId).put("sid", sessionId).put("ver", 0).put("vn", BuildInfo.VERSION).put("ch", CHANNEL)
                .put("os", osLabel(full)).put("dev", "").put("lang", Locale.getDefault().toLanguageTag())
                .put("plat", PLATFORM).put("ev", ev)
            val code = runCatching { req("$base/events", "POST", body.toString()).code }.getOrDefault(-1)
            if (code in 200..299 || (code in 400..499 && code != 429)) synchronized(queue) { repeat(batch.size) { if (queue.isNotEmpty()) queue.removeAt(0) }; saveQueue() }
            else return
        }
    }

    // ------------------------------------------------ 12-17 软件内反馈（照手机 beacon/Beacon.kt sendFeedback）
    // POST {base}/v1/{appId}/feedback，X-Client-Key；无附件发 JSON {content, ver, meta, contact?, iid?}；有附件 multipart：字段 content / ver / meta(JSON 字符串) /
    // contact / iid + 每个文件一个 name="file" 的部分；成功 = HTTP 201；错误带状态码，如 "file_too_large (413)"、"429"。
    // ver：手机传 versionCode 整数，后台公告 / 开关按它比较（config 的 ver= 也是整数）；后台代码不在本仓库、无法确认是否收字符串，
    // 电脑版统计上报（events）一直传 ver=0 + vn，这里同样 ver=0，真实版本放 meta.vn，另带 plat=windows、ch=windows、os / osv（Windows 版本）。
    // iid 规则同统计：打开「匿名使用统计」才带。内容 2–2000 字、meta ≤10 项、附件 ≤5 个、单个 ≤8MB、合计 ≤12MB（同手机 / 后台限制，先在本地检查）。

    const val FB_MIN = 2
    const val FB_MAX = 2000
    const val FB_MAX_FILES = 5
    const val FB_MAX_FILE = 8L shl 20
    const val FB_MAX_TOTAL = 12L shl 20

    /** 反馈入口是否可用（后台 secrets 齐全） */
    fun feedbackEnabled() = enabled

    /** 反馈结果：ok = HTTP 201；err = network / disabled / content_length / too_many_files / file_too_large / 后台的 error (状态码) / 状态码 */
    data class FbResult(val ok: Boolean, val err: String?, val code: Int)

    /** 反馈 meta（纯函数，自测覆盖）：真实版本、平台、渠道、Windows 版本、架构、语言 + [extra]，最多 10 项 */
    fun feedbackMeta(extra: Map<String, Any?> = emptyMap()): JSONObject {
        val m = JSONObject().put("vn", BuildInfo.VERSION).put("plat", PLATFORM).put("ch", CHANNEL)
            .put("os", System.getProperty("os.name").orEmpty().take(40)).put("osv", System.getProperty("os.version").orEmpty().take(40))
            .put("arch", System.getProperty("os.arch").orEmpty().take(20)).put("lang", Locale.getDefault().toLanguageTag())
        for ((k, v) in extra) { if (m.length() >= 10) break; when (v) { is String -> m.put(k, v.take(200)); is Number, is Boolean -> m.put(k, v); else -> {} } }
        return m
    }

    /** 提交前的本地检查（纯函数）：不过返回错误代码，过了返回 null */
    fun feedbackCheck(content: String, files: List<File>): String? {
        val n = content.trim().length
        if (n < FB_MIN || n > FB_MAX) return "content_length"
        if (files.size > FB_MAX_FILES) return "too_many_files"
        if (files.any { !it.isFile }) return "file_missing"
        if (files.any { it.length() > FB_MAX_FILE } || files.sumOf { it.length() } > FB_MAX_TOTAL) return "file_too_large"
        return null
    }

    /** 提交反馈（阻塞，后台线程调用）。结果写日志 tag「反馈」（只记字数、附件数和大小，不记内容） */
    fun sendFeedback(content: String, contact: String? = null, files: List<File> = emptyList(), extra: Map<String, Any?> = emptyMap()): FbResult {
        val r = sendFeedbackRaw(content, contact, files, extra)
        val sz = files.sumOf { it.length() }
        val msg = "提交反馈：${if (r.ok) "成功（HTTP 201）" else "失败（${r.err}）"}；描述 ${content.trim().length} 字，联系方式${if (contact.isNullOrBlank()) "未填" else "已填"}，附件 ${files.size} 个共 ${sz / 1024} KB"
        if (r.ok) DeskLog.i("反馈", msg) else DeskLog.w("反馈", msg)
        return r
    }

    private fun sendFeedbackRaw(content: String, contact: String?, files: List<File>, extra: Map<String, Any?>): FbResult {
        if (!enabled) return FbResult(false, "disabled", 0)
        feedbackCheck(content, files)?.let { return FbResult(false, it, 0) }
        val text = content.trim()
        val m = feedbackMeta(extra)
        val iid = if (analytics) installId else null
        val u = "$base/feedback"
        requests++
        val c = runCatching { URL(u).openConnection() as HttpURLConnection }.getOrElse { return FbResult(false, "network", -1) }
        return try {
            c.requestMethod = "POST"; c.connectTimeout = 8000; c.readTimeout = 60000; c.useCaches = false; c.doOutput = true
            c.setRequestProperty("X-Client-Key", key); c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "MicMask-Desktop/${BuildInfo.VERSION}")
            if (files.isEmpty()) {
                val b = JSONObject().put("content", text).put("ver", 0).put("meta", m)
                contact?.trim()?.takeIf { it.isNotEmpty() }?.let { b.put("contact", it.take(200)) }
                iid?.let { b.put("iid", it) }
                val bytes = b.toString().toByteArray(Charsets.UTF_8)
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8"); c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            } else {
                val boundary = "----mmdesk" + java.lang.Long.toHexString(SecureRandom().nextLong())
                val fields = linkedMapOf("content" to text, "ver" to "0", "meta" to m.toString())
                contact?.trim()?.takeIf { it.isNotEmpty() }?.let { fields["contact"] = it.take(200) }
                iid?.let { fields["iid"] = it }
                val head = StringBuilder().apply { for ((k, v) in fields) append("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n") }.toString().toByteArray(Charsets.UTF_8)
                val parts = files.map { f ->
                    val safe = f.name.replace("\"", "_").replace("\r", "").replace("\n", "")
                    ("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$safe\"\r\nContent-Type: ${mimeOf(f.name)}\r\n\r\n").toByteArray(Charsets.UTF_8) to f
                }
                val tail = "--$boundary--\r\n".toByteArray(Charsets.UTF_8)
                val total = head.size.toLong() + parts.sumOf { it.first.size + it.second.length() + 2 } + tail.size
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary"); c.setFixedLengthStreamingMode(total)
                c.outputStream.use { out ->
                    out.write(head)
                    for ((h, f) in parts) { out.write(h); f.inputStream().use { it.copyTo(out, 64 * 1024) }; out.write("\r\n".toByteArray()) }
                    out.write(tail)
                }
            }
            val code = c.responseCode
            val body = (if (code >= 400) c.errorStream else c.inputStream)?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
            if (code == 201) FbResult(true, null, code) else {
                val e = runCatching { JSONObject(body).optString("error") }.getOrNull().orEmpty()
                FbResult(false, if (e.isEmpty()) "$code" else "$e ($code)", code)
            }
        } catch (e: Exception) { FbResult(false, "network", -1) } finally { c.disconnect() }
    }

    private fun mimeOf(n: String) = when (n.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "webp" -> "image/webp"; "gif" -> "image/gif"
        "zip" -> "application/zip"; "txt", "log" -> "text/plain"; else -> "application/octet-stream"
    }

    /** 系统版本：统计开时报 os.name（JDK 21 能分出「Windows 10」「Windows 11」；os.version 两者都是 10.0）；
     *  只有基础统计时只报「Windows」，不带版本（同意框写明基础统计不含 Windows 版本，平台本来就随 plat 上报） */
    internal fun osLabel(full: Boolean): String {
        if (!full) return "Windows"
        val n = System.getProperty("os.name").orEmpty().trim()
        return (if (n.startsWith("Windows")) n else "Windows " + System.getProperty("os.version").orEmpty()).take(20)
    }

    private fun loadQueue() {
        if (loaded) return
        loaded = true
        runCatching { val a = JSONArray(queueFile.readText()); for (i in 0 until a.length()) a.optJSONObject(i)?.let { queue.add(it) } }
    }
    private fun saveQueue() { runCatching { queueFile.writeText(JSONArray(queue.toList()).toString()) } }

    /** $crash：异常类名 + 前 3 个本包栈帧（DeskLog 的未捕获异常处理里调用） */
    fun crash(th: Thread, ex: Throwable) {
        if (!enabled || !allowed("\$crash")) return
        val frames = ex.stackTrace.filter { it.className.startsWith("com.taocrypt.micmask") }.take(3)
            .map { "${it.className.removePrefix("com.taocrypt.micmask.")}.${it.methodName}:${it.lineNumber}".take(100) }
        val p = linkedMapOf<String, Any?>("cls" to ex.javaClass.name.take(100), "thread" to (if (th.name.contains("AWT-EventQueue")) "ui" else "bg"))
        frames.forEachIndexed { i, s -> p["f${i + 1}"] = s }
        track("\$crash", p)
    }
}
