package com.taocrypt.micmask.repo

/** 官方模型仓库识别：地址里含 Taocrypt/MicMask（不分大小写，CNB / 魔搭等都算）。纯 Kotlin，便于单测 */
object OfficialRepo {
    fun isOfficial(url: String): Boolean = url.lowercase().replace('\\', '/').contains("taocrypt/micmask")
}
