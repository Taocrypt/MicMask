package com.taocrypt.micmask

import com.taocrypt.micmask.backup.BackupCodec
import com.taocrypt.micmask.backup.MiniJson
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupCodecTest {
    private fun tmp() = Files.createTempDirectory("bk").toFile()

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { z -> for ((n, b) in entries) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
        return bo.toByteArray()
    }

    private val goodManifest = """{"format":"micmask-backup","formatVersion":1,"appVersionName":"2.1.1","appVersionCode":182,"createdAt":"x","createdAtMs":1,"prefs":{},"roots":{}}""".toByteArray()

    @Test
    fun keyFilter() {
        // 用户设置进包
        for (k in listOf("voice", "user_presets_1", "user_presets_2", "repos", "repoUrl", "alias_atri48", "voiceOrder", "fx", "lang", "mode", "fold_vp", "link_code", "link_saved", "upd_mirrors", "lf_right", "ai_index_cap", "zyg_targets"))
            check(BackupCodec.keepPrefKey("micmask", k)) { "应备份 $k" }
        // 运行态 / 设备标识 / 缓存 / 迁移标记不进包
        for (k in listOf("_migrated", "routeMigrated", "cal_epoch", "consent_v", "gh_stars", "sponsors_json", "upd_mirror_cache", "self_ok", "link_dev_id", "bench_atri48", "slot_dismiss_home", "slot_seen", "shell_noroute", "shizuku_compat", "lf_x", "float_y", "ts_ok", "sfx_builtin_ver"))
            check(!BackupCodec.keepPrefKey("micmask", k)) { "不应备份 $k" }
        // 不认识的 prefs 文件（如 beacon，里面有安装 ID）整个不备份
        check(!BackupCodec.keepPrefKey("beacon", "iid"))
        check(!BackupCodec.keepPrefKey("beacon", "voice"))
    }

    @Test
    fun fileFilterExcludesModels() {
        check(BackupCodec.keepFile("sounds", "本地/掌声.pcm"))
        check(BackupCodec.keepFile("sounds", "效果包/我的音效.pcm"))
        check(!BackupCodec.keepFile("sounds", "效果包/大笑.pcm")) { "App 自带预设音效不进包" }
        check(BackupCodec.keepFile("voiceprint", "voiceprint.bin")) { "声纹数据 .bin 要备份" }
        check(BackupCodec.keepFile("voiceprint", "alkove-voiceprint.json"))
        check(BackupCodec.keepFile("tts_library", "index.tsv"))
        for (n in listOf("a.onnx", "x.pth", "y.index", "alkove-focus-1.alk", "t2s_shared.data", "libfoo.so"))
            check(!BackupCodec.keepFile("sounds", n)) { "模型 / 权重不进包：$n" }
        check(!BackupCodec.keepFile("models", "atri48_stream_qdq.onnx")) { "不认识的根（models）不进包" }
        check(!BackupCodec.keepFile("voiceprint", "voiceprint.bin.tmp"))
    }

    @Test
    fun pathTraversalRejected() {
        for (n in listOf("../evil", "files/sounds/../../x", "/etc/passwd", "files\\sounds\\x", "C:/x", "files/sounds/./a", "files/sounds//a", "files/sounds/a\u0000b"))
            check(BackupCodec.safeEntry(n) == null) { "应拒绝：$n" }
        check(BackupCodec.safeEntry("files/models/a.onnx") == null)
        check(BackupCodec.safeEntry("prefs/beacon.json") == null)
        check(BackupCodec.safeEntry("prefs/micmask.json") == BackupCodec.Entry.Prefs("micmask"))
        check(BackupCodec.safeEntry("files/sounds/本地/a.pcm") == BackupCodec.Entry.Data("sounds", "本地/a.pcm"))
        // 整包里带穿越条目：拒绝，且不在暂存目录外写任何东西
        val d = tmp()
        try {
            val st = File(d, "staging")
            val evil = zip("manifest.json" to goodManifest, "files/sounds/../../../pwned.txt" to "x".toByteArray())
            val r = runCatching { BackupCodec.unpack(ByteArrayInputStream(evil), st) }
            check(r.exceptionOrNull() is BackupCodec.BadBackup) { "穿越条目应抛 BadBackup：$r" }
            check(!File(d, "pwned.txt").exists() && !File(d.parentFile, "pwned.txt").exists())
            val evil2 = zip("manifest.json" to goodManifest, "/abs.txt" to "x".toByteArray())
            check(runCatching { BackupCodec.unpack(ByteArrayInputStream(evil2), File(d, "s2")) }.exceptionOrNull() is BackupCodec.BadBackup)
            // 缺 manifest / 不是本 App 的包
            check(runCatching { BackupCodec.unpack(ByteArrayInputStream(zip("a.txt" to byteArrayOf(1))), File(d, "s3")) }.exceptionOrNull() is BackupCodec.BadBackup)
            check(runCatching { BackupCodec.unpack(ByteArrayInputStream(zip("manifest.json" to """{"format":"other","formatVersion":1}""".toByteArray())), File(d, "s4")) }.exceptionOrNull() is BackupCodec.BadBackup)
        } finally { d.deleteRecursively() }
    }

    @Test
    fun roundTrip() {
        val d = tmp()
        try {
            val src = File(d, "src").apply { mkdirs() }
            fun f(rel: String, bytes: ByteArray) = File(src, rel).apply { parentFile.mkdirs(); writeBytes(bytes) }
            val files = listOf(
                BackupCodec.FileItem("sounds", "本地/掌声 (2).pcm", f("sounds/本地/掌声 (2).pcm", ByteArray(5000) { (it * 7).toByte() })),
                BackupCodec.FileItem("sounds", "效果包/大笑.pcm", f("sounds/效果包/大笑.pcm", ByteArray(10))),
                BackupCodec.FileItem("sounds", "效果包/stray.onnx", f("sounds/效果包/stray.onnx", ByteArray(10))),
                BackupCodec.FileItem("voiceprint", "voiceprint.bin", f("voiceprint/voiceprint.bin", ByteArray(800) { it.toByte() })),
                BackupCodec.FileItem("tts_library", "index.tsv", f("tts_library/index.tsv", "a.wav\t3\t1700000000000\tjoy\t你好\n".toByteArray())),
            )
            val presets = """[{"name":"萝莉","mode":2,"semis":4.5,"fx":[0,1]},{"name":"大叔\"x\"","mode":1,"semis":-3,"fx":[]}]"""
            val main = mapOf<String, Any?>(
                "user_presets_2" to presets, "repos" to """[{"url":"https://a.example/r.json","name":"A","on":true}]""",
                "ai_gain" to 1.25f, "threads" to 4, "upd_auto" to false, "big" to 1234567890123L, "zyg_targets" to setOf("com.tencent.mobileqq", "com.a"),
                "multi" to "第一行\n\t第二行 \\ \u0001", "_migrated" to true, "link_dev_id" to "deadbeef", "bench_atri48" to "x", "nul" to null,
            )
            val live = mapOf<String, Any?>("voice" to "myvoice", "alias_myvoice" to "我的声音", "self_ok" to true, "aec" to true)
            val ui = mapOf<String, Any?>("lang" to 1, "mode" to 2, "fold_vp" to true)
            val bo = ByteArrayOutputStream()
            val m = BackupCodec.pack(bo, "2.1.1", 182, 1764800000000, "2026-12-04T00:30:00+08:00",
                mapOf("micmask" to main, "live" to live, "ui" to ui, "beacon" to mapOf("iid" to "SECRET")), files)
            check(m.prefs == mapOf("micmask" to 8, "live" to 3, "ui" to 3)) { "键数：${m.prefs}" }
            check(m.roots.keys == BackupCodec.ROOTS.toSet() && m.roots["sounds"]!!.files == 1) { "根：${m.roots.mapValues { it.value.files }}" }
            check(m.counts["userPresets"] == 2 && m.counts["repos"] == 1 && m.counts["voiceAliases"] == 1) { "计数：${m.counts}" }
            // zip 里不能有排除项
            val names = ZipInputStream(ByteArrayInputStream(bo.toByteArray())).use { z -> generateSequence { z.nextEntry?.name }.toList() }
            check(names.first() == "manifest.json")
            check(names.none { it.endsWith(".onnx") || it.contains("大笑") || it.contains("beacon") }) { "包里有排除项：$names" }
            val raw = String(bo.toByteArray(), Charsets.ISO_8859_1)
            check(!raw.contains("SECRET") && !raw.contains("deadbeef"))

            val st = File(d, "staging")
            val u = BackupCodec.unpack(ByteArrayInputStream(bo.toByteArray()), st)
            check(u.manifest.appVersionCode == 182L && u.manifest.appVersionName == "2.1.1" && u.manifest.createdAtMs == 1764800000000)
            check(u.manifest.counts == m.counts)
            val exp = main.filterKeys { BackupCodec.keepPrefKey("micmask", it) }.filterValues { it != null }
            check(u.prefs["micmask"] == exp) { "micmask 往返不一致：${u.prefs["micmask"]} vs $exp" }
            check(u.prefs["micmask"]!!["ai_gain"] is Float && u.prefs["micmask"]!!["big"] is Long && u.prefs["micmask"]!!["threads"] is Int)
            check(u.prefs["live"] == mapOf("voice" to "myvoice", "alias_myvoice" to "我的声音", "aec" to true))
            check(u.prefs["ui"] == ui)
            check(u.files["sounds"] == listOf("本地/掌声 (2).pcm"))
            for (fi in files.filter { BackupCodec.keepFile(it.root, it.rel) })
                check(File(st, "${fi.root}/${fi.rel}").readBytes().contentEquals(fi.file.readBytes())) { "文件往返不一致：${fi.rel}" }
            println("BackupCodec: key filter, model exclusion, traversal rejection and round trip passed (${bo.size()} bytes).")
        } finally { d.deleteRecursively() }
    }

    @Test
    fun unknownStuffIgnored() {
        val d = tmp()
        try {
            // 更新版本的包：manifest 多字段、多一个 prefs 文件、多一个根、类型不认识的键 —— 都忽略，不崩
            val man = """{"format":"micmask-backup","formatVersion":9,"appVersionName":"9.0","appVersionCode":999,"createdAt":"t","createdAtMs":5,"newField":{"a":[1,2,{"b":null}]},"prefs":{"micmask":3},"roots":{"sounds":{"files":0,"bytes":0},"future":{"files":1,"bytes":1}}}"""
            val prefs = """{"voice":{"t":"s","v":"v1"},"weird":{"t":"double","v":"1.0"},"badint":{"t":"i","v":"abc"},"_migrated":{"t":"b","v":"true"},"ok":{"t":"ss","v":["a","b"]}}"""
            val z = zip("manifest.json" to man.toByteArray(), "prefs/micmask.json" to prefs.toByteArray(), "prefs/future.json" to "{}".toByteArray(),
                "files/future/x.bin" to byteArrayOf(1), "extra/readme.txt" to byteArrayOf(2), "files/sounds/本地/a.pcm" to byteArrayOf(3, 4))
            val u = BackupCodec.unpack(ByteArrayInputStream(z), File(d, "s"))
            check(u.manifest.formatVersion == 9 && u.manifest.appVersionCode == 999L)
            check(u.manifest.roots.keys == setOf("sounds"))
            check(u.prefs.keys == setOf("micmask") && u.prefs["micmask"] == mapOf("voice" to "v1", "ok" to setOf("a", "b"))) { "${u.prefs}" }
            check(u.ignored == 3) { "ignored=${u.ignored}" }
            check(MiniJson.parse("""{"a":"\u4e2d\n","b":[true,false,null,-1.5e2]}""") == mapOf("a" to "中\n", "b" to listOf(true, false, null, -150.0)))
        } finally { d.deleteRecursively() }
    }
}
