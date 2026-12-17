package com.taocrypt.micmask.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.taocrypt.micmask.link.MmLink
import com.taocrypt.micmask.link.MmVcStat

/*
 * 12-09 电脑端优化第二批（未真机）：
 *  - FwCheck（A6）：防火墙入站规则与网络类别（公用 / 专用）实际检测，给一键处理（管理员）与指引；
 *  - LatencyAdvice（E2）：「延迟太高？」自检，按当前会话的缓冲 / 抖动 / 丢包 / RTT / 传输方式 / 延迟模式给出建议；
 *  - VcInfo（B5）：请手机代为变声时手机节点状态（MmVcStat，共享协议已有，不改协议）的显示等级；
 *  - ConnCheck（A8）：「检查连接」一键自检，结果写日志、导出日志时附带。
 * 纯函数（parse / assess / advise / level）不调 tr()，自测覆盖；界面文字在 UiExtra.kt 里按代码翻译。
 */

private val isWinOs = System.getProperty("os.name").startsWith("Windows")

// ================================================================ A6：防火墙 / 网络类别

object FwCheck {
    data class Net(val alias: String, val category: String)
    data class Rule(val enabled: Boolean, val action: String, val profiles: String)
    data class Result(val nets: List<Net>, val fwOn: Map<String, Boolean>, val rules: List<Rule>, val rulesKnown: Boolean, val error: String = "",
                      /** 12-17：按显示名（含 MicMask）兜底查到的入站规则与它们存的 Program 原文（只记日志，不参与判断） */
                      val named: List<Pair<Rule, String>> = emptyList(),
                      /** 12-17：按 Program 匹配到的规则存的 Program 原文（看路径存储形式：环境变量 / 大小写 / 短路径） */
                      val progs: List<String> = emptyList())

    /** 问题代码：block = 有阻止 MicMask 的入站规则；noallow = 当前网络的类别没有放行规则；public = 当前网络是「公用」 */
    data class Issue(val code: String, val nets: List<String> = emptyList())

    /**
     * PowerShell 里判断规则的 Program 是不是 [exe]（12-17）：先展开环境变量（Windows 弹窗建的规则常存成 %ProgramFiles%\…）再不分大小写比较；
     * 还不等时按 8.3 短路径 / 长路径各取一次全名再比（Get-Item 取不到就算不等）
     */
    private const val MATCH_FN = "function MmMatch(\$p) { if (-not \$p) { return \$false }; \$x = [Environment]::ExpandEnvironmentVariables(\$p); if (\$x -ieq \$exe) { return \$true }; " +
        "if ((\$x -notlike '*~*') -and (\$exe -notlike '*~*')) { return \$false }; " +
        "try { return ((Get-Item -LiteralPath \$x -ErrorAction Stop).FullName -ieq (Get-Item -LiteralPath \$exe -ErrorAction Stop).FullName) } catch { return \$false } }"

    /** 检测脚本（PowerShell 5，输出制表符分隔的行，表头随系统语言变也不影响） */
    fun script(exe: String?): String = buildString {
        appendLine("\$ErrorActionPreference = 'SilentlyContinue'")
        appendLine("Get-NetConnectionProfile | ForEach-Object { \"NET`t\$(\$_.InterfaceAlias)`t\$(\$_.NetworkCategory)\" }")
        appendLine("Get-NetFirewallProfile | ForEach-Object { \"FW`t\$(\$_.Name)`t\$(\$_.Enabled)\" }")
        if (exe != null) {
            appendLine("\$exe = '${exe.replace("'", "''")}'")
            appendLine(MATCH_FN)
            // 按 Program 匹配（展开环境变量 / 大小写 / 短路径）；第 5 列是规则里存的 Program 原文
            appendLine("Get-NetFirewallApplicationFilter | Where-Object { MmMatch \$_.Program } | ForEach-Object { \$pg = \$_.Program; \$_ | Get-NetFirewallRule | Where-Object { \"\$(\$_.Direction)\" -eq 'Inbound' } | ForEach-Object { \"RULE`t\$(\$_.Enabled)`t\$(\$_.Action)`t\$(\$_.Profile)`t\$pg\" } }")
            appendLine("'RULES-DONE'")
            // 兜底：按显示名找（不管 Program），日志里分别列出，看 Program 存的形式和 MicMask.exe 实际路径哪里不一样
            appendLine("Get-NetFirewallRule -DisplayName '*MicMask*' | ForEach-Object { \$af = \$_ | Get-NetFirewallApplicationFilter; \"NAMED`t\$(\$_.Enabled)`t\$(\$_.Action)`t\$(\$_.Profile)`t\$(\$_.Direction)`t\$(\$af.Program)\" }")
        }
    }

    /** 解析脚本输出（纯函数）。NetworkCategory 可能输出成数字（0 公用 / 1 专用 / 2 域） */
    fun parse(out: String): Result {
        val nets = ArrayList<Net>(); val fw = LinkedHashMap<String, Boolean>(); val rules = ArrayList<Rule>()
        val named = ArrayList<Pair<Rule, String>>(); val progs = LinkedHashSet<String>()
        var known = false
        for (raw in out.lines()) {
            val p = raw.trim().split('\t')
            when (p[0]) {
                "NET" -> if (p.size >= 3) nets += Net(p[1], when (p[2].trim()) { "0" -> "Public"; "1" -> "Private"; "2" -> "DomainAuthenticated"; else -> p[2].trim() })
                "FW" -> if (p.size >= 3) fw[p[1].trim()] = p[2].trim().equals("True", true) || p[2].trim() == "1"
                "RULE" -> if (p.size >= 4) { rules += Rule(p[1].trim().equals("True", true) || p[1].trim() == "1", p[2].trim(), p[3].trim()); if (p.size >= 5 && p[4].isNotBlank()) progs += p[4].trim() }
                "RULES-DONE" -> known = true
                // 12-17：按显示名兜底（只要入站）：NAMED 启用 动作 配置文件 方向 Program
                "NAMED" -> if (p.size >= 5 && p[4].trim().let { it == "Inbound" || it == "1" })
                    named += Rule(p[1].trim().equals("True", true) || p[1].trim() == "1", p[2].trim(), p[3].trim()) to (p.getOrNull(5)?.trim() ?: "")
            }
        }
        return Result(nets, fw, rules, known, named = named, progs = progs.toList())
    }

    /** 网络类别 → 防火墙配置文件名（纯函数） */
    fun profileOf(category: String) = when {
        category.startsWith("Domain", true) -> "Domain"
        category.equals("Private", true) -> "Private"
        else -> "Public"
    }

    private fun covers(profiles: String, prof: String) = profiles.equals("Any", true) || profiles.split(',').any { it.trim().equals(prof, true) }

    /** 评估（纯函数）：只看「防火墙开着」的配置文件；规则不可知（非安装版）时不报规则问题 */
    fun assess(r: Result): List<Issue> {
        val out = ArrayList<Issue>()
        val active = r.nets.map { it to profileOf(it.category) }.filter { (_, prof) -> r.fwOn[prof] != false }
        if (active.isEmpty()) return out
        if (r.rulesKnown) {
            val blocked = active.filter { (_, prof) -> r.rules.any { it.enabled && it.action.equals("Block", true) && covers(it.profiles, prof) } }
            if (blocked.isNotEmpty()) out += Issue("block", blocked.map { it.first.alias })
            val noAllow = active.filter { (_, prof) -> r.rules.none { it.enabled && it.action.equals("Allow", true) && covers(it.profiles, prof) } }
            if (noAllow.isNotEmpty()) out += Issue("noallow", noAllow.map { it.first.alias })
        }
        val pub = active.filter { it.second == "Public" }
        if (pub.isNotEmpty()) out += Issue("public", pub.map { it.first.alias })
        return out
    }

    /** 跑一次检测（后台线程；PowerShell 枚举规则可能要几秒，最多等 25 秒） */
    fun run(): Result {
        if (!isWinOs) return Result(emptyList(), emptyMap(), emptyList(), false, "not Windows")
        val exe = AutoStart.exe
        val enc = java.util.Base64.getEncoder().encodeToString(script(exe).toByteArray(Charsets.UTF_16LE))
        val sys = System.getenv("SystemRoot") ?: "C:\\Windows"
        val (c, o) = runCatching { execCapture(listOf("$sys\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-EncodedCommand", enc), 25, Charsets.UTF_8) }
            .getOrElse { return Result(emptyList(), emptyMap(), emptyList(), false, it.message ?: "powershell") }
        val r = parse(o)
        DeskLog.i("网络", "防火墙检测（退出码 $c）：网络 ${r.nets.joinToString { "${it.alias}=${it.category}" }.ifEmpty { "无" }}；防火墙 ${r.fwOn}；" +
            (if (r.rulesKnown) "MicMask 入站规则（按程序路径 ${exe ?: "?"} 匹配）${r.rules.joinToString { "${if (it.enabled) "启用" else "停用"} ${it.action} ${it.profiles}" }.ifEmpty { "无" }}" +
                (if (r.progs.isNotEmpty()) "（规则里存的路径 ${r.progs.joinToString(" | ")}）" else "") +
                "；按显示名 *MicMask* 兜底查到的入站规则 ${r.named.joinToString { (x, pg) -> "${if (x.enabled) "启用" else "停用"} ${x.action} ${x.profiles} 路径「${pg.ifEmpty { "任意" }}」" }.ifEmpty { "无" }}"
            else "入站规则未查（非安装版或超时）") +
            "；问题 ${assess(r).joinToString { it.code + it.nets }.ifEmpty { "无" }}")
        return if (c < 0 && r.nets.isEmpty()) r.copy(error = "timeout") else r
    }

    /**
     * 一键处理（弹 UAC）：删掉阻止 MicMask 的入站规则，为当前网络的类别加放行规则（TCP + UDP，只限 MicMask.exe）。
     * 12-17（用户实测：退出码 0 但复查一直「入站规则 无」）：以前 ErrorActionPreference = SilentlyContinue，失败看不见。
     * 现在 Stop + 每步 try/catch，每步结果写到 [logPath]（%TEMP%\micmask-fw-<时间>.txt，制表符分隔）：
     *   START 时间 用户 是否管理员 / EXE 路径 是否存在 / BLOCK 删掉的阻止规则数（或 BLOCK-ERR 原因）/ NEW 协议 ok 规则名（或 fail 原因）/
     *   VERIFY 按程序路径查到的规则数 Program 原文 / NAMED 按显示名查到的数 / END。外层等结束后读回写进日志。
     */
    fun fixScript(exe: String, profiles: List<String>, logPath: String): String {
        val prof = profiles.distinct().ifEmpty { listOf("Private") }.joinToString(",")
        return """
§ErrorActionPreference = 'Stop'
§log = '{{LOG}}'
function W(§s) { try { Add-Content -LiteralPath §log -Value §s -Encoding UTF8 } catch { } }
§admin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
W "START`t§(Get-Date -Format o)`t§env:USERNAME`tadmin=§admin"
§exe = '{{EXE}}'
W "EXE`t§exe`texists=§(Test-Path -LiteralPath §exe)"
{{MATCH}}
try {
  §blk = @(Get-NetFirewallApplicationFilter | Where-Object { MmMatch §_.Program } | Get-NetFirewallRule | Where-Object { "§(§_.Direction)" -eq 'Inbound' -and "§(§_.Action)" -eq 'Block' })
  if (§blk.Count -gt 0) { §blk | Remove-NetFirewallRule }
  W "BLOCK`t§(§blk.Count)"
} catch { W "BLOCK-ERR`t§(§_.Exception.Message)" }
foreach (§pr in @('TCP', 'UDP')) {
  try {
    §r = New-NetFirewallRule -DisplayName 'MicMask' -Direction Inbound -Action Allow -Program §exe -Protocol §pr -LocalPort {{PORT}} -Profile {{PROF}}
    W "NEW`t§pr`tok`t§(§r.Name)`t§(§r.Profile)"
  } catch { W "NEW`t§pr`tfail`t§(§_.Exception.Message)" }
}
try {
  §f = @(Get-NetFirewallApplicationFilter | Where-Object { MmMatch §_.Program })
  W "VERIFY`t§(§f.Count)`t§((§f | ForEach-Object { §_.Program } | Select-Object -Unique) -join ' | ')"
} catch { W "VERIFY-ERR`t§(§_.Exception.Message)" }
try { W "NAMED`t§(@(Get-NetFirewallRule -DisplayName '*MicMask*' -ErrorAction SilentlyContinue).Count)" } catch { W "NAMED-ERR`t§(§_.Exception.Message)" }
W "END"
""".trim().replace("{{MATCH}}", MATCH_FN.replace("\$", "§")).replace("{{LOG}}", logPath.replace("'", "''")).replace("{{EXE}}", exe.replace("'", "''"))
            .replace("{{PORT}}", MmLink.DEFAULT_PORT.toString()).replace("{{PROF}}", prof).replace("§", "\$")
    }

    /** 一键处理的结果：ok = 提权脚本跑到了并且两条放行规则都建成功；uac = 没拿到管理员权限（没有结果文件）；detail = 给日志 / 界面的一句话 */
    data class FixOutcome(val ran: Boolean, val ok: Boolean, val uac: Boolean, val detail: String)

    /** 解析提权脚本写的结果文件（纯函数，自测覆盖）；[txt] = null 表示文件不存在 = UAC 被取消 */
    fun parseFixLog(txt: String?): FixOutcome {
        if (txt == null) return FixOutcome(false, false, true, "没有获得管理员权限（UAC 被取消）")
        val lines = txt.removePrefix("\uFEFF").lines().map { it.trim().split('\t') }.filter { it.isNotEmpty() && it[0].isNotEmpty() }
        val news = lines.filter { it[0] == "NEW" }
        val newOk = news.count { it.getOrNull(2) == "ok" }
        val fails = news.filter { it.getOrNull(2) == "fail" }.map { "${it.getOrNull(1)}：${it.getOrNull(3) ?: "?"}" }
        val parts = ArrayList<String>()
        lines.firstOrNull { it[0] == "START" }?.let { parts += "用户 ${it.getOrNull(2) ?: "?"}，${it.getOrNull(3) ?: ""}" }
        lines.firstOrNull { it[0] == "EXE" }?.let { parts += "程序 ${it.getOrNull(1) ?: "?"}（${it.getOrNull(2) ?: ""}）" }
        lines.firstOrNull { it[0] == "BLOCK" }?.let { parts += "删除阻止规则 ${it.getOrNull(1) ?: "?"} 条" }
        lines.firstOrNull { it[0] == "BLOCK-ERR" }?.let { parts += "删除阻止规则出错：${it.getOrNull(1) ?: "?"}" }
        parts += "新建放行规则 $newOk/${news.size} 条成功" + (if (fails.isNotEmpty()) "（失败：${fails.joinToString("；")}）" else "")
        lines.firstOrNull { it[0] == "VERIFY" }?.let { parts += "按程序路径能查到 ${it.getOrNull(1) ?: "?"} 条规则" + (it.getOrNull(2)?.takeIf { p -> p.isNotBlank() }?.let { p -> "（路径 $p）" } ?: "") }
        lines.firstOrNull { it[0] == "VERIFY-ERR" }?.let { parts += "查规则出错：${it.getOrNull(1) ?: "?"}" }
        lines.firstOrNull { it[0] == "NAMED" }?.let { parts += "显示名含 MicMask 的规则 ${it.getOrNull(1) ?: "?"} 条" }
        val end = lines.any { it[0] == "END" }
        if (!end) parts += "脚本没跑完"
        return FixOutcome(true, end && news.isNotEmpty() && newOk == news.size, false, parts.joinToString("；"))
    }

    /** 最近一次一键处理的结果（界面显示，日志里也有） */
    var lastFix by mutableStateOf<FixOutcome?>(null); private set

    /** 以管理员身份执行 [fixScript]，等它结束，读回结果文件；返回 true = 提权脚本跑了（之后照常轮询复查），false = 没拿到管理员权限 / 不是安装版 */
    fun fix(profiles: List<String>): Boolean {
        val exe = AutoStart.exe ?: return false
        val tmp = System.getenv("TEMP")?.takeIf { it.isNotBlank() } ?: System.getProperty("java.io.tmpdir")
        val logFile = java.io.File(tmp, "micmask-fw-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".txt")
        runCatching { logFile.delete() }
        val enc = java.util.Base64.getEncoder().encodeToString(fixScript(exe, profiles, logFile.absolutePath).toByteArray(Charsets.UTF_16LE))
        val sys = System.getenv("SystemRoot") ?: "C:\\Windows"
        val ps = "$sys\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"
        val outer = "Start-Process -FilePath '$ps' -ArgumentList '-NoProfile','-ExecutionPolicy','Bypass','-WindowStyle','Hidden','-EncodedCommand','$enc' -Verb RunAs -Wait -WindowStyle Hidden"
        val (c, o) = runCatching { execCapture(listOf(ps, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", outer), 120, Charsets.UTF_8) }.getOrDefault(-1 to "")
        val txt = if (logFile.isFile) runCatching { logFile.readText(Charsets.UTF_8) }.getOrNull() else null
        val r = parseFixLog(txt)
        lastFix = r
        val msg = "防火墙一键处理（${profiles.joinToString()}）：外层退出码 $c${o.trim().take(200).let { if (it.isEmpty()) "" else "（$it）" }}；" +
            (if (txt == null) "没有结果文件 ${logFile.path}：没有获得管理员权限（UAC 被取消）" else "结果文件 ${logFile.path}：${r.detail}")
        if (r.ok) DeskLog.i("网络", msg) else DeskLog.w("网络", msg)
        if (txt != null) runCatching { logFile.delete() }
        return r.ran
    }

    /**
     * 规则是否已覆盖 [profiles]（纯函数）：规则查到了、每个配置文件都有启用的 Allow、且没有启用的 Block。
     * 12-09 真机：一键处理退出码 0 后 1 s 就复查，规则还没生效，显示「入站规则 无」；重启后实际已有。
     */
    fun fixedFor(r: Result, profiles: List<String>): Boolean = r.rulesKnown && profiles.distinct().ifEmpty { listOf("Private") }.all { prof ->
        r.rules.any { it.enabled && it.action.equals("Allow", true) && covers(it.profiles, prof) } &&
            r.rules.none { it.enabled && it.action.equals("Block", true) && covers(it.profiles, prof) }
    }

    /** 处理后复查的轮询（毫秒）：第一次等 [FIX_FIRST_WAIT_MS]，之后每次间隔 [FIX_POLL_MS]，最多 [FIX_POLLS] 次 */
    const val FIX_FIRST_WAIT_MS = 2000L
    const val FIX_POLL_MS = 1500L
    const val FIX_POLLS = 4

    /**
     * 一键处理 + 等规则生效（后台线程）：[fix] 成功后先等约 2 s 再查，查不到就再等再查（最多 [FIX_POLLS] 次），看到规则就停。
     * 返回最后一次检测结果（[fix] 失败 = null）。[sleep] 可替换（自测用）。
     */
    fun fixAndVerify(profiles: List<String>, sleep: (Long) -> Unit = { Thread.sleep(it) }, check: () -> Result = { run() }, doFix: () -> Boolean = { fix(profiles) }): Result? {
        if (!doFix()) return null
        var r: Result? = null
        for (i in 1..FIX_POLLS) {
            sleep(if (i == 1) FIX_FIRST_WAIT_MS else FIX_POLL_MS)
            r = check()
            if (fixedFor(r, profiles)) { DeskLog.i("网络", "防火墙一键处理后复查：第 $i 次看到放行规则"); return r }
        }
        DeskLog.w("网络", "防火墙一键处理后复查 $FIX_POLLS 次仍没看到放行规则（共约 ${(FIX_FIRST_WAIT_MS + FIX_POLL_MS * (FIX_POLLS - 1)) / 1000} 秒 + 检测耗时）")
        return r
    }

    /** 打开「允许应用通过 Windows 防火墙」 */
    fun openAllowedApps() { runCatching { ProcessBuilder("control.exe", "/name", "Microsoft.WindowsFirewall", "/page", "pageConfigureApps").start() } }
    /** 打开网络设置（改网络类别：Wi-Fi / 以太网属性 → 网络配置文件类型 → 专用） */
    fun openNetworkSettings() { runCatching { ProcessBuilder("explorer.exe", "ms-settings:network-status").start() } }
}

// ================================================================ E2：「延迟太高？」

object LatencyAdvice {
    /**
     * 会话读数（缺的填 null）。rx* = 手机 → 电脑（本机接收），phone* = 电脑 → 手机时手机回报的 STATS，vc* = 请手机代为变声时的节点状态。
     */
    data class In(
        val rxBufMs: Int? = null, val jitterMs: Float? = null, val lossPct: Float? = null, val rttMs: Int? = null, val tcp: Boolean? = null,
        val underruns: Long? = null, val mode: Int = 1, val phoneBufMs: Int? = null, val phoneLossPct: Float? = null,
        val vcInferMs: Int? = null, val vcThermal: Int = -1, val devMs: Int = 30,
    )

    /** 本机接收端到端估算（毫秒）：缓冲 + 设备缓冲 + 网络单程（RTT/2）；不含手机采集与编码（纯函数） */
    fun rxEstimate(bufMs: Int, devMs: Int, rttMs: Int?): Int = bufMs + devMs + (if (rttMs != null && rttMs >= 0) rttMs / 2 else 0)

    /** 建议代码（纯函数）：tcp / jitter / loss / rtt / underrun / mode_stable / mode_low / phonebuf / vc_slow / vc_hot / ok / none */
    fun advise(i: In): List<String> {
        val r = ArrayList<String>()
        val any = i.rxBufMs != null || i.phoneBufMs != null || i.vcInferMs != null
        if (!any) return listOf("none")
        if (i.tcp == true) r += "tcp"
        if ((i.jitterMs ?: 0f) > 20f) r += "jitter"
        if ((i.lossPct ?: 0f) > 2f || (i.phoneLossPct ?: 0f) > 2f) r += "loss"
        if ((i.rttMs ?: 0) > 80) r += "rtt"
        if ((i.underruns ?: 0) >= 5 && i.mode == 0) r += "underrun"
        if (i.mode == 2) r += "mode_stable"
        if ((i.rxBufMs ?: 0) > 120 && i.mode != 0 && "jitter" !in r && "tcp" !in r) r += "mode_low"
        if ((i.phoneBufMs ?: 0) > 150) r += "phonebuf"
        if ((i.vcInferMs ?: 0) >= 150) r += "vc_slow"
        if (i.vcThermal >= 2) r += "vc_hot"
        if (r.isEmpty()) r += "ok"
        return r
    }
}

// ================================================================ B5：手机节点状态

object VcInfo {
    /** 0 正常 / 1 黄（偏慢、偏热、轻度温控）/ 2 红（出错、忙、温控严重、推理跟不上）（纯函数） */
    fun level(st: MmVcStat): Int = when {
        st.state == MmVcStat.FAILED || st.state == MmVcStat.BUSY -> 2
        st.thermal >= 2 || st.inferMs >= 250 || (st.tempC ?: 0f) >= 45f -> 2
        st.thermal == 1 || st.inferMs >= 150 || (st.tempC ?: 0f) >= 42f -> 1
        else -> 0
    }

    /** 状态代码（界面翻译）：off / loading / running / failed / busy */
    fun stateCode(s: Int) = when (s) { MmVcStat.LOADING -> "loading"; MmVcStat.RUNNING -> "running"; MmVcStat.FAILED -> "failed"; MmVcStat.BUSY -> "busy"; else -> "off" }
}

// ================================================================ A8：检查连接

object ConnCheck {
    enum class Lv { OK, WARN, FAIL, INFO }
    /** action：rx-on / fw-fix / fw-apps / net-settings / sound-settings / cable / latency / adb-dl（打开 Platform-Tools 官方下载页） */
    data class Item(val title: String, val lv: Lv, val detail: String, val action: String = "")

    var running by mutableStateOf(false); private set
    var items by mutableStateOf(listOf<Item>()); private set
    var at by mutableStateOf(0L); private set
    /** 对话框是否打开（发送卡、接收卡、托盘、错误提示都能打开） */
    var open by mutableStateOf(false)
    /** 要探测的地址（打开对话框时预填：发送出错的那台 / 上次手动地址） */
    var probeHost by mutableStateOf("")
    /** 防火墙检测结果（一键处理用） */
    @Volatile var lastFw: FwCheck.Result? = null; private set
    /** 最近一次结果的文字版（导出日志时附带 check.txt） */
    @Volatile var lastText = ""; private set

    fun show(host: String = "") { if (host.isNotBlank()) probeHost = host else if (probeHost.isBlank()) probeHost = Settings.get("tx_host"); Ui.show(); open = true }

    /** 一键处理后已轮询拿到的检测结果：下一次 [start] 直接用它，不再立刻重查（12-09：立刻重查会赶在规则生效前） */
    @Volatile private var fwPreset: FwCheck.Result? = null

    /** 一键处理（后台线程调用）：处理 → 等规则生效 → 用最后一次结果刷新检查连接与接收卡提示 */
    fun fixFirewall(profiles: List<String>): Boolean {
        val r = FwCheck.fixAndVerify(profiles) ?: return false
        fwPreset = r
        DeskLink.fwApplyResult(r)
        return true
    }

    fun start() {
        if (running) return
        running = true
        Thread({ try { items = runAll() } catch (t: Throwable) { items = listOf(Item(tr("检查出错"), Lv.FAIL, t.toString())) } finally { at = System.currentTimeMillis(); running = false; record() } }, "mm-check").apply { isDaemon = true; start() }
    }

    private fun record() {
        val f = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(at))
        lastText = "检查连接 $f\n" + items.joinToString("\n") { "[${it.lv}] ${it.title}：${it.detail}" }
        DeskLog.i("诊断", lastText.replace("\n", "\n    "))
    }

    private fun runAll(): List<Item> {
        val r = ArrayList<Item>()
        // 1 接收监听
        r += when {
            DeskLink.rxOn -> Item(tr("接收监听"), Lv.OK, tr("正在监听 0.0.0.0:{0}（TCP + UDP）", MmLink.DEFAULT_PORT) + (DeskLink.rxPeer?.let { "；" + tr("已连接 {0}", it) } ?: ""))
            DeskLink.rxError.isNotEmpty() -> Item(tr("接收监听"), Lv.FAIL, DeskLink.rxError)
            else -> Item(tr("接收监听"), Lv.INFO, tr("「接收」没开：手机连不进来（只用电脑 → 手机可以不开）"), "rx-on")
        }
        // 2 本机地址
        val addrs = Discovery.addrs()
        r += if (addrs.isEmpty()) Item(tr("本机地址"), Lv.FAIL, tr("没有可用的网络：请连上 Wi-Fi / 网线"))
            else Item(tr("本机地址"), Lv.OK, addrs.joinToString("；") { it.ip.hostAddress + " · " + it.ifName + (if (it.vpn) tr("（虚拟网卡 / 组网）") else "") })
        // 3 防火墙 / 网络类别
        val fw = fwPreset?.also { fwPreset = null } ?: FwCheck.run(); lastFw = fw
        val issues = FwCheck.assess(fw)
        r += when {
            fw.error.isNotEmpty() && fw.nets.isEmpty() -> Item(tr("防火墙 / 网络类别"), Lv.INFO, tr("没能检测（{0}）", fw.error))
            issues.isEmpty() -> Item(tr("防火墙 / 网络类别"), Lv.OK, fw.nets.joinToString("；") { it.alias + " · " + categoryText(it.category) } +
                (if (!fw.rulesKnown) "；" + tr("没有查放行规则（不是安装版）") else ""))
            else -> Item(tr("防火墙 / 网络类别"), if (issues.any { it.code != "public" }) Lv.FAIL else Lv.WARN, issues.joinToString("；") { fwIssueText(it) }, if (issues.any { it.code != "public" }) "fw-fix" else "net-settings")
        }
        // 4 mDNS
        val n = Discovery.instanceCount()
        r += if (n == 0) Item(tr("局域网发现（mDNS）"), Lv.WARN, tr("没有在任何网卡上开启：手机扫不到电脑、电脑也扫不到手机（可用二维码 / 手动 IP）"))
            else Item(tr("局域网发现（mDNS）"), Lv.OK, tr("{0} 个网卡；发现 {1} 台设备", n, DeskLink.devices.size) + (if (DeskLink.rxOn) tr("；正在广播本机") else ""))
        // 5 USB / adb
        val adb = DeskAdb.find()
        r += if (adb == null) (if (DeskAdb.tooOld != null) Item(tr("USB（adb）"), Lv.WARN, DeskAdb.missingText(), "adb-dl")
                else Item(tr("USB（adb）"), Lv.INFO, tr("没装 adb：只影响 USB 连接"), "adb-dl"))
            else {
                val devs = DeskAdb.listNow()
                val ok = devs.filter { it.state == "device" }
                when {
                    ok.size > 1 -> Item(tr("USB（adb）"), Lv.WARN, tr("{0} 台 USB 手机：{1}。USB 同时只支持一台", ok.size, ok.joinToString { DeskAdb.label(it) }))
                    ok.size == 1 -> {
                        val d = ok[0]; val fail = DeskAdb.lastFail(d.serial)
                        when {
                            DeskAdb.isMapped(d.serial) -> Item(tr("USB（adb）"), Lv.OK, DeskAdb.label(d) + tr("；已映射 {0}", MmLink.DEFAULT_PORT))
                            // 12-09：接收开着但映射失败时不再说「接收开着时才映射」，报 WARN 并给失败原因首行
                            DeskLink.rxOn && fail != null -> Item(tr("USB（adb）"), Lv.WARN, tr("{0}；映射失败：{1}（adb：{2}）", DeskAdb.label(d), fail, adb.path), "adb-dl")
                            DeskLink.rxOn -> Item(tr("USB（adb）"), Lv.INFO, DeskAdb.label(d) + tr("；还没映射（自动映射每 3 秒检查一次，也可点「USB 一键连接」）"))
                            else -> Item(tr("USB（adb）"), Lv.OK, DeskAdb.label(d) + tr("；没映射（电脑「接收」开着时才映射）"))
                        }
                    }
                    devs.any { it.state == "unauthorized" } -> Item(tr("USB（adb）"), Lv.WARN, tr("手机上还没允许 USB 调试：解锁手机，在弹窗里点「允许」"))
                    else -> Item(tr("USB（adb）"), Lv.INFO, tr("没有 USB 连接的手机"))
                }
            }
        // 6 VB-CABLE 与系统默认设备
        AudioIO.refresh()
        val hasCable = AudioIO.outList.any { AudioIO.isCableInput(it.name) }
        val defOut = AudioIO.defaultName(false, fresh = true); val defIn = AudioIO.defaultName(true, fresh = true)
        r += when {
            !hasCable -> Item(tr("虚拟麦克风（VB-CABLE）"), Lv.INFO, tr("没装：手机声音只能放到扬声器 / 耳机，不能当电脑麦克风"), "cable")
            defOut != null && AudioIO.isCableInput(defOut) -> Item(tr("虚拟麦克风（VB-CABLE）"), Lv.WARN, tr("「CABLE Input」是系统默认播放设备：电脑所有声音都会进「麦克风」CABLE Output"), "sound-settings")
            defIn != null && AudioIO.isCableOutput(defIn) -> Item(tr("虚拟麦克风（VB-CABLE）"), Lv.WARN, tr("「CABLE Output」是系统默认录音设备：没单独选麦克风的软件都会录到它"), "sound-settings")
            else -> Item(tr("虚拟麦克风（VB-CABLE）"), Lv.OK, tr("已安装；系统默认播放 {0}，默认录音 {1}", defOut ?: "?", defIn ?: "?"))
        }
        // 7 TCP 探测
        val h = probeHost.trim()
        if (h.isNotEmpty()) {
            val host = h.substringBefore(':'); val port = h.substringAfter(':', "").toIntOrNull() ?: MmLink.DEFAULT_PORT
            val t0 = System.currentTimeMillis()
            r += runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 2000) }; System.currentTimeMillis() - t0 }
                .fold({ Item(tr("探测 {0}:{1}", host, port), Lv.OK, tr("TCP 连得上（{0} ms）：对方在监听", it)) },
                    { Item(tr("探测 {0}:{1}", host, port), Lv.FAIL, DeskLink.connectError(it, host, port)) })
        }
        // 8 延迟（E2）
        val adv = DeskLink.latencyInput()
        val codes = LatencyAdvice.advise(adv)
        if (codes != listOf("none")) r += Item(tr("延迟太高？"), if (codes == listOf("ok")) Lv.OK else Lv.WARN,
            (DeskLink.latencyNow().let { if (it.isNotEmpty()) "$it。" else "" }) + codes.joinToString("；") { latencyText(it) }, "latency")
        return r
    }

    fun categoryText(c: String) = when (FwCheck.profileOf(c)) { "Private" -> tr("专用网络"); "Domain" -> tr("域网络"); else -> tr("公用网络") }

    fun fwIssueText(i: FwCheck.Issue): String = when (i.code) {
        "block" -> tr("防火墙里有阻止 MicMask 的入站规则（{0}）：手机连不进来", i.nets.joinToString())
        "noallow" -> tr("当前网络（{0}）没有放行 MicMask 的规则：首次接收时防火墙询问被取消，或网络类别变了", i.nets.joinToString())
        else -> tr("网络「{0}」是「公用网络」：Windows 默认更严格，建议改成「专用网络」", i.nets.joinToString())
    }

    fun latencyText(code: String): String = when (code) {
        "tcp" -> tr("音频在走 TCP（UDP 不通或隧道只走 TCP），缓冲会更高：检查防火墙是否放行 UDP {0}，或改用局域网直连", MmLink.DEFAULT_PORT)
        "jitter" -> tr("网络抖动大（Wi-Fi 信号差或 2.4 GHz 拥挤）：换 5 GHz、靠近路由器、用网线或 USB")
        "loss" -> tr("丢包多：Wi-Fi 干扰或路由器负载高，试试 5 GHz 或 USB")
        "rtt" -> tr("往返时间长（> 80 ms）：可能经过了中继 / 远程组网，局域网直连最快")
        "underrun" -> tr("「延迟优先」下断流多：设置里把延迟模式改回「平衡」")
        "mode_stable" -> tr("当前是「稳定优先」（多 30–40 ms 缓冲）：网络好时可改回「平衡」")
        "mode_low" -> tr("网络稳定但缓冲偏高：可以试试「延迟优先」")
        "phonebuf" -> tr("手机那边缓冲偏高（> 150 ms）：手机接收注入端可能卡顿，看手机的「延迟太高？」")
        "vc_slow" -> tr("手机变声推理偏慢（≥ 150 ms）：换小一点的音色 / 降低手机变声质量")
        "vc_hot" -> tr("手机温控降频：让手机凉一下、拔掉充电、关掉后台")
        "ok" -> tr("没发现明显问题")
        else -> ""
    }
}
