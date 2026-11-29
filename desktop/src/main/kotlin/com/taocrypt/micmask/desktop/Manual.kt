package com.taocrypt.micmask.desktop

/**
 * 「使用说明」：在系统浏览器打开网页版手册。
 * 2026-11-29 评估过 App 内本机渲染（CI 46164203598 实测）：安装包体积增量很小，但打开手册后常驻内存
 * 增加约 6–14 MB（关闭并 GC 后仍在，主要是 Skia 字形缓存与绘制表面），超过 5 MB 的预算，所以改回跳网页。
 * 官网电脑版手册页：/desktop/manual（渲染 docs/desktop-manual.md，见仓库 site/desktop/manual/）。
 * 官网补丁合进 main 并部署前该页不存在：打开前先探一下（3 秒），不是 200 就退回 GitHub 上的 Markdown 原文。
 */
object Manual {
    const val WEB_URL = "https://micmask.taocrypt.com/desktop/manual"
    const val FALLBACK_URL = "https://github.com/Taocrypt/MicMask/blob/feat/desktop-windows/docs/desktop-manual.md"

    /** 后台探测后打开（界面线程调用，立即返回） */
    fun open() {
        Thread({
            val ok = runCatching {
                val c = java.net.URI("$WEB_URL/").toURL().openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 3000; c.readTimeout = 3000; c.instanceFollowRedirects = true; c.requestMethod = "HEAD"
                c.setRequestProperty("User-Agent", "MicMask-Desktop/${BuildInfo.VERSION}")
                (c.responseCode == 200).also { c.disconnect() }
            }.getOrDefault(false)
            openUrl(if (ok) WEB_URL else FALLBACK_URL)
        }, "mm-manual").apply { isDaemon = true; start() }
    }
}
