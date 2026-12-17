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
                      val progs: List<String> = emptyList(),
                      /** 12-17 第二轮：脚本里每一步的异常（ERR 行：步骤、信息、FullyQualifiedErrorId、类别），以前被 SilentlyContinue 吞掉 */
                      val errs: List<String> = emptyList(),
                      /** 规则来源：cim = NetSecurity 命令；com = 防火墙 COM 接口（HNetCfg.FwPolicy2，不提权也能列全部规则）；空 = 没查到 */
                      val src: String = "",
                      /** 检测进程的上下文（CTX 行：用户 / 是否管理员 / PowerShell 版本 / 64 位） */
                      val ctx: String = "",
                      /** 网卡别名 → IPv4「地址/前缀」（ADDR 行），判断哪张网卡和手机同网段 */
                      val addrs: Map<String, List<String>> = emptyMap(),
                      /** 已知手机地址（已发现 / 已保存 / 上次发送的地址）；空 = 不按网段筛网卡 */
                      val peers: List<String> = emptyList(),
                      /** true = 非提权检测没看到放行规则，以一键处理时提权脚本的核对结果为准 */
                      val adminVerified: Boolean = false,
                      /** 12-17 fb405：COM 接口列规则跑完了（COM-DONE） */
                      val comOk: Boolean = false)

    /** 问题代码：block = 有阻止 MicMask 的入站规则；noallow = 当前网络的类别没有放行规则；public = 当前网络是「公用」 */
    data class Issue(val code: String, val nets: List<String> = emptyList())

    /**
     * PowerShell 里判断规则的 Program 是不是 [exe]（12-17）：先展开环境变量（Windows 弹窗建的规则常存成 %ProgramFiles%\…）再不分大小写比较；
     * 还不等时按 8.3 短路径 / 长路径各取一次全名再比（Get-Item 取不到就算不等）
     */
    private const val MATCH_FN = "function MmMatch(\$p) { if (-not \$p) { return \$false }; \$x = [Environment]::ExpandEnvironmentVariables(\$p); if (\$x -ieq \$exe) { return \$true }; " +
        "if ((\$x -notlike '*~*') -and (\$exe -notlike '*~*')) { return \$false }; " +
        "try { return ((Get-Item -LiteralPath \$x -ErrorAction Stop).FullName -ieq (Get-Item -LiteralPath \$exe -ErrorAction Stop).FullName) } catch { return \$false } }"

    /**
     * 检测脚本（PowerShell 5，输出制表符分隔的行，表头随系统语言变也不影响）。
     * 12-17 第二轮（用户实测 dev.68：提权核对能查到 10 / 12 条，同一进程随后的非提权检测退出码 1、两种查法都「无」，重启后又查得到）：
     *  - 不再全局 SilentlyContinue：每一步 try/catch，异常输出成 ERR 行（步骤、信息、FullyQualifiedErrorId、类别）写进日志；
     *    显示名查不到（ObjectNotFound）不算错；有 ERR 时退出码 1，否则 0；末尾 ERRS 行给出 $Error 总数，ERRX 列出前 5 条原文；
     *  - CTX 行记检测进程的用户 / 是否管理员 / PowerShell 版本 / 64 位；ADDR 行记每张网卡的 IPv4 地址与前缀；
     *  - 另用防火墙 COM 接口（HNetCfg.FwPolicy2.Rules）按程序路径列入站规则（CRULE 行）：资料显示 Get-NetFirewall*Filter 在非提权进程里
     *    可能被拒绝访问（SilentlyContinue 下就是「无」），而 COM 接口不提权也能列全部规则。NetSecurity 查不到或出错时以 COM 结果为准。
     */
    fun script(exe: String?): String {
        val s = StringBuilder()
        s.appendLine("""
§ErrorActionPreference = 'Continue'
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding §false } catch { }
§OutputEncoding = New-Object System.Text.UTF8Encoding §false
§mmErr = 0
function E(§where, §e) { §script:mmErr++; §m = ("§(§e.Exception.Message)" -replace "[`r`n`t]+", ' ').Trim(); "ERR`t§where`t§m`t§(§e.FullyQualifiedErrorId)`t§(§e.CategoryInfo.Category)" }
§adm = §false; try { §adm = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator) } catch { }
"CTX`t§env:USERNAME`tadmin=§adm`tps=§(§PSVersionTable.PSVersion)`tx64=§([Environment]::Is64BitProcess)"
try { Get-NetConnectionProfile -ErrorAction Stop | ForEach-Object { "NET`t§(§_.InterfaceAlias)`t§(§_.NetworkCategory)" } } catch { E 'net' §_ }
try { Get-NetIPAddress -AddressFamily IPv4 -ErrorAction Stop | ForEach-Object { "ADDR`t§(§_.InterfaceAlias)`t§(§_.IPAddress)`t§(§_.PrefixLength)" } } catch { E 'addr' §_ }
try { Get-NetFirewallProfile -ErrorAction Stop | ForEach-Object { "FW`t§(§_.Name)`t§(§_.Enabled)" } } catch { E 'fwprofile' §_ }
""".trim().replace("§", "$")).appendLine()
        if (exe != null) {
            s.appendLine("\$exe = '${exe.replace("'", "''")}'")
            s.appendLine(MATCH_FN)
            s.appendLine("""
§cimOk = §true
try {
  §af = @(Get-NetFirewallApplicationFilter -ErrorAction Stop | Where-Object { MmMatch §_.Program })
  foreach (§a in §af) { §pg = §a.Program; §a | Get-NetFirewallRule -ErrorAction Stop | Where-Object { "§(§_.Direction)" -eq 'Inbound' } | ForEach-Object { "RULE`t§(§_.Enabled)`t§(§_.Action)`t§(§_.Profile)`t§pg" } }
} catch { §cimOk = §false; E 'cim-rules' §_ }
if (§cimOk) { 'RULES-DONE' }
try {
  Get-NetFirewallRule -DisplayName '*MicMask*' -ErrorAction Stop | ForEach-Object { §p2 = ''; try { §p2 = (§_ | Get-NetFirewallApplicationFilter -ErrorAction Stop).Program } catch { E 'cim-named-app' §_ }; "NAMED`t§(§_.Enabled)`t§(§_.Action)`t§(§_.Profile)`t§(§_.Direction)`t§p2" }
} catch { if ("§(§_.CategoryInfo.Category)" -ne 'ObjectNotFound') { E 'cim-named' §_ } }
try {
  §names = @{ 1 = 'Domain'; 2 = 'Private'; 4 = 'Public' }
  foreach (§r in (New-Object -ComObject HNetCfg.FwPolicy2).Rules) {
    if (§r.Direction -ne 1) { continue }
    if (-not (MmMatch §r.ApplicationName)) { continue }
    §act = if (§r.Action -eq 1) { 'Allow' } else { 'Block' }
    §mask = [int]§r.Profiles
    §pr = if ((§mask -band 7) -eq 7) { 'Any' } else { (@(1, 2, 4) | Where-Object { §mask -band §_ } | ForEach-Object { §names[§_] }) -join ', ' }
    "CRULE`t§(§r.Enabled)`t§act`t§pr`t§(§r.ApplicationName)`t§(§r.Name)"
  }
  'COM-DONE'
} catch { E 'com-rules' §_ }
""".trim().replace("§", "$")).appendLine()
        }
        s.appendLine("""
"ERRS`t§mmErr`t§(§Error.Count)"
foreach (§x in @(§Error | Select-Object -First 5)) { "ERRX`t§((("§x") -replace "[`r`n`t]+", ' ').Trim())" }
exit ([int](§mmErr -gt 0))
""".trim().replace("§", "$"))
        return s.toString()
    }

    /**
     * 解析脚本输出（纯函数）。NetworkCategory 可能输出成数字（0 公用 / 1 专用 / 2 域）。
     * 规则来源：NetSecurity（RULE + RULES-DONE）查到了就用它；没跑完（出错）或一条也没有、而 COM（CRULE + COM-DONE）列到了，就用 COM 的。
     */
    fun parse(out: String, peers: List<String> = emptyList()): Result {
        val nets = ArrayList<Net>(); val fw = LinkedHashMap<String, Boolean>(); val rules = ArrayList<Rule>(); val com = ArrayList<Rule>()
        val named = ArrayList<Pair<Rule, String>>(); val progs = LinkedHashSet<String>(); val comProgs = LinkedHashSet<String>()
        val errs = ArrayList<String>(); val addrs = LinkedHashMap<String, MutableList<String>>()
        var known = false; var comKnown = false; var ctx = ""
        fun b(x: String) = x.trim().equals("True", true) || x.trim() == "1"
        for (raw in out.lines()) {
            val p = raw.trim().removePrefix("\uFEFF").split('\t')
            when (p[0]) {
                "NET" -> if (p.size >= 3) nets += Net(p[1], when (p[2].trim()) { "0" -> "Public"; "1" -> "Private"; "2" -> "DomainAuthenticated"; else -> p[2].trim() })
                "FW" -> if (p.size >= 3) fw[p[1].trim()] = b(p[2])
                "RULE" -> if (p.size >= 4) { rules += Rule(b(p[1]), p[2].trim(), p[3].trim()); if (p.size >= 5 && p[4].isNotBlank()) progs += p[4].trim() }
                "RULES-DONE" -> known = true
                // 12-17：按显示名兜底（只要入站）：NAMED 启用 动作 配置文件 方向 Program
                "NAMED" -> if (p.size >= 5 && p[4].trim().let { it == "Inbound" || it == "1" })
                    named += Rule(b(p[1]), p[2].trim(), p[3].trim()) to (p.getOrNull(5)?.trim() ?: "")
                "CRULE" -> if (p.size >= 4) { com += Rule(b(p[1]), p[2].trim(), p[3].trim()); if (p.size >= 5 && p[4].isNotBlank()) comProgs += p[4].trim() }
                "COM-DONE" -> comKnown = true
                "ERR" -> if (p.size >= 2) errs += p.drop(1).filter { it.isNotBlank() }.joinToString(" | ")
                "ERRX" -> if (p.size >= 2 && p[1].isNotBlank() && errs.none { e -> e.contains(p[1].trim().take(60)) }) errs += "\$Error: " + p[1].trim()
                "CTX" -> ctx = p.drop(1).joinToString(" ")
                "ADDR" -> if (p.size >= 4) addrs.getOrPut(p[1]) { ArrayList() } += p[2].trim() + "/" + p[3].trim()
            }
        }
        val useCom = comKnown && (!known || (rules.isEmpty() && com.isNotEmpty()))
        return Result(nets, fw, if (useCom) com else rules, known || comKnown, named = named, progs = (if (useCom) comProgs else progs).toList(),
            errs = errs, src = if (useCom) "com" else if (known) "cim" else "", ctx = ctx, addrs = addrs, peers = peers, comOk = comKnown)
    }

    /**
     * 12-17 fb405（dev.69 实测：非提权进程里 Get-NetFirewallApplicationFilter / Get-NetFirewallRule 报 PermissionDenied（Windows System Error 5），
     * COM 兜底查到了规则、界面正常，日志却记 W「防火墙检测出错」）：出错的步骤全是 NetSecurity 查规则（cim-*）、且 COM 跑完了 → 降为 I，写明可忽略；
     * 其它步骤（网络类别 / 网卡地址 / 防火墙开关 / COM 本身）出错照旧 W。返回 (是否警告, 日志正文)；没有出错返回 null（纯函数，自测覆盖）。
     */
    fun errLog(c: Int, r: Result): Pair<Boolean, String>? {
        if (r.errs.isEmpty()) return null
        val steps = r.errs.filter { !it.startsWith("\$Error:") }.map { it.substringBefore(" | ").trim() }
        val covered = r.comOk && steps.isNotEmpty() && steps.all { it.startsWith("cim-") }
        val detail = r.errs.joinToString("；").take(1200)
        return if (covered) false to "防火墙检测：NetSecurity 命令查规则出错（退出码 $c，非提权进程常见的拒绝访问），已由 COM 接口查到，可忽略：$detail"
        else true to "防火墙检测出错（退出码 $c）：$detail"
    }

    // ---- 12-17 第二轮（d）：只看和手机同网段的网卡

    private fun v4(ip: String): Long? {
        val p = ip.trim().split('.'); if (p.size != 4) return null
        var v = 0L; for (x in p) { val n = x.toIntOrNull() ?: return null; if (n !in 0..255) return null; v = (v shl 8) or n.toLong() }
        return v
    }
    private fun inNet(ip: Long, net: Long, prefix: Int): Boolean { if (prefix !in 0..32) return false; val m = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL; return (ip and m) == (net and m) }
    private fun cgnat(ip: Long) = inNet(ip, v4("100.64.0.0")!!, 10)

    /**
     * 与已知手机地址同网段的网卡别名（纯函数，自测覆盖）：网卡任一「地址/前缀」覆盖手机地址即算；两边都在 100.64.0.0/10（Tailscale 等 CGNAT 组网，
     * Windows 上常是 /32）也算。没有手机地址、或一张都对不上时返回 null = 不筛（照旧看全部网卡）。回环 / 非 IPv4 地址忽略。
     */
    fun relevantNets(r: Result): Set<String>? {
        val ps = r.peers.mapNotNull { h -> v4(h.substringBefore(':'))?.takeIf { (it ushr 24) != 127L } }.distinct()
        if (ps.isEmpty() || r.addrs.isEmpty()) return null
        val hit = r.nets.map { it.alias }.filter { alias ->
            r.addrs[alias].orEmpty().any { a ->
                val ip = v4(a.substringBefore('/')) ?: return@any false
                val pre = a.substringAfter('/', "32").toIntOrNull() ?: 32
                ps.any { pe -> inNet(pe, ip, pre) || (cgnat(pe) && cgnat(ip)) }
            }
        }.toSet()
        return hit.ifEmpty { null }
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
        // 12-17 第二轮：知道手机地址时只看和手机同网段的网卡（VPN 虚拟网卡如 sing-box 的 tun0 常是「公用」，不在用就不报）
        val rel = relevantNets(r)
        val active = r.nets.filter { rel == null || it.alias in rel }.map { it to profileOf(it.category) }.filter { (_, prof) -> r.fwOn[prof] != false }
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

    /** 已知手机地址（检测时带进 Result，只用来判断哪张网卡在用）：已发现的设备、已保存的设备、上次手动发送的地址、正在连着的接收会话 */
    fun peerHosts(): List<String> = runCatching {
        (DeskLink.devices.map { it.host } + SavedDevices.list.map { it.host } + listOf(Settings.get("tx_host")) +
            (DeskLink.rxPeer?.let { Regex("""(\d{1,3}(?:\.\d{1,3}){3})""").find(it)?.value }?.let { listOf(it) } ?: emptyList()))
            .map { it.trim().substringBefore(':') }.filter { it.isNotBlank() }.distinct()
    }.getOrDefault(emptyList())

    /** 跑一次检测（后台线程；PowerShell 枚举规则可能要几秒，最多等 25 秒） */
    fun run(): Result {
        if (!isWinOs) return Result(emptyList(), emptyMap(), emptyList(), false, "not Windows")
        val exe = AutoStart.exe
        val enc = java.util.Base64.getEncoder().encodeToString(script(exe).toByteArray(Charsets.UTF_16LE))
        val sys = System.getenv("SystemRoot") ?: "C:\\Windows"
        val (c, o) = runCatching { execCapture(listOf("$sys\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-EncodedCommand", enc), 25, null) }
            .getOrElse { return Result(emptyList(), emptyMap(), emptyList(), false, it.message ?: "powershell") }
        val raw = parse(o, peerHosts())
        val r = withAdmin(raw, adminVerify)
        DeskLog.i("网络", logLine(c, exe, raw, r))
        errLog(c, r)?.let { (warn, msg) -> if (warn) DeskLog.w("网络", msg) else DeskLog.i("网络", msg) }
        return if (c < 0 && r.nets.isEmpty()) r.copy(error = "timeout") else r
    }

    /** 检测结果的日志行（纯函数；[raw] = 未套用提权核对的原始结果） */
    fun logLine(c: Int, exe: String?, raw: Result, r: Result): String {
        val rel = relevantNets(r)
        return "防火墙检测（退出码 $c${if (raw.ctx.isNotEmpty()) "，" + raw.ctx else ""}）：网络 ${r.nets.joinToString { "${it.alias}=${it.category}" + (r.addrs[it.alias]?.let { a -> " " + a.joinToString("/") { x -> x } } ?: "") }.ifEmpty { "无" }}；防火墙 ${r.fwOn}；" +
            (if (raw.rulesKnown) "MicMask 入站规则（按程序路径 ${exe ?: "?"} 匹配，来源 ${if (raw.src == "com") "防火墙 COM 接口" else "NetSecurity"}）${raw.rules.joinToString { "${if (it.enabled) "启用" else "停用"} ${it.action} ${it.profiles}" }.ifEmpty { "无" }}" +
                (if (raw.progs.isNotEmpty()) "（规则里存的路径 ${raw.progs.joinToString(" | ")}）" else "") +
                "；按显示名 *MicMask* 兜底查到的入站规则 ${raw.named.joinToString { (x, pg) -> "${if (x.enabled) "启用" else "停用"} ${x.action} ${x.profiles} 路径「${pg.ifEmpty { "任意" }}」" }.ifEmpty { "无" }}"
            else "入站规则未查到（${if (raw.errs.isNotEmpty()) "查询出错，见下一行" else "非安装版或超时"}）") +
            (if (r.adminVerified) "；非提权检测没看到放行规则，以一键处理时管理员核对的结果为准（${adminVerify?.profiles?.joinToString(", ") ?: "?"}）" else "") +
            (if (rel != null) "；只看与手机同网段的网卡 ${rel.joinToString()}（忽略 ${r.nets.map { it.alias }.filter { it !in rel }.joinToString().ifEmpty { "无" }}）" else "") +
            "；问题 ${assess(r).joinToString { it.code + it.nets }.ifEmpty { "无" }}"
    }

    /**
     * 一键处理（弹 UAC）：删掉阻止 MicMask 的入站规则，为当前网络的类别加放行规则（TCP + UDP，只限 MicMask.exe）。
     * 12-17（用户实测：退出码 0 但复查一直「入站规则 无」）：以前 ErrorActionPreference = SilentlyContinue，失败看不见。
     * 现在 Stop + 每步 try/catch，每步结果写到 [logPath]（%TEMP%\micmask-fw-<时间>.txt，制表符分隔）：
     *   START 时间 用户 是否管理员 / EXE 路径 是否存在 / BLOCK 删掉的阻止规则数（或 BLOCK-ERR 原因）/ NEW 协议 ok 规则名（或 fail 原因）/
     *   DEDUP 清掉的旧 MicMask 放行规则数（或 DEDUP-ERR）/ VERIFY 按程序路径查到的规则数 Program 原文 /
     *   VERIFY2 启用的放行规则数 覆盖的配置文件 启用的阻止规则数 / NAMED 按显示名查到的数 / END。外层等结束后读回写进日志。
     * 12-17 第二轮（c）：用户机器上一键处理点了 6 次，同样的规则攒了 12 条。现在先记下本 exe 已有的「本程序建的」放行入站规则
     * （显示名含 MicMask、Program 指向本 exe、本地端口正好是 47310 —— Windows 首次弹窗建的规则端口是「任意」，不动它们），
     * 两条新规则都建成功后再删旧的（先建后删：建失败时旧规则还在）；新规则的配置文件 = 这次要的 ∪ 旧规则原有的，不会因去重少放行。
     */
    fun fixScript(exe: String, profiles: List<String>, logPath: String): String {
        val prof = profiles.distinct().ifEmpty { listOf("Private") }.joinToString(",") { "'$it'" }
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
§profs = @({{PROF}})
§old = @()
try {
  §old = @(Get-NetFirewallApplicationFilter | Where-Object { MmMatch §_.Program } | Get-NetFirewallRule | Where-Object {
    "§(§_.Direction)" -eq 'Inbound' -and "§(§_.Action)" -eq 'Allow' -and "§(§_.DisplayName)" -like '*MicMask*' -and ((@(§_ | Get-NetFirewallPortFilter).LocalPort | Select-Object -Unique) -join ',') -eq '{{PORT}}' })
  foreach (§o in §old) { §op = "§(§o.Profile)"; if (§op -eq 'Any') { §profs += @('Domain', 'Private', 'Public') } else { §profs += @(§op -split ',\s*') } }
} catch { W "DEDUP-ERR`t§(§_.Exception.Message)"; §old = @() }
§profs = @(§profs | Where-Object { §_ } | Select-Object -Unique)
§newOk = 0
foreach (§pr in @('TCP', 'UDP')) {
  try {
    §r = New-NetFirewallRule -DisplayName 'MicMask' -Description 'MicMask one-click fix' -Direction Inbound -Action Allow -Program §exe -Protocol §pr -LocalPort {{PORT}} -Profile (§profs -join ',')
    §newOk++
    W "NEW`t§pr`tok`t§(§r.Name)`t§(§r.Profile)"
  } catch { W "NEW`t§pr`tfail`t§(§_.Exception.Message)" }
}
if (§newOk -eq 2) {
  try { if (§old.Count -gt 0) { §old | Remove-NetFirewallRule }; W "DEDUP`t§(§old.Count)" } catch { W "DEDUP-ERR`t§(§_.Exception.Message)" }
} else { W "DEDUP`t0`tskipped" }
try {
  §f = @(Get-NetFirewallApplicationFilter | Where-Object { MmMatch §_.Program })
  W "VERIFY`t§(§f.Count)`t§((§f | ForEach-Object { §_.Program } | Select-Object -Unique) -join ' | ')"
  §vr = @(§f | Get-NetFirewallRule | Where-Object { "§(§_.Direction)" -eq 'Inbound' -and "§(§_.Enabled)" -eq 'True' })
  §al = @(§vr | Where-Object { "§(§_.Action)" -eq 'Allow' }); §bl = @(§vr | Where-Object { "§(§_.Action)" -eq 'Block' })
  §cov = @(foreach (§p in @('Domain', 'Private', 'Public')) { if (@(§al | Where-Object { §q = "§(§_.Profile)"; §q -eq 'Any' -or @(§q -split ',\s*') -contains §p }).Count -gt 0) { §p } })
  W "VERIFY2`t§(§al.Count)`t§(§cov -join ',')`t§(§bl.Count)"
} catch { W "VERIFY-ERR`t§(§_.Exception.Message)" }
try { W "NAMED`t§(@(Get-NetFirewallRule -DisplayName '*MicMask*' -ErrorAction SilentlyContinue).Count)" } catch { W "NAMED-ERR`t§(§_.Exception.Message)" }
W "END"
""".trim().replace("{{MATCH}}", MATCH_FN.replace("\$", "§")).replace("{{LOG}}", logPath.replace("'", "''")).replace("{{EXE}}", exe.replace("'", "''"))
            .replace("{{PORT}}", MmLink.DEFAULT_PORT.toString()).replace("{{PROF}}", prof).replace("§", "\$")
    }

    /**
     * 一键处理的结果：ok = 提权脚本跑到了并且两条放行规则都建成功；uac = 没拿到管理员权限（没有结果文件）；detail = 给日志 / 界面的一句话；
     * verified = 提权核对（VERIFY2）时启用的放行规则覆盖的配置文件（没有这一行 = null）；verifyBlock = 提权核对时启用的阻止规则数；dedup = 清掉的重复旧规则数
     */
    data class FixOutcome(val ran: Boolean, val ok: Boolean, val uac: Boolean, val detail: String,
                          val verified: Set<String>? = null, val verifyBlock: Int = 0, val dedup: Int? = null)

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
        val dd = lines.firstOrNull { it[0] == "DEDUP" }
        dd?.let { parts += if (it.getOrNull(2) == "skipped") "没建成功，旧规则保留" else "清理本程序建的重复旧规则 ${it.getOrNull(1) ?: "?"} 条" }
        lines.firstOrNull { it[0] == "DEDUP-ERR" }?.let { parts += "清理旧规则出错：${it.getOrNull(1) ?: "?"}" }
        lines.firstOrNull { it[0] == "VERIFY" }?.let { parts += "按程序路径能查到 ${it.getOrNull(1) ?: "?"} 条规则" + (it.getOrNull(2)?.takeIf { p -> p.isNotBlank() }?.let { p -> "（路径 $p）" } ?: "") }
        val v2 = lines.firstOrNull { it[0] == "VERIFY2" }
        val verified = v2?.let { l -> (l.getOrNull(2) ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet() }
        val vBlock = v2?.getOrNull(3)?.trim()?.toIntOrNull() ?: 0
        v2?.let { parts += "管理员核对：启用的放行规则 ${it.getOrNull(1) ?: "?"} 条，覆盖 ${verified!!.joinToString(", ").ifEmpty { "无" }}" + (if (vBlock > 0) "，启用的阻止规则 $vBlock 条" else "") }
        lines.firstOrNull { it[0] == "VERIFY-ERR" }?.let { parts += "查规则出错：${it.getOrNull(1) ?: "?"}" }
        lines.firstOrNull { it[0] == "NAMED" }?.let { parts += "显示名含 MicMask 的规则 ${it.getOrNull(1) ?: "?"} 条" }
        val end = lines.any { it[0] == "END" }
        if (!end) parts += "脚本没跑完"
        return FixOutcome(true, end && news.isNotEmpty() && newOk == news.size, false, parts.joinToString("；"),
            verified, vBlock, dd?.takeIf { it.getOrNull(2) != "skipped" }?.getOrNull(1)?.trim()?.toIntOrNull())
    }

    /** 最近一次一键处理的结果（界面显示，日志里也有） */
    var lastFix by mutableStateOf<FixOutcome?>(null); private set

    /** 提权核对过的放行覆盖（本次运行内有效）：profiles = 覆盖的配置文件，at = 核对时间 */
    data class AdminVerify(val profiles: Set<String>, val at: Long)
    @Volatile var adminVerify: AdminVerify? = null; private set

    /**
     * 12-17 第二轮（b）：非提权检测没看到任何启用的放行规则（查询出错 / 查不到 / 规则不可知），而一键处理时提权脚本核对到的放行规则
     * 覆盖了当前所有（开着防火墙的）网络类别、且没有启用的阻止规则 → 以提权核对为准：补一条合成的 Allow 规则，标 [Result.adminVerified]。
     * 非提权检测看得到规则（哪怕不全）时以它为准，不覆盖。纯函数，自测覆盖。
     */
    fun withAdmin(r: Result, v: AdminVerify?): Result {
        if (v == null || v.profiles.isEmpty()) return r
        val seesAllow = r.rulesKnown && r.rules.any { it.enabled && it.action.equals("Allow", true) }
        if (seesAllow || r.rules.any { it.enabled && it.action.equals("Block", true) }) return r
        val rel = relevantNets(r)
        val need = r.nets.filter { rel == null || it.alias in rel }.map { profileOf(it.category) }.filter { r.fwOn[it] != false }.distinct()
        if (need.isEmpty() || !need.all { it in v.profiles }) return r
        return r.copy(rules = r.rules + Rule(true, "Allow", v.profiles.joinToString(", ")), rulesKnown = true, adminVerified = true)
    }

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
        val (c, o) = runCatching { execCapture(listOf(ps, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", outer), 120, null) }.getOrDefault(-1 to "")
        val txt = if (logFile.isFile) runCatching { logFile.readText(Charsets.UTF_8) }.getOrNull() else null
        val r = parseFixLog(txt)
        lastFix = r
        noteFix(r)
        val msg = "防火墙一键处理（${profiles.joinToString()}）：外层退出码 $c${o.trim().take(200).let { if (it.isEmpty()) "" else "（$it）" }}；" +
            (if (txt == null) "没有结果文件 ${logFile.path}：没有获得管理员权限（UAC 被取消）" else "结果文件 ${logFile.path}：${r.detail}")
        if (r.ok) DeskLog.i("网络", msg) else DeskLog.w("网络", msg)
        if (txt != null) runCatching { logFile.delete() }
        return r.ran
    }

    /** 记下提权核对结果（有阻止规则或没核对到放行时清掉）；自测可直接调 */
    fun noteFix(r: FixOutcome, now: Long = System.currentTimeMillis()) {
        if (!r.ran) return
        adminVerify = r.verified?.takeIf { it.isNotEmpty() && r.verifyBlock == 0 }?.let { AdminVerify(it, now) }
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
     * 12-17 第二轮：[check]（默认 [run]）已套用提权核对（[withAdmin]）—— 非提权查不到 / 出错而提权核对覆盖了当前网络类别时第一次复查就算处理好，
     * 结果标「以管理员核对」；只有非提权仍查不到、提权核对也没覆盖时才在复查 [FIX_POLLS] 次后警告。
     * 返回最后一次检测结果（[fix] 失败 = null）。[sleep] 可替换（自测用）。
     */
    fun fixAndVerify(profiles: List<String>, sleep: (Long) -> Unit = { Thread.sleep(it) }, check: () -> Result = { run() }, doFix: () -> Boolean = { fix(profiles) }): Result? {
        if (!doFix()) return null
        var r: Result? = null
        for (i in 1..FIX_POLLS) {
            sleep(if (i == 1) FIX_FIRST_WAIT_MS else FIX_POLL_MS)
            r = check()
            val need = r.nets.map { profileOf(it.category) }.ifEmpty { profiles }
            if (fixedFor(r, profiles) || (r.adminVerified && fixedFor(r, need))) {
                DeskLog.i("网络", "防火墙一键处理后复查：第 $i 次" + (if (r.adminVerified) "：非提权检测仍没看到放行规则，以管理员核对结果为准，按已放行处理" else "看到放行规则"))
                return r
            }
        }
        DeskLog.w("网络", "防火墙一键处理后复查 $FIX_POLLS 次仍没看到放行规则，提权核对也没覆盖当前网络类别（共约 ${(FIX_FIRST_WAIT_MS + FIX_POLL_MS * (FIX_POLLS - 1)) / 1000} 秒 + 检测耗时）")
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
                (if (fw.adminVerified) "；" + tr("已放行（以管理员核对）") else "") +
                (if (!fw.rulesKnown) "；" + (if (fw.errs.isNotEmpty()) tr("放行规则没查到（查询出错，详见日志「网络」）") else tr("没有查放行规则（不是安装版）")) else "") +
                (FwCheck.relevantNets(fw)?.let { rel -> fw.nets.map { it.alias }.filter { it !in rel }.takeIf { it.isNotEmpty() }?.let { "；" + tr("只看与手机同网段的网卡，忽略 {0}", it.joinToString()) } } ?: ""))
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
                        // 12-17 fb405：两路都写（手机→电脑 reverse；电脑→手机 forward）
                        val tw = "；" + UsbFwd.twoWay(d.serial)
                        when {
                            DeskAdb.isMapped(d.serial) -> DeskAdb.phonePort(d.serial).let { pp -> if (pp == MmLink.DEFAULT_PORT) Item(tr("USB（adb）"), Lv.OK, DeskAdb.label(d) + tw)
                                else Item(tr("USB（adb）"), Lv.OK, DeskAdb.label(d) + tw + "；" + tr("手机的「接收」开着占用了 {0}，已改映射到 127.0.0.1:{1}，手机「发送」请填这个地址", MmLink.DEFAULT_PORT, pp)) }
                            // 12-09：接收开着但映射失败时不再说「接收开着时才映射」，报 WARN 并给失败原因首行
                            DeskLink.rxOn && fail != null -> Item(tr("USB（adb）"), Lv.WARN, tr("{0}；映射失败：{1}（adb：{2}）", DeskAdb.label(d), fail, adb.path) + tw, "adb-dl")
                            DeskLink.rxOn -> Item(tr("USB（adb）"), Lv.INFO, DeskAdb.label(d) + tr("；还没映射（自动映射每 3 秒检查一次，也可点「USB 一键连接」）") + tw)
                            else -> Item(tr("USB（adb）"), Lv.OK, DeskAdb.label(d) + tw)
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
