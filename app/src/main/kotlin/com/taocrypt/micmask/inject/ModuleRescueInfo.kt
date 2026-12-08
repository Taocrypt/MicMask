/*
 * MicMask — GPL-3.0-or-later
 *
 * 模块防卡开机自救（2.1.4）的纯逻辑：解析模块交给 App 的 RESCUE.txt / state.txt / status，判断要不要提示，
 * 生成「分项恢复」的 su 命令。不依赖 Android、不调 tr()，附 JVM 单测 ModuleRescueTest。
 *
 * 模块侧（tools/magisk-module）：
 *  - post-fs-data.sh：上次开机没完成（持续 ≥45 s，或看门狗主动重启过，或 system_server / zygote 重启 ≥2 次）→
 *    normal / partial 时「软禁用」mode=soft（skip_mount + zygisk → zygisk.off）；soft 时再失败 → mode=hard（disable）
 *  - diag-export.sh：把 RESCUE.txt、state.txt 等复制到 App 的 DE 私有目录 files/module-diag/
 *  - /dev/micmask/status 里 mode=（soft / partial 时还有 rescue=时间）
 */
package com.taocrypt.micmask.inject

object ModuleRescueInfo {
    const val MOD_DIR = "/data/adb/modules/micmask_privapp"
    const val DIAG_DIR = "/data/adb/micmask/diag"

    /** 一次自救记录（RESCUE.txt） */
    data class Rescue(
        val time: String,
        val epoch: Long,
        /** 自救当时降到的级别：soft / hard */
        val mode: String,
        /** 原因猜测：privapp-allowlist / micmask-zygisk / zygisk-env / system_server-crash / watchdog-loop / unknown */
        val reason: String,
        val manager: String,
        val incident: String,
    )

    enum class Kind { PRIV, ZYG, ALL }

    fun kv(text: String): Map<String, String> = text.lineSequence().mapNotNull { l ->
        val i = l.indexOf('='); if (i <= 0) null else l.substring(0, i).trim() to l.substring(i + 1).trim()
    }.toMap()

    fun parseRescue(text: String?): Rescue? {
        if (text.isNullOrBlank()) return null
        val m = kv(text)
        val mode = m["mode"].orEmpty()
        if (mode != "soft" && mode != "hard") return null
        return Rescue(m["time"].orEmpty(), m["epoch"]?.toLongOrNull() ?: 0L, mode, m["reason"].orEmpty().ifEmpty { "unknown" },
            m["manager"].orEmpty(), m["incident"].orEmpty())
    }

    /**
     * 模块当前状态：/dev/micmask/status（本次开机，模块在跑时才有）优先，否则 DE 目录里的 state.txt（开机完成后导出；
     * 整体停用那次由 post-fs-data 导出）。normal / soft / partial / hard；都读不到 → ""（没装新模块）。
     */
    fun currentMode(status: String?, stateTxt: String?): String {
        kv(status.orEmpty())["mode"]?.takeIf { it.isNotEmpty() }?.let { return it }
        return kv(stateTxt.orEmpty())["mode"].orEmpty()
    }

    /** 启动时要不要弹提示：有比上次已读更新的自救记录，且模块现在仍不是 normal（用户已全部恢复就不弹） */
    fun shouldPrompt(r: Rescue?, seenEpoch: Long, mode: String): Boolean =
        r != null && r.epoch > seenEpoch && mode != "normal" && mode != ""

    /** 分项恢复的 su 脚本；输出含 MM_OK mode=<新状态>，模块目录不在时输出 MM_NOMOD。重启手机后生效。 */
    fun restoreScript(kind: Kind): String = buildString {
        append("M=$MOD_DIR; S=$DIAG_DIR/state; ")
        append("[ -d \$M ] || { echo MM_NOMOD; exit 0; }; ")
        append("rm -f \$M/disable; ")
        if (kind == Kind.PRIV || kind == Kind.ALL) append("rm -f \$M/skip_mount; ")
        if (kind == Kind.ZYG || kind == Kind.ALL) append("if [ -d \$M/zygisk.off ] && [ ! -d \$M/zygisk ]; then mv \$M/zygisk.off \$M/zygisk; fi; ")
        append("if [ ! -f \$M/skip_mount ] && [ ! -d \$M/zygisk.off ]; then m=normal; else m=partial; fi; ")
        append("if [ -f \$S ]; then sed -i \"s/^mode=.*/mode=\$m/; s/^fail=.*/fail=0/\" \$S; fi; ")
        append("echo MM_OK mode=\$m")
    }

    /** 恢复结果里的新状态；失败 → null */
    fun parseRestore(out: String): String? = Regex("MM_OK mode=(\\w+)").find(out)?.groupValues?.get(1)

    /** 用 su 打包完整诊断（含 KernelSU / APatch 自带的开机日志）到 stdout */
    const val PULL_SCRIPT = "cd /data/adb 2>/dev/null || exit 1; L=''; for p in micmask/diag ksu/log ap/log; do [ -e \$p ] && L=\"\$L \$p\"; done; " +
        "[ -n \"\$L\" ] || exit 1; tar -czf - \$L 2>/dev/null"
}
