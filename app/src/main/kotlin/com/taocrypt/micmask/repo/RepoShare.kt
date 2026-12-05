package com.taocrypt.micmask.repo

/**
 * 模型仓库分享文字 + 剪贴板自动填充（添加仓库弹窗）。纯 Kotlin，不调 tr()，便于单测。
 * 分享格式：「MicMask 模型仓库：<备注名>\n<地址>」，无备注名时为「MicMask 模型仓库\n<地址>」；英文界面用 "MicMask model repo"。
 * 解析时中英两种开头都认。
 */
object RepoShare {
    const val HEAD_ZH = "MicMask 模型仓库"
    const val HEAD_EN = "MicMask model repo"
    private val HEAD = Regex("^\\s*MicMask\\s*(?:模型仓库|model\\s*repo(?:sitory)?)\\s*[:：]?\\s*(.*)$", RegexOption.IGNORE_CASE)

    fun format(name: String, url: String, english: Boolean = false): String {
        val h = if (english) HEAD_EN else HEAD_ZH
        val n = name.trim()
        return (if (n.isEmpty()) h else if (english) "$h: $n" else "$h：$n") + "\n" + url.trim()
    }

    data class Parsed(val name: String, val url: String)

    /** 分享文字 → 备注名 + 地址；不是分享格式返回 null */
    fun parseShare(text: String?): Parsed? {
        val lines = text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
        val i = lines.indexOfFirst { HEAD.matches(it) }
        if (i < 0) return null
        var name = HEAD.matchEntire(lines[i])!!.groupValues[1].trim()
        // 地址：标题行后第一个像链接的行；也容忍地址和标题写在同一行（名字为空）
        val rest = lines.drop(i + 1)
        val raw = rest.firstOrNull { looksLikeUrl(it) } ?: if (looksLikeUrl(name)) name.also { name = "" } else return null
        val url = ModelRepo.normalizeInput(raw)
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        return Parsed(name.take(20), url)
    }

    private fun looksLikeUrl(s: String) = ModelRepo.normalizeInput(s).let { it.startsWith("http://") || it.startsWith("https://") } &&
        Regex("[a-z0-9-]+\\.[a-z]{2,}", RegexOption.IGNORE_CASE).containsMatchIn(s)

    private val HOSTS = Regex("^https?://(?:www\\.)?(?:cnb\\.cool|cnb\\.build|modelscope\\.cn|modelscope\\.ai|github\\.com)/[^/?#]+/[^/?#]+", RegexOption.IGNORE_CASE)

    /** 单独一个链接，像模型仓库（CNB / 魔搭 / GitHub 仓库，或以 models.json 结尾的 http(s) 链接）时返回规范化后的地址 */
    fun repoLink(text: String?): String? {
        val t = text.orEmpty().trim()
        if (t.isEmpty() || t.length > 500 || t.contains('\n')) return null
        val u = ModelRepo.normalizeInput(t)
        if (!u.startsWith("http://") && !u.startsWith("https://")) return null
        val path = u.substringBefore('#').substringBefore('?')
        return if (HOSTS.containsMatchIn(u) || path.endsWith("/models.json", ignoreCase = true)) u else null
    }

    sealed class Fill {
        object None : Fill()
        data class Filled(val name: String, val url: String) : Fill()
        /** 剪贴板里的仓库已在列表里 */
        data class Exists(val url: String) : Fill()
    }

    /** 添加仓库弹窗打开时：剪贴板 → 要不要自动填。[existing] 为已添加的仓库地址；按清单地址比较，写法不同也算同一个 */
    fun clipFill(text: String?, existing: List<String>): Fill {
        val p = parseShare(text) ?: repoLink(text)?.let { Parsed("", it) } ?: return Fill.None
        val mu = runCatching { ModelRepo.manifestUrl(p.url) }.getOrDefault(p.url)
        val dup = existing.any { e -> e.trim() == p.url || runCatching { ModelRepo.manifestUrl(e) }.getOrNull()?.let { it.isNotEmpty() && it == mu } == true }
        return if (dup) Fill.Exists(p.url) else Fill.Filled(p.name, p.url)
    }
}
