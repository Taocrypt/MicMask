package com.taocrypt.micmask.perftest

import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.io.File

/** App 进程测试：跑在独立的 :probe 进程里，结果逐行写文件；每项跑完自杀，崩溃也不影响界面 */
class ProbeService : Service() {
    // 用 bindService(BIND_IMPORTANT) 绑定：进程跟着前台 Activity 拿前台调度，不会被丢到小核
    // 返回的 Binder 让界面进程 linkToDeath：本进程死了界面马上知道（qnntest-9 起替代 /proc/<pid> 轮询）
    override fun onBind(intent: Intent?): IBinder? { if (intent != null) run(intent); return android.os.Binder() }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int { if (intent != null) run(intent); return START_NOT_STICKY }
    private fun run(intent: Intent) {
        // DSP 侧按 ADSP_LIBRARY_PATH 找 skel，必须在本进程里设置
        runCatching { android.system.Os.setenv("ADSP_LIBRARY_PATH", "${applicationInfo.nativeLibraryDir};/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp", true) }
        val logFile = File(intent.getStringExtra("log") ?: return)
        val model = intent.getStringExtra("model"); val tier = intent.getStringExtra("tier") ?: "cpu"
        val q9 = intent.getBooleanExtra("q9", false)
        Thread(null, {
            val w = logFile.bufferedWriter()
            val out: (String) -> Unit = { synchronized(w) { w.write(it); w.newLine(); w.flush() } }
            // Java 层未捕获异常（含其它线程）也写进日志，再让进程照常死
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { th, e ->
                runCatching { out("  未捕获异常（线程 ${th.name}）：$e"); e.stackTrace.take(8).forEach { out("    at $it") } }
                prev?.uncaughtException(th, e)
            }
            try {
                out("PID|${android.os.Process.myPid()}")
                out("  [:probe] 开始 ${model?.let { File(it).name } ?: "header"} · $tier")
                if (model == null) { Probe.header(out, "App 进程"); if (q9) LiteRtProbe.header(out, applicationInfo.nativeLibraryDir) }
                else if (q9) LiteRtProbe.runOne9(File(model), tier, applicationInfo.nativeLibraryDir, filesDir, out)
                else if (Probe.TIERS6.any { it.first == tier } && intent.getBooleanExtra("q6", false)) Probe.runOne6(File(model), tier, intent.getStringExtra("qnn"), intent.getStringExtra("qnn_noprep"), out)
                else Probe.runOne(File(model), tier, out)
            } catch (t: Throwable) { out("异常：$t"); t.stackTrace.take(8).forEach { out("  at $it") } }
            out("END"); w.close()
            android.os.Process.killProcess(android.os.Process.myPid())
        }, "probe", 64L * 1024 * 1024).start()   // 64 MB 线程栈：排除大模型建图递归爆栈
    }
}
