package com.taocrypt.micmask.perftest

import java.io.File

/** 不带 LiteRT 的构建（默认）：qnntest-9 档位不可用。构建带 LiteRT 的包：-PperftestLitert=true */
object LiteRtProbe {
    const val AVAILABLE = false
    const val VERSION_NAME = "未带 LiteRT"
    fun header(out: (String) -> Unit, libDir: String?) { out("LiteRT：本包未带（构建时加 -PperftestLitert=true）") }
    fun runOne9(f: File, tier: String, libDir: String?, cacheRoot: File, out: (String) -> Unit) {
        out("  本包未带 LiteRT，跳过"); out("RESULT|${f.name}|$tier|FAIL"); out("RESULT9|${f.name}|$tier|FAIL")
    }
}
