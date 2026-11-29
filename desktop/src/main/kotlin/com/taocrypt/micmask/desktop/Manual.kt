package com.taocrypt.micmask.desktop

/**
 * 「使用说明」：在系统浏览器打开网页版手册。
 * 2026-11-29 评估过 App 内本机渲染（CI 46164203598 实测）：安装包体积增量很小，但打开手册后常驻内存
 * 增加约 6–14 MB（关闭并 GC 后仍在，主要是 Skia 字形缓存与绘制表面），超过 5 MB 的预算，所以改回跳网页。
 * 官网手册页上线后把 WEB_URL 换成官网地址。
 */
object Manual {
    const val WEB_URL = "https://github.com/Taocrypt/MicMask/blob/feat/desktop-windows/docs/desktop-manual.md"
}
