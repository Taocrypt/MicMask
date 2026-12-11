package com.taocrypt.micmask.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class LinuxTailscaleTest {
    @Test
    fun statusJsonMapsLocalNodeAndPeersAndDropsSelf() {
        val status = LinuxTailscaleCli.parseStatus(
            """{
                "BackendState":"Running",
                "CurrentTailnet":{"Name":"example.net","MagicDNSSuffix":"example.net"},
                "Self":{"ID":"self-id","HostName":"desk","DNSName":"desk.example.net.","OS":"linux","TailscaleIPs":["100.101.2.3","fd7a:115c:a1e0::123"]},
                "Health":[],
                "Peer":{
                    "self-key":{"ID":"self-id","HostName":"desk","DNSName":"desk.example.net.","OS":"linux","TailscaleIPs":["100.101.2.3"],"Online":true},
                    "phone-key":{"ID":"phone-id","HostName":"phone","DNSName":"phone.example.net.","OS":"android","TailscaleIPs":["100.101.2.4"],"Online":true},
                    "offline-key":{"ID":"offline-id","HostName":"old-pc","DNSName":"old-pc.example.net.","OS":"windows","TailscaleIPs":["100.101.2.5"],"Online":false}
                }
            }""".trimIndent(),
        )

        assertTrue(status.running)
        assertEquals(listOf("100.101.2.3", "fd7a:115c:a1e0::123"), status.ips)
        assertEquals("desk", status.selfName)
        assertEquals("example.net", status.tailnet)
        assertEquals(listOf("phone", "old-pc"), status.peers.map { it.name })
        assertEquals("phone.example.net", status.peers[0].dns)
        assertEquals(listOf("100.101.2.4"), status.peers[0].ips)
        assertTrue(status.peers[0].online)
        assertFalse(status.peers[1].online)
    }

    @Test
    fun statusJsonHandlesNotLoggedInAndMissingOptionalFields() {
        val status = LinuxTailscaleCli.parseStatus("""{"BackendState":"NeedsLogin","AuthURL":"https://login.example/"}""")

        assertFalse(status.running)
        assertEquals("NeedsLogin", status.backendState)
        assertEquals("https://login.example/", status.loginUrl)
        assertTrue(status.ips.isEmpty())
        assertTrue(status.peers.isEmpty())
    }

    @Test
    fun statusJsonSupportsStringTailnetAndLowercaseFields() {
        val status = LinuxTailscaleCli.parseStatus(
            """{"backendState":"Running","CurrentTailnet":"user@example.com","self":{"HostName":"desktop","TailscaleIPs":["100.64.0.8"]},"Peers":{}}""",
        )

        assertTrue(status.running)
        assertEquals("user@example.com", status.tailnet)
        assertEquals("desktop", status.selfName)
    }

    @Test
    fun invalidStatusJsonIsRejected() {
        assertFailsWith<Exception> { LinuxTailscaleCli.parseStatus("not-json") }
    }

    @Test
    fun executableLookupUsesPathAndRequiresExecutableFile() {
        val root = Files.createTempDirectory("micmask-tailscale-cli").toFile()
        try {
            val bin = File(root, "bin").apply { mkdirs() }
            val binary = File(bin, "tailscale").apply { writeText("#!/bin/sh\nexit 0\n") }
            binary.setExecutable(true)
            val notExecutable = File(root, "other/tailscale").apply { parentFile.mkdirs(); writeText("not executable") }
            notExecutable.setExecutable(false)

            assertEquals(binary.absolutePath, LinuxTailscaleCli.executablePath(bin.absolutePath, emptyList()))
            assertNull(LinuxTailscaleCli.executablePath(notExecutable.parentFile.absolutePath, emptyList()))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun statusInvocationUsesOnlyReadOnlyStatusJsonArguments() {
        val root = Files.createTempDirectory("micmask-tailscale-command").toFile()
        try {
            val args = File(root, "args.txt")
            val binary = File(root, "tailscale").apply {
                writeText("#!/bin/sh\nprintf '%s\\n' \"\$*\" > '${args.absolutePath}'\nprintf '%s\\n' '{\"BackendState\":\"Running\",\"Self\":{\"TailscaleIPs\":[\"100.64.0.9\"]}}'\n")
                setExecutable(true)
            }

            val status = LinuxTailscaleCli.status(binary.absolutePath, 1_500)

            assertTrue(status.running)
            assertEquals(listOf("100.64.0.9"), status.ips)
            assertEquals("status --json", args.readText().trim())
        } finally {
            root.deleteRecursively()
        }
    }
}
