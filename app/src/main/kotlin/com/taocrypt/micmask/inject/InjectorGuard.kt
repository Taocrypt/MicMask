package com.taocrypt.micmask.inject

import android.os.Process
import java.io.File

/**
 * 注入进程（shell / root 身份，Shizuku 用户服务或自启 ShellMain）的单例与清理记录（2.1.1 exitstuck）。
 *
 * 背景：注入进程不是 App 的进程，vivo「一键清理」/ 强行停止 App 不会结束它。以前只靠「App 死亡 → System.exit」，
 * 一旦退出卡住（或 App 换了一个新的注入进程却没结束旧的），旧进程会继续持有 AudioPolicy 注入，用户只能重启手机。
 *
 * 这里只做与具体服务无关的部分：
 *  - [acquire]：同一时刻只留一个注入进程，「新的优先」——发现更早的注入进程就先写停止请求（stop.<pid>，对方看门狗
 *    1 s 内注销策略、还原后自杀），超时再 SIGKILL；发现比自己新的就自己让路。另用抽象 socket 占一个锁名，方便排查。
 *  - [stopRequested]：看门狗轮询的停止请求文件（App 经 Shizuku / su 写，或新注入进程写）。
 *  - [record]：清理记录追加到 [LOG]，App 下次连上 / 启动时导入自己的日志（App 可能已经不在，只能落文件）。
 */
object InjectorGuard {
    const val DIR = "/data/local/tmp/micmask-models"
    const val LOG = "$DIR/injector-cleanup.log"
    /** 停止请求：DIR/stop.<pid>（只停这个进程）或 DIR/stop.all（修改时间晚于进程启动 → 停） */
    const val STOP_PREFIX = "stop."
    const val LOCK_NAME = "com.taocrypt.micmask.injector.lock"

    @Volatile private var lock: android.net.LocalServerSocket? = null
    val startWallMs = System.currentTimeMillis()

    private val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)

    /** 追加一行清理记录（带时间、本进程 pid）；文件超过 64 KB 时只保留后半 */
    fun record(line: String) {
        runCatching {
            val f = File(LOG)
            f.parentFile?.mkdirs()
            if (f.length() > 64 * 1024) runCatching { val t = f.readText(); f.writeText(t.substring(t.length / 2)) }
            f.appendText(synchronized(fmt) { fmt.format(java.util.Date()) } + " [pid ${Process.myPid()} uid ${Process.myUid()}] " + line + "\n")
        }
    }

    /** /proc 里所有名为 <pkg>:injector 的进程（不含自己） */
    fun scan(pkg: String): List<Int> {
        val me = Process.myPid()
        val name = "$pkg:injector"
        return (File("/proc").list() ?: emptyArray()).mapNotNull { it.toIntOrNull() }.filter { it != me }.filter { pid ->
            runCatching { File("/proc/$pid/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8) == name }.getOrDefault(false)
        }
    }

    /** /proc/<pid>/stat 第 22 列：进程启动时刻（开机后的时钟滴答），比较新旧用；读不到 = -1 */
    fun startTicks(pid: Int): Long = runCatching {
        val s = File("/proc/$pid/stat").readText()
        s.substring(s.lastIndexOf(')') + 2).split(' ')[19].toLong()
    }.getOrDefault(-1L)

    fun alive(pid: Int) = File("/proc/$pid").exists()

    /**
     * 单例：返回 true = 本进程继续当注入进程；false = 已有更新的注入进程，本进程应退出。
     * [log] 写服务日志（App 连上后经 TX_LOG_DUMP 搬走）。最多耗时约 4 s。
     */
    fun acquire(pkg: String, log: (Char, String) -> Unit): Boolean {
        val me = Process.myPid()
        val myStart = startTicks(me)
        val deadline = System.currentTimeMillis() + 4000
        var killedAny = false
        while (true) {
            val others = scan(pkg)
            val newer = others.filter { val t = startTicks(it); t > myStart || (t == myStart && it > me) }
            if (newer.isNotEmpty()) {
                log('W', "注入进程单例：已有更新的注入进程 $newer，本进程（pid=$me）让路退出")
                record("单例：已有更新的注入进程 $newer，本进程让路退出")
                return false
            }
            if (others.isNotEmpty()) {
                killedAny = true
                log('W', "注入进程单例：发现旧注入进程 $others，先发停止请求（等其注销注入并还原后自行退出）")
                for (p in others) runCatching { File(DIR, STOP_PREFIX + p).apply { parentFile?.mkdirs() }.writeText("singleton $me\n") }
                val t0 = System.currentTimeMillis()
                while (System.currentTimeMillis() - t0 < 2000 && others.any { alive(it) }) Thread.sleep(100)
                for (p in others) {
                    if (!alive(p)) {
                        log('I', "注入进程单例：旧注入进程 pid=$p 已自行退出（${System.currentTimeMillis() - t0}ms）")
                        record("单例：旧注入进程 pid=$p 收到停止请求后已退出")
                    } else {
                        val r = runCatching { android.system.Os.kill(p, android.system.OsConstants.SIGKILL); "已发送" }.getOrElse { "失败：${it.message}" }
                        log('W', "注入进程单例：旧注入进程 pid=$p 2 s 未退出，SIGKILL $r")
                        record("单例：旧注入进程 pid=$p 停止请求超时，SIGKILL $r")
                    }
                    runCatching { File(DIR, STOP_PREFIX + p).delete() }
                }
                Thread.sleep(150)
            }
            if (lock == null) lock = runCatching { android.net.LocalServerSocket(LOCK_NAME) }.getOrNull()
            if (lock != null && scan(pkg).isEmpty()) break
            if (System.currentTimeMillis() > deadline) {
                log('W', "注入进程单例：4 s 内没拿到锁 / 仍有其他注入进程 ${scan(pkg)}（可能身份不同杀不掉），继续启动")
                record("单例：4 s 内未能独占（剩余 ${scan(pkg)}），继续启动")
                break
            }
            Thread.sleep(200)
        }
        if (killedAny) log('I', "注入进程单例：本进程 pid=$me 已独占")
        return true
    }

    /** 看门狗轮询：有针对本进程或全部注入进程的停止请求 → 返回来源说明并删掉请求文件 */
    fun stopRequested(): String? {
        val me = Process.myPid()
        val mine = File(DIR, STOP_PREFIX + me)
        if (mine.exists()) {
            val who = runCatching { mine.readText().trim() }.getOrDefault("").ifEmpty { "App" }
            runCatching { mine.delete() }
            return "停止请求（$who）"
        }
        val all = File(DIR, STOP_PREFIX + "all")
        if (all.exists() && all.lastModified() >= startWallMs) return "停止全部注入进程的请求"
        return null
    }

    // ------------------------------------------------------------ callfail 诊断：注入进程崩溃 / 被杀后能留下线索

    /** 启动登记：DIR/inj.<pid>.start（内容 = 启动墙钟 ms）。自清理退出时删掉；下次启动发现「登记在、进程不在」= 上次异常结束 */
    private fun startMark(pid: Int) = File(DIR, "inj.$pid.start")
    /** 本进程 stdout/stderr（含原生库直接写 fd 2 的输出）落地文件 */
    fun stdioFile(pid: Int) = File(DIR, "stdio.$pid.log")
    /** 崩溃 / 异常结束记录（Java 未捕获异常 + 上次进程的 shell 侧 logcat 片段），App 连上 / 启动 / 导出日志时导入后删除 */
    fun crashFile(pid: Int) = File(DIR, "crash-$pid.txt")

    fun markStart() { runCatching { File(DIR).mkdirs(); startMark(Process.myPid()).writeText("$startWallMs\n") } }
    /**
     * 开始自清理：在登记里追加一行 exit（清理可能中途被系统结束而走不到 [markCleanExit]；清理记录文件又会被 App 导入后清空），
     * 下次启动看到这一行就知道它是自清理退出的，不报「异常结束」（ph-0616 误报）。
     */
    fun markExiting(why: String) { runCatching { val f = startMark(Process.myPid()); if (f.exists()) f.appendText("${GuardPostmortem.EXIT_TAG} ${System.currentTimeMillis()} ${why.replace('\n', ' ').take(120)}\n") } }
    /** 正常自清理退出：删登记和 stdio（没有异常，不必留） */
    fun markCleanExit() { runCatching { startMark(Process.myPid()).delete() }; runCatching { stdioFile(Process.myPid()).delete() } }

    /** 把 fd 1/2 重定向到 [stdioFile]（已经是普通文件时不动，如 ROOT 自启已写 shellmain.log）；返回说明（日志用） */
    fun redirectStdio(): String = runCatching {
        val cur = runCatching { android.system.Os.readlink("/proc/self/fd/2") }.getOrDefault("?")
        if (cur.startsWith("/data/")) return "保持 $cur"
        val f = stdioFile(Process.myPid()); f.parentFile?.mkdirs()
        val fd = android.system.Os.open(f.path, android.system.OsConstants.O_WRONLY or android.system.OsConstants.O_CREAT or android.system.OsConstants.O_APPEND, "644".toInt(8))
        android.system.Os.dup2(fd, 1); android.system.Os.dup2(fd, 2); android.system.Os.close(fd)
        System.setOut(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true))
        System.setErr(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.err), true))
        "原 $cur → ${f.path}"
    }.getOrElse { "失败：${it.javaClass.simpleName} ${it.message}" }

    /** Java 未捕获异常：追加到 [crashFile]（进程马上要死，App 之后导入） */
    fun writeJavaCrash(thread: String, stack: String) {
        runCatching {
            crashFile(Process.myPid()).appendText(synchronized(fmt) { fmt.format(java.util.Date()) } +
                " 注入进程 pid=${Process.myPid()} uid=${Process.myUid()} 未捕获异常（线程 $thread）：\n$stack\n")
        }
    }

    /**
     * 抓某个注入进程相关 logcat 的 shell 命令（注入进程 uid 2000 / App 经 Shizuku、su 都能跑；shell 有 READ_LOGS）。
     * 取 [sinceWallMs] 之后 main/system/crash/events 缓冲，按 pid 或关键词过滤：tombstone（DEBUG / crash_dump）、libc Fatal、
     * AndroidRuntime FATAL、lmkd 查杀、shell 域的 avc denied（有 pid 时只收这个 pid 的）、Shizuku 用户服务、kill 信号。[pid] ≤ 0 时只按关键词。
     */
    fun crashLogCmd(pid: Int, sinceWallMs: Long, maxLines: Int = 300): String {
        val t = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(sinceWallMs))
        // 按 pid 精确匹配（threadtime 的 pid 列 / 「pid N」「pid=N」/ am_kill 等事件的 pid 字段 / Killing N:），不再裸数字搜（ph-0616：撞上同号的 uid）
        val byPid = if (pid > 0) GuardPostmortem.pidRegex(pid) + "|" else ""
        // 有 pid 时 shell 域的 avc 拒绝只看这个 pid 的（pid 列已匹配）；别的 shell 进程的拒绝不收
        val re = byPid + "crash_dump|tombstone|DEBUG +:|libc +:.*(Fatal|abort|FORTIFY)|AndroidRuntime|FATAL EXCEPTION|lowmemorykiller|lmkd|killinfo|" +
            (if (pid > 0) "" else "avc: +denied.*u:r:(shell|su|magisk)|") + "ShizukuServer|UserService|micmask:injector|SIGKILL|SIGSEGV|SIGABRT|SIGBUS"
        // 注入进程探测 CPU 信息时每秒都有的 sysfs_rsc 拒绝（无害，ph-0616 crash 文件 300 行里 296 行是它）去掉，免得把有用的行挤出尾部
        return "logcat -d -b main,system,crash,events -v threadtime -T '$t' 2>&1 | grep -E '$re' | grep -v 'tcontext=u:object_r:sysfs_rsc:' | tail -n $maxLines"
    }

    private fun exec(cmd: String, timeoutMs: Long = 6000): String = runCatching {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val r = Thread { runCatching { p.inputStream.bufferedReader().use { br -> br.forEachLine { if (out.length < 96 * 1024) out.append(it).append('\n') } } } }
        r.start(); r.join(timeoutMs)
        if (r.isAlive) { p.destroy(); out.append("（超时 ${timeoutMs}ms，已截断）\n") }
        out.toString().trimEnd()
    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }

    /**
     * 注入进程启动时（后台线程）：找上一次没自清理就结束的注入进程（崩溃 / 被系统或用户 kill -9 / 被 Shizuku 杀），
     * 把它那段 shell 侧 logcat 与 stdout/stderr 尾部写进 [crashFile]，App 连上时导入自己的日志。返回找到的 pid。
     */
    fun capturePrevious(log: (Char, String) -> Unit): List<Int> {
        val me = Process.myPid()
        val found = ArrayList<Int>()
        val files = File(DIR).listFiles() ?: return found
        for (f in files) {
            val m = Regex("inj\\.(\\d+)\\.start").matchEntire(f.name) ?: continue
            val pid = m.groupValues[1].toInt()
            if (pid == me || alive(pid)) continue
            val markText = runCatching { f.readText() }.getOrDefault("")
            val started = markText.lineSequence().firstOrNull()?.trim()?.toLongOrNull() ?: f.lastModified()
            // 先查清理记录：已经开始自清理（登记里有 exit 行，或清理记录文件里有这个 pid 的「自清理并退出」）就不是异常结束，只是没走到删登记
            val cleanLog = runCatching { File(LOG).takeIf { it.exists() }?.readText() }.getOrNull().orEmpty()
            val self = GuardPostmortem.selfCleaned(markText, cleanLog, pid)
            if (self != null) {
                runCatching { f.delete() }; runCatching { stdioFile(pid).delete() }
                log('I', "上次注入进程 pid=$pid 已自清理退出（$self），只是清理没走完就结束、登记未删，不算异常结束，不抓 logcat")
                continue
            }
            val lc = exec(crashLogCmd(pid, started - 1000))
            val so = stdioFile(pid).takeIf { it.exists() }?.let { s -> runCatching { s.readLines().takeLast(80).joinToString("\n") }.getOrDefault("") }.orEmpty()
            val n = lc.lines().count { it.isNotBlank() }
            runCatching {
                crashFile(pid).appendText(buildString {
                    append(synchronized(fmt) { fmt.format(java.util.Date()) }).append(" 上次注入进程 pid=").append(pid)
                    append(" 启动于 ").append(synchronized(fmt) { fmt.format(java.util.Date(started)) })
                    append(" 没有经过自清理就结束（崩溃 / 被 kill -9 / 被系统查杀；由新注入进程 pid=").append(me).append(" 发现）\n")
                    append("--- shell 侧 logcat（pid 或关键词，").append(n).append(" 行）---\n").append(lc.ifBlank { "（无匹配，可能日志缓冲已滚动）" }).append('\n')
                    if (so.isNotBlank()) append("--- stdout/stderr 尾部 ---\n").append(so).append('\n')
                })
            }
            runCatching { f.delete() }; runCatching { stdioFile(pid).delete() }
            log('W', "上次注入进程 pid=$pid 异常结束（未自清理），已抓取 shell 侧 logcat $n 行 → ${crashFile(pid).name}（App 连上后导入日志）")
            record("发现上次注入进程 pid=$pid 异常结束，logcat $n 行已存 ${crashFile(pid).name}")
            found += pid
        }
        // 正常退出（没有登记）的旧 stdio 文件顺手删掉
        files.filter { it.name.startsWith("stdio.") }.forEach { s ->
            val pid = s.name.removePrefix("stdio.").removeSuffix(".log").toIntOrNull() ?: return@forEach
            if (pid != me && !alive(pid) && !startMark(pid).exists()) runCatching { s.delete() }
        }
        return found
    }

    /** App 主进程还在不在：/proc/<pid> 存在且进程名就是包名 */
    fun appAlive(pid: Int, pkg: String): Boolean = runCatching {
        File("/proc/$pid/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8) == pkg
    }.getOrDefault(false)

    /** App 进程被系统冻结（cgroup v2 freezer，缓存应用冻结）：true / false / null（读不到） */
    fun appFrozen(pid: Int, uid: Int): Boolean? = runCatching {
        val f = File("/sys/fs/cgroup/uid_$uid/pid_$pid/cgroup.freeze")
        if (!f.exists()) null else f.readText().trim() == "1"
    }.getOrNull()

    /**
     * round10 P0：多路径判断 App 是否被冻结，返回命中的依据（日志用），null = 没检测到 / 读不到。
     * 只作诊断和「空闲时不退出」依据；注入中是否撤注入只看 App 进程 / 令牌是否还在（vivo OriginOS 等自有冻结机制常常读不到）。
     *  1. cgroup v2：/sys/fs/cgroup/uid_x/pid_y/cgroup.freeze = 1，或按 /proc/pid/cgroup 的 0:: 路径找 cgroup.freeze / cgroup.events 的 frozen 1；
     *  2. cgroup v1 freezer：/proc/pid/cgroup 里 freezer 路径含 frozen，或 freezer.state = FROZEN；
     *  3. 主线程 /proc/pid/wchan 为 do_freezer_trap / __refrigerator / freezer 相关（推断，OEM 冻结也常落在这里）。
     */
    fun appFrozenWhy(pid: Int, uid: Int): String? {
        if (appFrozen(pid, uid) == true) return "cgroup.freeze=1"
        runCatching {
            for (line in File("/proc/$pid/cgroup").readLines()) {
                val parts = line.split(":", limit = 3)
                if (parts.size < 3) continue
                val ctl = parts[1]; val path = parts[2]
                if (ctl.isEmpty()) {
                    val d = File("/sys/fs/cgroup$path")
                    if (runCatching { File(d, "cgroup.freeze").readText().trim() == "1" }.getOrDefault(false)) return "cgroup v2 $path freeze=1"
                    if (runCatching { File(d, "cgroup.events").readLines().any { it.trim() == "frozen 1" } }.getOrDefault(false)) return "cgroup v2 $path frozen"
                } else if (ctl.split(",").contains("freezer")) {
                    if (path.contains("frozen", ignoreCase = true)) return "freezer v1 $path"
                    val st = runCatching { File("/sys/fs/cgroup/freezer$path/freezer.state").readText().trim() }.getOrNull()
                    if (st == "FROZEN" || st == "FREEZING") return "freezer v1 $path $st"
                }
            }
        }
        runCatching {
            val w = File("/proc/$pid/wchan").readText().trim()
            if (w.contains("freezer", true) || w.contains("refrigerator", true) || w.contains("frozen", true)) return "wchan=$w"
        }
        return null
    }
}

/**
 * 注入进程死后诊断的纯逻辑（无 Android 依赖，单测用）：判断上一个注入进程是不是自清理退出的、logcat 按 pid 精确匹配的正则。
 */
object GuardPostmortem {
    const val EXIT_TAG = "exit"

    /**
     * 上一个注入进程 [pid] 是否已经开始自清理：登记文件 [markText] 里有 exit 行（新版 guardExit 写），或清理记录 [cleanLog] 里有
     * 「[pid N uid …] 自清理并退出」（旧版也有，但 App 导入后会清空）。是 → 返回说明；否 → null（按异常结束处理）。
     */
    fun selfCleaned(markText: String, cleanLog: String, pid: Int): String? {
        markText.lineSequence().firstOrNull { it.startsWith("$EXIT_TAG ") }?.let { l ->
            val why = l.removePrefix("$EXIT_TAG ").substringAfter(' ', "").trim()
            return "登记里有自清理开始记录" + if (why.isNotEmpty()) "：$why" else ""
        }
        val tag = "[pid $pid "
        cleanLog.lineSequence().lastOrNull { it.contains(tag) && it.contains("自清理并退出") }?.let { l ->
            return "清理记录：" + l.substringAfter("] ", l).trim().take(120)
        }
        return null
    }

    /**
     * logcat（-v threadtime）里属于 [pid] 的行：pid 列、「pid N」「pid=N」「pid: N」、am_kill / am_proc_died / am_proc_start 事件的 pid 字段、
     * ActivityManager 的「Killing N:」。grep -E 与 Java 正则都能用（只用两者共有的语法）。
     */
    fun pidRegex(pid: Int): String =
        "^[0-9-]+ [0-9:.]+ +$pid +[0-9]+ |[^0-9A-Za-z_]pid[ =:]+$pid([^0-9]|\$)|am_(kill|proc_died|proc_start) *: \\[[0-9]+,$pid,|Killing $pid:"
}
