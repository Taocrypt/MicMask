package com.taocrypt.micmask.inject

/**
 * r303 方案二：推理进程（注入进程，shell uid 2000）的 cgroup / 可用核。纯逻辑，不碰 Android、不调 tr()，JVM 单测。
 *
 * - P0 诊断：解析 /proc/self/cgroup、Cpus_allowed_list，判定「核心受限」（允许核里一个大核都没有，或比全部核少一半以上）；
 *   与现有「被限频」（大核频率被压，SlowAppTracker）分开报。
 * - P1（ROOT 模式）：注入进程拉起时由 root 外层 sh 先把自己写进 top-app 组，再 exec 降权（su 2000）。脚本由 [rootLaunch] 生成。
 *   Magisk 的 su 由 magiskd 代为 fork，降权后的进程不一定继承外层 sh 的组，所以脚本另起一个后台核对：等注入进程出现，
 *   不在 top-app 就再写一次它的 pid（cgroup.procs 整组；只有 tasks 时逐线程写）。
 * - 被挪回：注入进程每 5 s 读自己的 cpuset，变了记日志、经状态字段 cgmv= 告诉 App；App 有 su 时用 [rewriteCmd] 重写（[Budget]：每分钟最多 3 次）。
 */
object CpuGroup {
    /** 前台组（AOSP 的 top-app；OPLUS 的 top-app/main 选父组 top-app） */
    const val TOP = "top-app"
    /** r303b 第 4 项：拉起脚本记原组的文件名（在注入目录 /data/local/tmp/micmask-models 下） */
    const val ORIG_FILE = "cg_orig.txt"

    /** /proc/<pid>/cgroup：v1 行「N:控制器:路径」，v2 行「0::路径」（键为空串）。返回 控制器 → 路径 */
    fun parseCgroup(text: String?): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        text?.lineSequence()?.forEach { l ->
            val a = l.trim().split(':', limit = 3)
            if (a.size < 3) return@forEach
            if (a[1].isEmpty()) m[""] = a[2] else a[1].split(',').forEach { c -> m[c] = a[2] }
        }
        return m
    }

    /** 「cpuset=/top-app cpu=/foreground」这样的一段；v2 另记 v2=路径 */
    fun cgroupBrief(text: String?): String {
        val m = parseCgroup(text)
        val parts = listOfNotNull(m["cpuset"]?.let { "cpuset=$it" }, m["cpu"]?.let { "cpu=$it" }, m[""]?.let { "v2=$it" })
        return if (parts.isEmpty()) "cgroup=?" else parts.joinToString(" ")
    }

    /** 「0-3,6」→ {0,1,2,3,6}；读不到 null */
    fun parseCpus(s: String?): Set<Int>? {
        val t = s?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val r = sortedSetOf<Int>()
        for (p in t.split(',')) {
            val q = p.trim(); if (q.isEmpty()) continue
            val ab = q.split('-')
            val a = ab[0].toIntOrNull() ?: return null
            val b = if (ab.size > 1) ab[1].toIntOrNull() ?: return null else a
            if (b < a || b - a > 1024) return null
            for (i in a..b) r += i
        }
        return r
    }

    /** /proc/self/status 里的 Cpus_allowed_list */
    fun allowedFromStatus(status: String?): Set<Int>? =
        parseCpus(status?.lineSequence()?.firstOrNull { it.startsWith("Cpus_allowed_list:") }?.substringAfter(':'))

    /** /proc/<pid>/task/<tid>/stat 第 39 项（最近一次在哪个核上跑），读不到 -1 */
    fun lastCpu(stat: String?): Int = runCatching {
        val s = stat!!
        s.substring(s.lastIndexOf(')') + 2).split(' ')[36].toInt()
    }.getOrDefault(-1)

    enum class Limit { OK, NO_BIG, HALF }

    /**
     * 核心受限：允许核里一个大核都没有（[big] 为硬件大核，空 = 分不出大小核，不按这条判），或允许核比 [refCount] 少一半以上
     * （[refCount] = 测速 / 拉起时的核数；没有记录时用全部在线核数）
     */
    fun limit(allowed: Set<Int>?, big: Collection<Int>, refCount: Int): Limit = when {
        allowed == null || allowed.isEmpty() -> Limit.OK
        big.isNotEmpty() && allowed.none { it in big } -> Limit.NO_BIG
        refCount > 0 && allowed.size * 2 < refCount -> Limit.HALF
        else -> Limit.OK
    }

    fun limitLabel(l: Limit): String = when (l) {
        Limit.OK -> "否"
        Limit.NO_BIG -> "是（允许核里没有大核）"
        Limit.HALF -> "是（允许核比测速时少一半以上）"
    }

    /** r303b 第 5 项：「少一半以上」的参照核数：测速配置记录的测速时允许核数，旧配置没有（null / 0）→ 全部核数 */
    fun refCount(calCpus: Int?, all: Int): Int = calCpus?.takeIf { it > 0 } ?: all

    /**
     * 测速配置的线程数在允许核少一半以上时按允许核截断：并行时两段合计不超过允许核数（各至少 1），串行时每段不超过允许核数。
     * 不需要截断返回 null
     */
    fun truncThreads(feat: Int, syn: Int, serial: Boolean, allowed: Int, refCount: Int): Pair<Int, Int>? {
        if (allowed <= 0 || refCount <= 0 || allowed * 2 >= refCount) return null
        if (serial) {
            val f = minOf(feat, allowed); val s = minOf(syn, allowed)
            return if (f == feat && s == syn) null else f to s
        }
        if (feat + syn <= allowed) return null
        if (allowed <= 1) return 1 to 1
        // 按原比例分，合计 = allowed，各至少 1
        var f = maxOf(1, Math.round(allowed.toDouble() * feat / (feat + syn)).toInt())
        if (f >= allowed) f = allowed - 1
        return f to (allowed - f)
    }

    /**
     * r303b 第 3 项：脚本共用的 sh 函数（POSIX sh / toybox，不用 tr / grep）。模板里 § 代表 $（免得 Kotlin 字符串模板转义）。
     * - mm_exp「0-3,6」→「0 1 2 3 6 」；
     * - mm_cpus PID：该进程所在 cpuset 组的 cpus（/dev/cpuset/<组>/effective_cpus → cpus → cpuset.effective_cpus → cpuset.cpus），都读不到用 /proc/PID/status 的 Cpus_allowed_list；
     * - mm_cov 列表：是否包含全部大核 MM_BIG（App 侧按 cpufreq 最高频那档算好传进来，[CpuPin.legacyBigCoresHw]）；分不出大核时要求包含 /sys/devices/system/cpu/possible 的全部核；还是空 → 按「不含」（照旧进组）。
     */
    fun shFuncs(big: Collection<Int>): String {
        val b = big.filter { it in 0..1023 }.sorted().distinct().joinToString(" ")
        return """
            |MM_BIG="$b"
            |mm_exp() {
            |  o=§IFS; IFS=,
            |  for s in §1; do
            |    case "§s" in
            |      *-*) i=§{s%-*}; j=§{s#*-}; while [ "§i" -le "§j" ] 2>/dev/null; do printf '%s ' "§i"; i=§((i+1)); done ;;
            |      '') ;;
            |      *) printf '%s ' "§s" ;;
            |    esac
            |  done
            |  IFS=§o
            |}
            |[ -z "§MM_BIG" ] && MM_BIG=§(mm_exp "§(cat /sys/devices/system/cpu/possible 2>/dev/null)")
            |mm_cpus() {
            |  g=§(cat /proc/§1/cpuset 2>/dev/null)
            |  if [ -n "§g" ]; then
            |    d=/dev/cpuset§{g%/}
            |    for f in effective_cpus cpus cpuset.effective_cpus cpuset.cpus; do
            |      [ -r "§d/§f" ] || continue
            |      v=§(cat "§d/§f" 2>/dev/null)
            |      [ -n "§v" ] && { echo "§v"; return 0; }
            |    done
            |  fi
            |  while IFS=: read -r k v; do [ "§k" = Cpus_allowed_list ] && { echo §v; return 0; }; done 2>/dev/null < /proc/§1/status
            |  return 1
            |}
            |mm_cov() {
            |  [ -n "§MM_BIG" ] || return 1
            |  have=" §(mm_exp "§1") "
            |  for x in §MM_BIG; do case "§have" in *" §x "*) ;; *) return 1 ;; esac; done
            |  return 0
            |}
            |""".trimMargin().replace('§', '$')
    }

    /**
     * ROOT 拉起脚本（交给 root 外层 `sh -c`）。[enabled]=false 时就是原来的 `exec su 2000 -c 'sh <startSh>'`。
     * [proc] = 注入进程名（app_process --nice-name），核对时用 pidof 找。
     * r303b 第 3 项（按需进组）：外层 sh 先读自己当前 cpuset 的 cpus，已包含全部大核（[big]）就不写组，只 echo「已含大核，不进组」；
     * 否则照旧写进 top-app。后台核对同理：注入进程已在 top-app = 已继承；所在组已含大核 = 不进组；否则补写。
     */
    fun rootLaunch(startSh: String, proc: String, enabled: Boolean, big: Collection<Int> = emptyList(), origFile: String? = null): String {
        require(startSh.matches(Regex("[A-Za-z0-9_./-]+")) && proc.matches(Regex("[A-Za-z0-9_.:]+")))
        require(origFile == null || origFile.matches(Regex("[A-Za-z0-9_./-]+")))
        val drop = "exec su 2000 -c 'sh $startSh'"
        // r303b 第 4 项：进组前记下原组（温控退出时 App 用 su 写回），root 写、0644，注入进程（shell）只读
        val rec = if (origFile == null) "mm_rec() { :; }" else
            "mm_rec() { printf 'wrote=%s\\ncpuset=%s\\ncpu=%s\\n' \"\$1\" \"\$2\" \"\$3\" > $origFile 2>/dev/null && chmod 644 $origFile 2>/dev/null; }"
        if (!enabled) return "echo \"MicMask 进组：未启用（非 ROOT 模式，或设置「ROOT：推理进程前台优先级」已关）\"\n" +
            (if (origFile != null) "rm -f $origFile\n" else "") + "$drop\n"
        return shFuncs(big) + "\n" + rec + """
            |mm_put() {
            |  n=§1; t=§2; shift 2
            |  for f in "§@"; do
            |    [ -e "§f" ] || continue
            |    case "§f" in
            |      */tasks) ok=1; for x in /proc/§t/task/*; do echo §{x##*/} > "§f" 2>/dev/null || ok=0; done ;;
            |      *) echo §t > "§f" 2>/dev/null && ok=1 || ok=0 ;;
            |    esac
            |    if [ §ok = 1 ]; then r="§r §n=§{f#/dev/}"; return 0; fi
            |  done
            |  r="§r §n=失败"; return 1
            |}
            |mm_all() {
            |  r=""
            |  mm_put cpuset §1 /dev/cpuset/$TOP/cgroup.procs /dev/cpuset/$TOP/tasks
            |  mm_put cpuctl §1 /dev/cpuctl/$TOP/cgroup.procs /dev/cpuctl/$TOP/tasks
            |  [ -e /dev/stune/$TOP/tasks ] && mm_put stune §1 /dev/stune/$TOP/tasks
            |}
            |mm_ok() { case "§r" in *"cpuset=失败"*) echo 0 ;; *) echo 1 ;; esac; }
            |mm_cg() { v=""; while IFS=: read -r a b c; do [ "§b" = "§2" ] && v=§c; done 2>/dev/null < /proc/§1/cgroup; echo "§v"; }
            |p=§§
            |c=§(mm_cpus §p)
            |ocs=§(cat /proc/§p/cpuset 2>/dev/null); ocpu=§(mm_cg §p cpu)
            |if [ -n "§c" ] && mm_cov "§c"; then
            |  echo "MicMask 进组：外层 cpuset=§ocs cpus=§c 已含大核（§MM_BIG），不进组"
            |  mm_rec 0 "§ocs" "§ocpu"
            |else
            |  mm_all §p
            |  mm_rec "§(mm_ok)" "§ocs" "§ocpu"
            |  echo "MicMask 进组（root 外层 pid=§p，原 cpus=§{c:-?} 缺大核 §MM_BIG）：§r；cpuset=§(cat /proc/§p/cpuset 2>/dev/null)"
            |fi
            |(
            |  i=0; ip=""
            |  while [ §i -lt 40 ]; do
            |    sleep 0.25
            |    ip=§(pidof $proc 2>/dev/null | cut -d' ' -f1)
            |    [ -n "§ip" ] && break
            |    i=§((i+1))
            |  done
            |  if [ -z "§ip" ]; then echo "MicMask 进组核对：10 s 内没找到注入进程 $proc"; exit 0; fi
            |  cs=§(cat /proc/§ip/cpuset 2>/dev/null); ic=§(mm_cpus §ip)
            |  case "§cs" in
            |    /$TOP|/$TOP/*) echo "MicMask 进组核对：注入进程 pid=§ip cpuset=§cs（已继承）" ;;
            |    *)
            |      if [ -n "§ic" ] && mm_cov "§ic"; then echo "MicMask 进组核对：注入进程 pid=§ip cpuset=§cs cpus=§ic 已含大核，不进组"
            |      else icpu=§(mm_cg §ip cpu); mm_all §ip; mm_rec "§(mm_ok)" "§cs" "§icpu"; echo "MicMask 进组补写（注入进程 pid=§ip 原 cpuset=§cs cpus=§{ic:-?} 缺大核，su 未继承外层组）：§r → cpuset=§(cat /proc/§ip/cpuset 2>/dev/null)"
            |      fi ;;
            |  esac
            |) &
            |$drop
            |""".trimMargin().replace('§', '$')
    }

    /**
     * App 侧 su 重写：把注入进程 [pid] 放回 top-app（cpuset / cpuctl / stune），回显结果。
     * r303b 第 3 项：只有新组缺大核才写回；新组 cpus 已含全部大核（[big]）→ 只 echo「已含大核，不写回」
     */
    fun rewriteCmd(pid: Int, big: Collection<Int> = emptyList()): String {
        require(pid > 1)
        val put = "r=\"\"; " +
            "for f in /dev/cpuset/$TOP/cgroup.procs /dev/cpuset/$TOP/tasks; do [ -e \$f ] && echo $pid > \$f 2>/dev/null && { r=\"\$r cpuset=ok\"; break; }; done; " +
            "for f in /dev/cpuctl/$TOP/cgroup.procs /dev/cpuctl/$TOP/tasks; do [ -e \$f ] && echo $pid > \$f 2>/dev/null && { r=\"\$r cpuctl=ok\"; break; }; done; " +
            "[ -e /dev/stune/$TOP/tasks ] && for t in /proc/$pid/task/*; do echo \${t##*/} > /dev/stune/$TOP/tasks 2>/dev/null; done; " +
            "echo \"\$r cpuset=\$(cat /proc/$pid/cpuset 2>/dev/null)\""
        return shFuncs(big) + "\nc=\$(mm_cpus $pid)\n" +
            "if [ -n \"\$c\" ] && mm_cov \"\$c\"; then echo \"已含大核（cpuset=\$(cat /proc/$pid/cpuset 2>/dev/null) cpus=\$c），不写回\"\n" +
            "else $put\nfi\n"
    }

    /** r303b 第 4 项：拉起脚本记下的原组（文件 wrote= / cpuset= / cpu=）。[wrote] = 是我们写进 top-app 的 */
    data class Orig(val wrote: Boolean, val cpuset: String?, val cpu: String?)
    /** cgroup 组路径：以 / 开头，只含字母数字 _ . - /，不含「..」 */
    fun okPath(p: String?): Boolean = p != null && p.matches(Regex("/[A-Za-z0-9_./-]*")) && !p.contains("..")
    fun parseOrig(text: String?): Orig? {
        val kv = text?.lineSequence()?.mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() } }?.toMap() ?: return null
        val w = kv["wrote"] ?: return null
        return Orig(w == "1", kv["cpuset"]?.takeIf { okPath(it) }, kv["cpu"]?.takeIf { okPath(it) })
    }

    /**
     * r303b 第 4 项：温控退出——App 侧 su 把注入进程 [pid] 写回进组前的原组（cpuset / cpuctl；stune 写回根组）。
     * 原组路径不合法 / 缺 → 该项跳过（cpuset 缺时回 /，即根组）
     */
    fun exitCmd(pid: Int, o: Orig): String {
        require(pid > 1)
        val cs = o.cpuset?.takeIf { okPath(it) } ?: "/"
        val cpu = o.cpu?.takeIf { okPath(it) }
        fun dir(root: String, g: String) = root + g.trimEnd('/')
        val d1 = dir("/dev/cpuset", cs)
        var c = "r=\"\"; for f in $d1/cgroup.procs $d1/tasks; do [ -e \$f ] && echo $pid > \$f 2>/dev/null && { r=\"\$r cpuset=${cs}\"; break; }; done; "
        if (cpu != null) { val d2 = dir("/dev/cpuctl", cpu); c += "for f in $d2/cgroup.procs $d2/tasks; do [ -e \$f ] && echo $pid > \$f 2>/dev/null && { r=\"\$r cpuctl=${cpu}\"; break; }; done; " }
        c += "[ -e /dev/stune/$TOP/tasks ] && for t in /proc/$pid/task/*; do echo \${t##*/} > /dev/stune/tasks 2>/dev/null; done; "
        return c + "echo \"\$r → cpuset=\$(cat /proc/$pid/cpuset 2>/dev/null)\""
    }

    /**
     * r303b 第 4 项：温控保护。注入进程每 5 s 调一次 [onTick]：
     * - 热：温控状态 ≥ SEVERE（3）；拿不到状态（-1）时用 cpu / soc 最高温度 ≥ [HOT_C] 作备选；
     * - 本进程是我们写进 top-app 的（[ourTop]）且热 → [Act.EXIT]（App 用 su 写回原组）；
     * - 退出后：状态 < MODERATE（2）（备选：温度 < [COOL_C]）持续 [HOLD_MS] → [Act.BACK]（允许回 top-app）；中途再热清零重计。
     */
    class Thermal(private val holdMs: Long = HOLD_MS) {
        enum class Act { NONE, EXIT, BACK }
        companion object {
            const val SEVERE = 3; const val MODERATE = 2
            const val HOT_C = 48f; const val COOL_C = 45f
            const val HOLD_MS = 60_000L
        }
        @Volatile var out = false; private set
        private var coolSince = -1L
        fun hot(status: Int, tempC: Float?): Boolean = if (status >= 0) status >= SEVERE else tempC != null && tempC >= HOT_C
        fun cool(status: Int, tempC: Float?): Boolean = if (status >= 0) status < MODERATE else tempC != null && tempC < COOL_C
        fun onTick(nowMs: Long, status: Int, tempC: Float?, ourTop: Boolean): Act {
            if (!out) {
                if (ourTop && hot(status, tempC)) { out = true; coolSince = -1L; return Act.EXIT }
                return Act.NONE
            }
            if (!cool(status, tempC)) { coolSince = -1L; return Act.NONE }
            if (coolSince < 0) coolSince = nowMs
            if (nowMs - coolSince >= holdMs) { out = false; coolSince = -1L; return Act.BACK }
            return Act.NONE
        }
        fun reset() { out = false; coolSince = -1L }
    }

    /** 状态字段 cgth=「序号:动作:pid:原 cpuset:原 cpu」（动作 1 = 温控退出写回原组，2 = 降温允许回 top-app；0 = 无） */
    fun thermalField(seq: Int, act: Int, pid: Int, o: Orig?): String = "$seq:$act:$pid:${o?.cpuset ?: ""}:${o?.cpu ?: ""}"
    data class ThermalReq(val seq: Int, val act: Int, val pid: Int, val orig: Orig)
    fun parseThermal(v: String?): ThermalReq? {
        val a = v?.split(':', limit = 5) ?: return null
        if (a.size < 5) return null
        val seq = a[0].toIntOrNull() ?: return null; val act = a[1].toIntOrNull() ?: return null; val pid = a[2].toIntOrNull() ?: return null
        return ThermalReq(seq, act, pid, Orig(true, a[3].takeIf { okPath(it) }, a[4].takeIf { okPath(it) }))
    }

    /** cpuset 路径算不算在前台组（top-app 或其子组） */
    fun inTop(path: String?): Boolean = path != null && (path == "/$TOP" || path.startsWith("/$TOP/"))

    /** 每分钟最多 [max] 次（滑动窗口） */
    class Budget(private val max: Int = 3, private val windowMs: Long = 60_000L) {
        private val at = ArrayDeque<Long>()
        fun take(nowMs: Long): Boolean {
            while (at.isNotEmpty() && nowMs - at.first() >= windowMs) at.removeFirst()
            if (at.size >= max) return false
            at.addLast(nowMs); return true
        }
    }

    /**
     * 状态字段 cgmv=「次数:pid:当前 cpuset」（注入侧每 5 s 查到自己的 cpuset 变了就加一次）；
     * 不含 ':' 以外的分隔符，路径里的 '|' 换成 '/'
     */
    fun moveField(moves: Int, pid: Int, path: String?): String = "$moves:$pid:${(path ?: "?").replace('|', '/')}"

    data class Move(val moves: Int, val pid: Int, val path: String)
    fun parseMove(v: String?): Move? {
        val a = v?.split(':', limit = 3) ?: return null
        if (a.size < 3) return null
        val n = a[0].toIntOrNull() ?: return null; val p = a[1].toIntOrNull() ?: return null
        return Move(n, p, a[2])
    }

    /** 状态字段 cpulim=「0/1/2:允许核数:全部核数」（0 = 不受限，1 = 没有大核，2 = 少一半以上） */
    fun limitField(l: Limit, allowed: Int, total: Int): String = "${l.ordinal}:$allowed:$total"
    data class LimitInfo(val limit: Limit, val allowed: Int, val total: Int)
    fun parseLimit(v: String?): LimitInfo? {
        val a = v?.split(':') ?: return null
        if (a.size < 3) return null
        val o = a[0].toIntOrNull()?.takeIf { it in Limit.values().indices } ?: return null
        return LimitInfo(Limit.values()[o], a[1].toIntOrNull() ?: return null, a[2].toIntOrNull() ?: return null)
    }
}
