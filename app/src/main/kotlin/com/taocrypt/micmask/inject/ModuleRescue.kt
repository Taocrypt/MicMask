/*
 * MicMask — GPL-3.0-or-later
 *
 * 模块防卡开机自救（2.1.4）的 App 侧：读模块交到 DE 私有目录的诊断（不需要 root），检测自救事件，
 * 经 su 分项恢复，导出日志时经 su 拉取 /data/adb 下的完整诊断。纯逻辑见 [ModuleRescueInfo]。
 */
package com.taocrypt.micmask.inject

import android.content.Context
import com.taocrypt.micmask.L
import java.io.File
import java.util.concurrent.TimeUnit

object ModuleRescue {
    /** 模块 diag-export.sh 写的目录：/data/user_de/0/<包名>/files/module-diag */
    fun deDir(ctx: Context): File = File(ctx.createDeviceProtectedStorageContext().filesDir, "module-diag")

    private fun read(f: File): String? = runCatching { if (f.isFile) f.readText() else null }.getOrNull()

    fun rescue(ctx: Context): ModuleRescueInfo.Rescue? = ModuleRescueInfo.parseRescue(read(File(deDir(ctx), "RESCUE.txt")))

    /** normal / soft / partial / hard；没装新模块 → "" */
    fun mode(ctx: Context): String = ModuleRescueInfo.currentMode(ShmSink.status(), read(File(deDir(ctx), "state.txt")))

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("module_rescue", 0)

    /** 启动时检查：有没读过的自救事件且模块仍未全部恢复 → 返回它（同时写一行日志） */
    fun pending(ctx: Context): ModuleRescueInfo.Rescue? = runCatching {
        val r = rescue(ctx)
        val m = mode(ctx)
        val seen = prefs(ctx).getLong("seen_epoch", 0L)
        if (r == null || !ModuleRescueInfo.shouldPrompt(r, seen, m)) null else r.also { L.w("MicMask 模块自救：${r.time} 上次开机没完成，模块已降为 ${r.mode}（原因猜测 ${r.reason}，管理器 ${r.manager}，快照 ${r.incident.ifEmpty { "-" }}）；当前状态 $m") }
    }.getOrNull()

    fun markSeen(ctx: Context, r: ModuleRescueInfo.Rescue?) {
        if (r != null) prefs(ctx).edit().putLong("seen_epoch", r.epoch).apply()
    }

    private fun su(cmd: String, timeoutSec: Long = 15): String = runCatching {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val t = Thread { runCatching { out.append(p.inputStream.bufferedReader().readText()) } }.apply { start() }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) p.destroy()
        t.join(1000)
        out.toString().trim()
    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    /** 分项恢复：成功返回新状态（normal / partial），失败返回 null 与原因（第二项）。重启手机后生效。 */
    fun restore(kind: ModuleRescueInfo.Kind): Pair<String?, String> {
        val out = su(ModuleRescueInfo.restoreScript(kind))
        val m = ModuleRescueInfo.parseRestore(out)
        L.i("MicMask 模块自救：恢复 $kind → ${m ?: "失败"}（${out.replace('\n', ' ').take(200)}）")
        return m to out
    }

    /** 导出日志用：经 su 把 /data/adb/micmask/diag（及 KernelSU / APatch 的开机日志）打包到 [out]，最多 [maxBytes]；失败返回 null */
    fun pullFull(out: File, maxBytes: Long = 16L shl 20): File? = runCatching {
        val p = ProcessBuilder("su", "-c", ModuleRescueInfo.PULL_SCRIPT).start()
        var n = 0L
        val t = Thread {
            runCatching {
                p.inputStream.use { ins -> out.outputStream().use { os ->
                    val buf = ByteArray(64 shl 10)
                    while (true) { val k = ins.read(buf); if (k < 0) break; if (n + k > maxBytes) break; os.write(buf, 0, k); n += k }
                } }
            }
        }.apply { start() }
        if (!p.waitFor(20, TimeUnit.SECONDS)) p.destroy()
        t.join(2000)
        if (n > 0) out else { out.delete(); null }
    }.getOrNull()
}
