package com.taocrypt.micmask.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinuxFirewallDiagnosticTest {
    @Test
    fun firewallSummariesNeverIncludeRuleTextOrNetworkAddresses() {
        val raw = """Status: active
            To                         Action      From
            22/tcp                     ALLOW IN    192.0.2.55
            443/tcp                    DENY IN     198.51.100.0/24
        """.trimIndent()

        val summary = FwCheck.safeLinuxFirewallSummary("ufw", raw)!!

        assertEquals("ufw: 状态 active", summary)
        assertFalse(summary.contains("192.0.2.55"))
        assertFalse(summary.contains("198.51.100.0/24"))
        assertEquals("nft: 规则集可读取（规则内容隐藏）", FwCheck.safeLinuxFirewallSummary("nft", "table inet filter { ... }") )
    }

    @Test
    fun unknownUfwStateIsNotCopiedIntoDiagnostic() {
        val summary = FwCheck.safeLinuxFirewallSummary("ufw", "Status: active; secret rule 203.0.113.8")!!
        assertEquals("ufw: 状态 未识别", summary)
        assertFalse(summary.contains("secret"))
        assertFalse(summary.contains("203.0.113.8"))
    }

    @Test
    fun eachProbeHasThreeSecondBoundAndTimeoutIsReportedAsUnavailable() {
        val result = FwCheck.collectLinuxFirewallDiagnostics(listOf(listOf("nft", "list", "ruleset"))) { command, timeoutMs ->
            assertEquals(listOf("nft", "list", "ruleset"), command)
            assertEquals(3000L, timeoutMs)
            FwCheck.LinuxFirewallCommandResult(-1, "", timedOut = true)
        }

        assertTrue(result.contains("未找到可读取的防火墙工具"))
        assertFalse(result.contains("timeout", ignoreCase = true))
    }

    @Test
    fun successfulProbeExportsOnlyItsSafeSummary() {
        val result = FwCheck.collectLinuxFirewallDiagnostics(listOf(listOf("iptables", "-S"))) { _, timeoutMs ->
            assertEquals(3000L, timeoutMs)
            FwCheck.LinuxFirewallCommandResult(0, "-A INPUT -s 203.0.113.44/32 -j DROP")
        }

        assertEquals("iptables: 规则可读取（规则内容隐藏）", result)
        assertFalse(result.contains("203.0.113.44"))
        assertFalse(result.contains("DROP"))
    }
}
