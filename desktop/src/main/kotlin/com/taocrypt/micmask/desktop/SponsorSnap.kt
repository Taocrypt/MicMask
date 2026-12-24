package com.taocrypt.micmask.desktop

/**
 * 赞赏墙名单的取数顺序（12-24，同手机 ui2/SponsorSnap.kt；后台 Cloudflare 额度用完后赞赏墙会空，加 GitHub 快照兜底）。
 * 纯逻辑，不碰网络，自测见 SelfTest 的 sponsor-cache。
 *
 * 1. 后台接口（实时）；
 * 2. GitHub 上的快照：sponsors/wall.json（main 上的 sponsors.yml 每天北京 08:05 从后台拉一次，含贡献者和档位），
 *    raw 直连不通时走检查更新同一套镜像（Updater.fetchGhNewest）；再不行试旧的爱发电名单 sponsors/sponsors.json（没有贡献者）；
 * 3. 本机上次成功拿到的名单。快照比本机缓存还旧时用本机缓存。
 */
enum class WallSrc { LIVE, SNAPSHOT, CACHE }

/** [asOf] = 这份名单对应的时间（Unix 秒）：实时为当前时间，快照为生成时间，缓存为存入时记下的时间；0 = 不知道 */
data class WallPick(val text: String, val src: WallSrc, val asOf: Long)

object SponsorSnap {
    /** 快照（先试）和旧的爱发电名单（后试），各自 raw 在前、jsDelivr 在后 */
    val SNAPSHOT_URLS = listOf(
        "https://raw.githubusercontent.com/Taocrypt/MicMask/main/sponsors/wall.json",
        "https://cdn.jsdelivr.net/gh/Taocrypt/MicMask@main/sponsors/wall.json",
        "https://raw.githubusercontent.com/Taocrypt/MicMask/main/sponsors/sponsors.json",
        "https://cdn.jsdelivr.net/gh/Taocrypt/MicMask@main/sponsors/sponsors.json",
    )

    private val GENERATED = Regex("\"generated\"\\s*:\\s*(\\d{1,13})")
    private val UPDATED = Regex("\"updated\"\\s*:\\s*(\\d{1,13})")

    /** 名单里的时间戳（秒）：快照取 generated，旧名单取 updated；都没有为 0。毫秒值换成秒。名单条目里没有这两个键，按文本找第一个即可 */
    fun stampOf(text: String): Long {
        val v = (GENERATED.find(text) ?: UPDATED.find(text))?.groupValues?.get(1)?.toLongOrNull() ?: return 0L
        return if (v > 100_000_000_000L) v / 1000 else v
    }

    /** 按顺序取名单：[live] → [snapshots]（第一个合格的）→ [cache]（文本, 时间）；某一步抛异常当作失败。快照比缓存旧时返回缓存。全都没有返回 null */
    fun load(live: () -> String?, snapshots: List<() -> String?>, cache: () -> Pair<String, Long>?, valid: (String) -> Boolean, now: Long): WallPick? {
        attempt(live, valid)?.let { return WallPick(it, WallSrc.LIVE, now) }
        val cached = runCatching { cache() }.getOrNull()?.takeIf { runCatching { valid(it.first) }.getOrDefault(false) }?.let { WallPick(it.first, WallSrc.CACHE, it.second) }
        for (s in snapshots) {
            val t = attempt(s, valid) ?: continue
            val snap = WallPick(t, WallSrc.SNAPSHOT, stampOf(t))
            return if (cached != null && cached.asOf > snap.asOf) cached else snap
        }
        return cached
    }

    private fun attempt(f: () -> String?, valid: (String) -> Boolean): String? =
        runCatching { f()?.takeIf { it.isNotBlank() && valid(it) } }.getOrNull()

    /** 名单要不要写进本机缓存：实时和快照写，缓存本身不重写 */
    fun shouldStore(p: WallPick) = p.src != WallSrc.CACHE

    /** 镜像并发返回的多份里取生成时间最新的合格一份（镜像可能给缓存的旧文件）；没有合格的返回 null */
    fun newest(results: List<String?>, valid: (String) -> Boolean): String? =
        results.filterNotNull().filter { runCatching { valid(it) }.getOrDefault(false) }.maxByOrNull { stampOf(it) }

    /** 自测（SelfTest sponsor-cache）：失败抛异常，成功返回摘要 */
    fun selfTest(): String {
        val ok: (String) -> Boolean = { it.startsWith("{") }
        val now = 1_798_100_000L
        require(stampOf("""{"format":2,"updated":1798000000,"generated":1798070700}""") == 1798070700L) { "stamp generated" }
        require(stampOf("{\n \"format\": 1,\n \"updated\": 1798005481}") == 1798005481L) { "stamp updated" }
        require(stampOf("""{"sponsors":[]}""") == 0L && stampOf("x") == 0L) { "stamp none" }
        require(stampOf("""{"generated":1798070700123}""") == 1798070700L) { "stamp ms" }
        var calls = 0
        load({ "{live}" }, listOf({ calls++; "{s}" }), { "{c}" to 1L }, ok, now)!!.let {
            require(it.src == WallSrc.LIVE && it.asOf == now && calls == 0 && shouldStore(it)) { "live first: $it $calls" }
        }
        val seq = mutableListOf<String>()
        load({ throw java.io.IOException("429") }, listOf({ seq += "raw"; null }, { seq += "cdn"; "<html>" }, { seq += "legacy"; """{"updated":1798005481}""" }, { seq += "never"; "{x}" }), { null }, ok, now)!!.let {
            require(it.src == WallSrc.SNAPSHOT && it.asOf == 1798005481L && seq == listOf("raw", "cdn", "legacy")) { "snapshot chain: $it $seq" }
        }
        load({ null }, listOf({ """{"generated":1798070700}""" }), { "{old}" to 1798000000L }, ok, now)!!.let {
            require(it.src == WallSrc.SNAPSHOT) { "snapshot newer than cache: $it" }
        }
        load({ null }, listOf({ """{"generated":1798070700}""" }), { "{pm}" to 1798090000L }, ok, now)!!.let {
            require(it.src == WallSrc.CACHE && it.text == "{pm}" && !shouldStore(it)) { "cache newer than snapshot: $it" }
        }
        load({ null }, listOf({ throw RuntimeException() }, { "" }), { "{c}" to 5L }, ok, now)!!.let {
            require(it.src == WallSrc.CACHE && it.asOf == 5L) { "all fail → cache: $it" }
        }
        require(load({ null }, listOf({ null }), { null }, ok, now) == null) { "nothing" }
        require(load({ null }, emptyList(), { "garbage" to 5L }, ok, now) == null) { "bad cache" }
        require(load({ null }, emptyList(), { throw IllegalStateException() }, ok, now) == null) { "cache throws" }
        require(newest(listOf(null, """{"generated":1}""", "<html>", """{"generated":3}""", """{"generated":2}"""), ok) == """{"generated":3}""") { "newest" }
        require(newest(listOf(null, "<html>"), ok) == null) { "newest none" }
        return "时间戳 4 项、取数顺序 8 项、镜像取最新 2 项"
    }
}
