package com.taocrypt.micmask.perftest

import java.io.File

/**
 * shell 进程入口（每个 模型×档位 单独起一个进程）：
 *   app_process ... com.taocrypt.micmask.perftest.ShellProbe header [q9]
 *   app_process ... com.taocrypt.micmask.perftest.ShellProbe <模型文件> <档位> [q6|q9]
 * qnntest-9：环境变量 MICMASK_LIBDIR = App 的 nativeLibraryDir（LiteRT 在这里找 MediaTek 编译插件 / dispatch 库），
 *   MICMASK_LRTCACHE = 编译缓存根目录（shell 可写，默认 /data/local/tmp/micmask-lrtcache）
 */
object ShellProbe {
    @JvmStatic fun main(args: Array<String>) {
        val out: (String) -> Unit = { println(it); System.out.flush() }
        try {
            if (args.getOrNull(0) == "header") { Probe.header(out, "shell 进程"); if (args.getOrNull(1) == "q9") LiteRtProbe.header(out, System.getenv("MICMASK_LIBDIR")) }
            else if (args.getOrNull(0) == "stress") TierStress.run(File(args[1]), File(args[2]), args.getOrNull(3)?.toIntOrNull() ?: 60, args.getOrNull(4)?.toIntOrNull() ?: 4, args.getOrNull(5)?.toIntOrNull() ?: 3, out)
            else if (args.getOrNull(2) == "q9") LiteRtProbe.runOne9(File(args[0]), args[1], System.getenv("MICMASK_LIBDIR"),
                File(System.getenv("MICMASK_LRTCACHE") ?: "/data/local/tmp/micmask-lrtcache").also { it.mkdirs() }, out)
            else if (args.getOrNull(2) == "q6") Probe.runOne6(File(args[0]), args[1], System.getenv("MICMASK_QNN_DIR"), System.getenv("MICMASK_QNN_NOPREP"), out)
            else Probe.runOne(File(args[0]), args[1], out)
        } catch (t: Throwable) {
            out("shell 测试异常：$t"); t.stackTrace.take(8).forEach { out("  at $it") }
        }
        System.exit(0)
    }
}
