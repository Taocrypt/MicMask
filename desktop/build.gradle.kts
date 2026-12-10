// MicMask 电脑版（Windows / Linux）：Compose Desktop + Kotlin/JVM，界面用 miuix（官方支持 Desktop，与手机版同一套视觉）。
// Windows：packageReleaseMsi / packageReleaseExe；Linux：packageReleaseAppImageFile（单文件）、packageReleaseDeb / packageReleaseRpm。
// 自测：装好后 MicMask.exe --smoke（或 ./gradlew runReleaseDistributable --args=--smoke）。
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.util.concurrent.TimeUnit
// 构建脚本里写全名 java.util.zip.… 会被解析成 java { } 扩展（Unresolved reference 'util'，CI 46667866247），所以用 import
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
    id("org.jetbrains.compose") version "1.12.2"
}

// Explicit -PappVersion wins, then MICMASK_APP_VERSION, then the repository's appVersionDefault.
val requestedAppVersion = (findProperty("appVersion") as? String)?.takeIf { it.isNotBlank() }
    ?: System.getenv("MICMASK_APP_VERSION")?.takeIf { it.isNotBlank() }
    ?: (findProperty("appVersionDefault") as? String)?.takeIf { it.isNotBlank() }
val appVersion = (requestedAppVersion ?: "0.1.0-dev").removePrefix("win-v").removePrefix("v")
val diagnosticBuild = (findProperty("diagnosticBuild") as? String)?.toBoolean() ?: false
// Allows one-off diagnostic builds to keep all Gradle outputs away from the normal build tree.
(findProperty("isolatedBuildDir") as? String)?.takeIf { it.isNotBlank() }?.let { layout.buildDirectory.set(file(it)) }
/**
 * MSI/EXE 的数字版本（Windows Installer 只认 MAJOR.MINOR.BUILD：0–255 / 0–255 / 0–65535，且只比前三段）。
 * 旧做法只取「0.1.0」：alpha.1、alpha.2、所有 dev 构建都是 0.1.0，jpackage 的 ProductCode 又由名称 + 版本算出，
 * 于是各版 ProductCode 相同 → Windows Installer 认为「同一产品已安装」（错误 1638），新版根本装不上。
 * 现在把预发布阶段编进 BUILD，保证每个版本不同且单调递增：
 *   BUILD = PATCH×1000 + 阶段基数 + 序号；dev 0（序号 1–99 循环）/ alpha 100 / beta 300 / rc 500（序号 0–199）/ 正式 900
 *   例：0.1.0-alpha.3 → 0.1.103，0.1.0-rc.1 → 0.1.501，0.1.0 → 0.1.900，0.1.1-alpha.1 → 0.1.1101，0.1.0-dev.15 → 0.1.15
 * 都大于 alpha.1 / alpha.2 实际写入的 0.1.0，所以已装这两版的用户直接装新版即可升级（旧版被 MajorUpgrade 自动卸载）。
 * 显示版本（关于页、日志、Beacon）仍是 appVersion（如 0.1.0-alpha.3）；「应用和功能」里显示的是这个数字版本。
 * 需要时可用 -PmsiVersion=x.y.z 强制指定。
 */
fun msiVersionOf(v: String): String {
    val m = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)(?:-([A-Za-z]+)[.-]?(\\d+)?)?").find(v) ?: return "0.1.0"
    val (maj, min, pat) = m.groupValues.drop(1).take(3).map { it.toInt() }
    val stage = m.groupValues[4].lowercase()
    val n = m.groupValues[5].toIntOrNull()
    require(maj <= 255 && min <= 255 && pat <= 64) { "版本 $v 超出 MSI 版本范围（MAJOR/MINOR ≤ 255，PATCH ≤ 64）" }
    val build = pat * 1000 + when (stage) {
        "" -> 900
        "alpha", "a" -> 100 + (n ?: 0).also { require(it <= 199) { "alpha 序号 ≤ 199" } }
        "beta", "b" -> 300 + (n ?: 0).also { require(it <= 199) { "beta 序号 ≤ 199" } }
        "rc" -> 500 + (n ?: 0).also { require(it <= 199) { "rc 序号 ≤ 199" } }
        else -> if (n == null) 0 else (n - 1).mod(99) + 1   // dev / 其它：1–99 循环（只用于分支测试构建）
    }
    return "$maj.$min.$build"
}
val pkgVersion = (findProperty("msiVersion") as String?)?.takeIf { it.isNotBlank() } ?: msiVersionOf(appVersion)

// JDK 21：miuix 0.9.x 的 class 文件是 Java 21（版本 65），用 17 运行会在加载主题时 UnsupportedClassVersionError。
// 打包用的 jlink/jpackage 也取这个工具链的 JDK（CI 里 setup-java 21）。
kotlin { jvmToolchain(21) }

// ---------------------------------------------------------------- 与手机端共享的传音协议源码
// 这些文件是纯 Kotlin（不依赖 Android），原件在 app/src/main/kotlin/com/taocrypt/micmask/link/，构建时原样复制过来编译；
// 改协议只改 app/ 里的原件。后续 KMP 改造时搬进 shared 模块。
val linkShared = listOf("MicYouWire.kt", "LinkNet.kt", "MmLinkCrypto.kt", "MmLinkProto.kt", "MmLinkOpus.kt", "MmLinkNet.kt")
val linkSharedDir = layout.buildDirectory.dir("generated/linkShared/kotlin")
val syncLinkShared = tasks.register<Sync>("syncLinkShared") {
    from(rootDir.resolve("../app/src/main/kotlin/com/taocrypt/micmask/link")) { include(linkShared) }
    into(linkSharedDir.map { it.dir("com/taocrypt/micmask/link") })
}

// ---------------------------------------------------------------- 构建信息（版本号、Beacon 配置）
// Beacon 地址/密钥只从环境变量读（CI secrets），为空时电脑版的统计/公告/赞赏墙整体关闭；开源仓库里不放密钥。
val buildInfoDir = layout.buildDirectory.dir("generated/buildInfo/kotlin")
val genBuildInfo = tasks.register("genBuildInfo") {
    val out = buildInfoDir
    val v = appVersion
    // 也可以用 -PbeaconUrl= / -PbeaconAppId= / -PbeaconKey= 传（本地构建测试用），环境变量优先
    val prop = { k: String -> (findProperty(k) as String?) ?: "" }
    val env = { k: String -> (System.getenv(k)?.takeIf { it.isNotBlank() } ?: prop(mapOf("BEACON_URL" to "beaconUrl", "BEACON_APP_ID" to "beaconAppId", "BEACON_KEY" to "beaconKey")[k] ?: "")).replace("\"", "").replace("$", "").trim() }
    val bUrl = env("BEACON_URL"); val bApp = env("BEACON_APP_ID"); val bKey = env("BEACON_KEY")
    inputs.property("v", v); inputs.property("b", "$bUrl|$bApp|${bKey.length}"); inputs.property("diagnosticBuild", diagnosticBuild)
    outputs.dir(out)
    doLast {
        val f = out.get().asFile.resolve("com/taocrypt/micmask/desktop/BuildInfo.kt")
        f.parentFile.mkdirs()
        f.writeText("""
            |package com.taocrypt.micmask.desktop
            |
            |/** 构建时生成，勿手改 */
            |object BuildInfo {
            |    const val VERSION = "$v"
            |    const val DIAGNOSTIC_BUILD = $diagnosticBuild
            |    const val BEACON_URL = "$bUrl"
            |    const val BEACON_APP_ID = "$bApp"
            |    const val BEACON_KEY = "$bKey"
            |}
            |""".trimMargin())
    }
}

// ---------------------------------------------------------------- JNA 本地库随安装包分发
// JNA 默认每次启动把 jnidispatch.dll 解压到 %TEMP% 的新文件再加载；新文件每次都会被 Windows Defender 等完整扫描（未签名时更慢）。
// 这里构建时从 JNA jar 原样取出放进 app 资源目录（resources/windows → 安装后 app\resources\jnidispatch.dll），
// 启动时 main() 设 jna.boot.library.path 指向它（与 jar 同版本，JNA 会校验版本）。
val jnaDispatch = tasks.register<Copy>("jnaDispatch") {
    val jar = configurations.named("runtimeClasspath").map { c -> c.files.first { it.name.matches(Regex("jna-\\d.*\\.jar")) } }
    from(jar.map { zipTree(it) }) { include("com/sun/jna/win32-x86-64/jnidispatch.dll"); eachFile { path = name } }
    includeEmptyDirs = false
    into(layout.projectDirectory.dir("resources/windows"))
}
if (System.getProperty("os.name").startsWith("Windows")) {
    tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(jnaDispatch) }
}

// ---------------------------------------------------------------- MSI：沿用上次自选安装目录
// packaging/wix/main.wxs = jpackage（JDK 21）默认模板 + 读写安装目录的一段（说明见文件头）。Compose 没有暴露 --resource-dir 配置：
// 它总在 freeArgs 之后再传自己的 --resource-dir（build/compose/tmp/resources，执行前先清空，Windows 上一直是空目录），
// jpackage 取最后一个，所以之前用 freeArgs 追加的覆盖从没生效（CI 46282863959 升级测试 G/I/J：MSI 日志里没有 MM_PREV_DIR / MmDirFrom*）。
// 现在用反射把该任务私有的 jpackageResources 换成本任务自己的目录；Compose 先清空它再拼参数，两次都会读这个 Provider，
// 每次读时把 packaging/wix 补进去（清空后拼参数那次补上的就是 jpackage 用到的）。
val wixSrc = layout.projectDirectory.dir("packaging/wix").asFile
tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
    if (name.startsWith("package") && (name.endsWith("Msi") || name.endsWith("Exe"))) {
        inputs.dir(wixSrc)
        val resDir = layout.buildDirectory.dir("compose/tmp/wix-resources-$name")
        val withWix: Provider<Directory> = resDir.map { d -> d.also { val o = it.asFile; o.mkdirs(); wixSrc.listFiles()?.filter { f -> f.isFile }?.forEach { f -> f.copyTo(File(o, f.name), overwrite = true) } } }
        val fld = org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask::class.java.getDeclaredField("jpackageResources")
        fld.isAccessible = true
        fld.set(this, withWix)
        doFirst { println("[WiX] $name 资源目录 ${resDir.get().asFile}（${wixSrc.list()?.joinToString()}）") }
    }
}

// ---------------------------------------------------------------- 安装包瘦身（alpha.6 之后的版本；在 AppCDS 训练之前做，训练 / dump 用的就是瘦身后的文件）
// 调查见交接 desk-size-report：alpha.6 安装包 68.2 MB。这里做报告建议 1b / 3 / 4（1a 的 LZX 压缩在 packaging/wix/main.wxs 的 <Media>）：
//   1) 运行时：删 UCRT 转发库（api-ms-win-*.dll、ucrtbase.dll）—— JDK 21 只支持 Win10+，UCRT 是系统组件，且 Win10 起总是加载系统目录那份；
//      删 lib\jvm.lib（JNI 链接用的导入库，运行时不用）。msvcp140 / vcruntime140* 不是系统自带，保留
//   2) jar：去掉 JNA 自带的其它平台本地库（只留 win32-x86-64 兜底；实际从 app\resources\jnidispatch.dll 加载，见 jnaDispatch）
//   3) jar 改为不压缩存储（STORED）：jar 里的 deflate 让 MSI 再也压不动；改存储后交给 MSI 整体（LZX）压缩，安装包更小，类加载也不用解压。
//      必须在 AppCDS 之前：存档会校验 jar 的大小 / 修改时间
// -PslimImage=false 关闭。只在走 createReleaseDistributable（--app-image）这条路时生效（Windows + appCds，CI 就是这样）。
val slimImage = (findProperty("slimImage") as String?)?.toBoolean() ?: true
fun slimAppImage(dist: File, say: (String) -> Unit) {
    val exe = dist.walkTopDown().firstOrNull { it.name == "MicMask.exe" } ?: run { say("没找到 MicMask.exe，跳过"); return }
    val root = exe.parentFile
    val rt = root.resolve("runtime")
    if (rt.isDirectory) {
        val dead = Regex("api-ms-win-.*\\.dll|ucrtbase\\.dll", RegexOption.IGNORE_CASE)
        val gone = rt.resolve("bin").listFiles().orEmpty().filter { it.isFile && dead.matches(it.name) } + listOf(rt.resolve("lib/jvm.lib")).filter { it.isFile }
        val kb = gone.sumOf { it.length() } / 1024
        gone.forEach { check(it.delete()) { "删不掉 $it" } }
        say("运行时：删除 ${gone.size} 个文件（UCRT 转发库 + jvm.lib），$kb KB")
    }
    val drop = Regex("^com/sun/jna/(?!win32-x86-64/)[^/]+/[^/]*jnidispatch[^/]*$")
    for (jar in root.resolve("app").listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".jar") }) {
        val before = jar.length()
        val tmp = File(jar.path + ".tmp")
        var dropped = 0; var n = 0
        ZipFile(jar).use { zin ->
            ZipOutputStream(tmp.outputStream().buffered()).use { zout ->
                for (e in zin.entries().asSequence()) {
                    if (drop.matches(e.name)) { dropped++; continue }
                    val b = if (e.isDirectory) ByteArray(0) else zin.getInputStream(e).use { it.readBytes() }
                    val ne = ZipEntry(e.name).apply {
                        method = ZipEntry.STORED
                        size = b.size.toLong(); compressedSize = size
                        crc = CRC32().apply { update(b) }.value
                        time = e.time
                    }
                    zout.putNextEntry(ne); zout.write(b); zout.closeEntry(); n++
                }
            }
        }
        check(jar.delete() && tmp.renameTo(jar)) { "替换 ${jar.name} 失败" }
        say("${jar.name}：去掉 JNA 其它平台本地库 $dropped 个，$n 条改为不压缩存储，${before / 1024} KB → ${jar.length() / 1024} KB")
    }
}

// ---------------------------------------------------------------- 冷启动加速：AppCDS（静态存档）
// 精简运行时（jlink --strip-native-commands，没有 bin\java.exe）不带 JDK 默认 CDS 存档，jlink 的 --generate-cds-archive 也因此用不了
// （CI 46280950145：Cannot find java executable）。所以在 createReleaseDistributable 之后用安装目录里的 MicMask.exe 自己做静态 AppCDS：
//   1) JAVA_TOOL_OPTIONS=-XX:DumpLoadedClassList 跑 --startup-probe（开窗口、首帧后退出）→ 启动用到的类清单；
//   2) -Xshare:dump -XX:SharedClassListFile -XX:SharedArchiveFile → app\micmask.jsa（JDK 类 + 本程序与依赖库的类，一个存档）；
//   3) 不带 / 带存档（-Xshare:on，映射失败会直接启动失败，便于判断）各跑 3 次首帧取中位数，快 ≥3% 才在 MicMask.cfg 里加
//      -XX:SharedArchiveFile=$APPDIR\micmask.jsa，否则删掉存档、不启用。运行时用默认 -Xshare:auto：校验不过就不用存档，不会启动失败。
//   JDK 20+ 允许 jar 换目录（JDK-8279366），装到别的目录也能映射（CI 在 MSI 解包目录再验一次）。安装目录不可写，所以只能构建期生成。
// 结果写 build/compose/appcds.txt（CI 打印）。-PappCds=false 关闭。
val appCds = (findProperty("appCds") as String?)?.toBoolean() ?: true
/** alpha.6 之后：存档不打进安装包，安装时生成（见下方「启用 AppCDS」分支与 main.wxs 的 MmGenCds） */
val appCdsAtInstall = (findProperty("appCdsAtInstall") as String?)?.toBoolean() ?: true
val isWindowsHost = System.getProperty("os.name").startsWith("Windows")
val linuxAppResources = layout.buildDirectory.dir("linux-app-resources")
val prepareLinuxAppResources = tasks.register("prepareLinuxAppResources") {
    outputs.dir(linuxAppResources)
    doLast { linuxAppResources.get().asFile.mkdirs() }
}
if (!isWindowsHost) tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(prepareLinuxAppResources) }
tasks.matching { it.name == "createReleaseDistributable" }.configureEach {
    doLast {
        if (slimImage && isWindowsHost) {
            val d = (this as org.jetbrains.compose.desktop.application.tasks.AbstractJvmToolOperationTask).destinationDir.get().asFile
            slimAppImage(d) { println("[Slim] $it") }
        }
        if (!appCds || !isWindowsHost) return@doLast
        val report = layout.buildDirectory.file("compose/appcds.txt").get().asFile
        val lines = ArrayList<String>()
        fun say(s: String) { println("[AppCDS] $s"); lines += s }
        fun done() { report.writeText(lines.joinToString("\n")) }
        val dist = (this as org.jetbrains.compose.desktop.application.tasks.AbstractJvmToolOperationTask).destinationDir.get().asFile
        val exe = dist.walkTopDown().firstOrNull { it.name == "MicMask.exe" }
        val cfg = dist.walkTopDown().firstOrNull { it.name == "MicMask.cfg" }
        if (exe == null || cfg == null) { say("没找到 MicMask.exe / MicMask.cfg，跳过"); done(); return@doLast }
        val jsa = File(cfg.parentFile, "micmask.jsa")
        val lst = File(temporaryDir, "classes.lst")
        fun run(tag: String, toolOpts: String?, vararg args: String): Pair<Int, File> {
            val out = File(temporaryDir, "probe-$tag.txt").apply { delete() }
            val pb = ProcessBuilder(listOf(exe.absolutePath) + args.map { it.replace("{out}", out.absolutePath) }).redirectErrorStream(true)
                .redirectOutput(File(temporaryDir, "probe-$tag.log"))
            if (toolOpts != null) pb.environment()["JAVA_TOOL_OPTIONS"] = toolOpts else pb.environment().remove("JAVA_TOOL_OPTIONS")
            val p = pb.start()
            if (!p.waitFor(150, TimeUnit.SECONDS)) { p.destroyForcibly(); say("$tag：超时"); return -1 to out }
            return p.exitValue() to out
        }
        fun probe(tag: String, toolOpts: String?): Long? {
            val (code, out) = run(tag, toolOpts, "--startup-probe={out}")
            val ms = out.takeIf { it.isFile }?.readText()?.let { Regex("firstFrame=(\\d+)").find(it)?.groupValues?.get(1)?.toLongOrNull() }
            if (ms == null) say("$tag：没有首帧结果（退出码 $code，日志 probe-$tag.log）")
            return ms
        }
        fun median(tag: String, toolOpts: String?): Long? {
            val r = (1..3).mapNotNull { probe("$tag$it", toolOpts) }
            say("$tag 首帧（从 JVM 启动）：$r ms")
            return if (r.size < 3) null else r.sorted()[1]
        }
        jsa.delete(); lst.delete()
        probe("warmup", null)
        // 标签只用 ASCII：它是 --startup-probe 文件名的一部分，中文参数经 jpackage 启动器（Cp1252）传进来变成问号，结果文件写不出来（CI 46282863959）
        val off = median("nocds", null)
        probe("classlist", "-XX:DumpLoadedClassList=${lst.absolutePath}")
        if (!lst.isFile || lst.length() == 0L) { say("没生成类清单，不启用 AppCDS"); done(); return@doLast }
        val (dc, _) = run("dump", "-Xshare:dump -XX:SharedClassListFile=${lst.absolutePath} -XX:SharedArchiveFile=${jsa.absolutePath}")
        say("类清单 ${lst.readLines().count { !it.startsWith("#") }} 个类；dump 退出码 $dc")
        if (!jsa.isFile) { say("dump 没生成存档，不启用 AppCDS（日志 probe-dump.log）"); done(); return@doLast }
        say("AppCDS 存档 ${jsa.length() / 1048576} MB")
        val on = median("cds", "-Xshare:on -XX:SharedArchiveFile=${jsa.absolutePath}")
        if (on != null && off != null && on <= off * 0.97) {
            val t = cfg.readLines().toMutableList()
            val i = t.indexOfFirst { it.trim() == "[JavaOptions]" }
            if (i >= 0) { t.add(i + 1, "java-options=-XX:SharedArchiveFile=\$APPDIR\\micmask.jsa"); cfg.writeText(t.joinToString("\r\n") + "\r\n") }
            say("启用 AppCDS：首帧中位数 $off → $on ms")
            if (appCdsAtInstall) {
                // 存档不进安装包（alpha.6 里它占约 12.8 MB）：带上类清单 + MicMaskCds.exe（同一个 jpackage 启动器，读 app\MicMaskCds.cfg），
                // 安装时由 MSI 自定义动作运行它在安装目录生成 app\micmask.jsa（packaging/wix/main.wxs 的 MmGenCds；卸载时 MmCdsCleanup 删除）。
                // dump 用的 cfg = 主 cfg 去掉 SharedArchiveFile、加三行：GC / -Xmx 等参数与运行时完全一致（压缩指针模式要匹配，否则存档被拒用）。
                // 用独立启动器而不是 JAVA_TOOL_OPTIONS：Program Files 路径带空格，$APPDIR 由启动器展开，不用操心引号。
                // 生成失败 / 被拦时主程序默认 -Xshare:auto 静默不用存档（启动约 1.3 s），不会起不来。
                lst.copyTo(File(cfg.parentFile, "micmask.classlist"), overwrite = true)
                exe.copyTo(File(exe.parentFile, "MicMaskCds.exe"), overwrite = true)
                val d = cfg.readLines().filterNot { it.contains("SharedArchiveFile") }.toMutableList()
                val k = d.indexOfFirst { it.trim() == "[JavaOptions]" }
                d.addAll(k + 1, listOf(
                    "java-options=-Xshare:dump",
                    "java-options=-XX:SharedClassListFile=\$APPDIR\\micmask.classlist",
                    "java-options=-XX:SharedArchiveFile=\$APPDIR\\micmask.jsa",
                ))
                File(cfg.parentFile, "MicMaskCds.cfg").writeText(d.joinToString("\r\n") + "\r\n")
                val mb = jsa.length() / 1048576
                jsa.delete()
                say("存档改为安装时生成：包里不带 ${mb} MB 的 micmask.jsa，改带类清单 + MicMaskCds.exe（-PappCdsAtInstall=false 恢复打进包里）")
            }
        } else {
            jsa.delete()
            say("不启用 AppCDS（${if (on == null) "带存档启动失败或无结果" else "没有变快：$off → $on ms"}）")
        }
        done()
    }
}

// Compose 在 Windows 上打 MSI / EXE 不经过 createReleaseDistributable（jpackage 直接用运行时 + jar 现搭镜像），上面的训练钩子根本不会跑
// （CI 46281737683 日志里没有任何 [AppCDS] 行）。所以 Windows 上让 packageReleaseMsi / packageReleaseExe 改用 --app-image：
// 先 createReleaseDistributable（含 AppCDS 训练、写 cfg），再把这份镜像原样装进安装包 —— 训练用的 jar 与装进去的是同一批文件。
if (appCds && isWindowsHost) {
    tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
        if (name == "packageReleaseMsi" || name == "packageReleaseExe") {
            val dist = project.tasks.named<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>("createReleaseDistributable")
            dependsOn(dist)
            appImage.set(dist.flatMap { d -> d.destinationDir.dir(d.packageName) })
        }
    }
}

tasks.register("printVersions") { doLast { println("appVersion=$appVersion"); println("msiVersion=$pkgVersion") } }

sourceSets.main {
    kotlin.srcDir(linkSharedDir)
    // Tailscale 插件的 Kotlin 加载器（下载 / 校验 / JNI 声明，纯 JVM），原件在 plugins/tailscale/kotlin，原样编译；插件库本身在线下载、不打包
    kotlin.srcDir(rootDir.resolve("../plugins/tailscale/kotlin"))
    kotlin.srcDir(buildInfoDir)
}
tasks.named("compileKotlin") { dependsOn(syncLinkShared, genBuildInfo) }

dependencies {
    // Skia 本地库只带一种：在 Windows 上构建（CI）固定 x64，不随 arm64 等其它平台打包；其它系统（本地开发/自测）用当前平台
    implementation(if (System.getProperty("os.name").startsWith("Windows")) "org.jetbrains.compose.desktop:desktop-jvm-windows-x64:1.12.2" else compose.desktop.currentOs)
    implementation("top.yukonga.miuix.kmp:miuix-ui:0.9.4")
    implementation("top.yukonga.miuix.kmp:miuix-preference:0.9.4")
    implementation("top.yukonga.miuix.kmp:miuix-icons:0.9.4")
    // Opus（与手机端同一版本，BSD-3-Clause）
    implementation("io.github.jaredmdobson:concentus:1.0.2")
    // mDNS 发现/广播 _micmask._tcp（Apache-2.0）
    implementation("org.jmdns:jmdns:3.6.5")
    // JSON（GitHub Release / Beacon 解析；Public Domain）
    implementation("org.json:json:20260814")
    // JNA：调 native 音频库 mmaudio.dll（WASAPI / 按进程抓声音；Apache-2.0 / LGPL-2.1 双许可，取 Apache-2.0）
    implementation("net.java.dev.jna:jna:5.15.0")
    // 二维码生成（Nayuki QR Code generator，MIT，单文件无依赖）
    implementation("io.nayuki:qrcodegen:1.8.0")
    testImplementation(kotlin("test-junit"))
}

compose.desktop {
    application {
        mainClass = "com.taocrypt.micmask.desktop.MainKt"
        javaHome = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }.get().metadata.installationPath.asFile.absolutePath
        // 内存参数（取舍见 CHANGELOG / 交接报告；CI 的「内存对比」步骤会改 MicMask.cfg 逐项对比）：
        //   SerialGC：单线程收集器，元数据和 GC 线程开销最小；堆只有几十 MB，年轻代停顿 1–3 ms，远小于 50 ms 的声卡缓冲
        //   -Xms16m + Min/MaxHeapFreeRatio：堆从小起步，空闲多时 GC 后把已提交的堆还给系统（关到托盘后 System.gc() 一次就回缩）
        //   -Xmx256m：上限（实测峰值远低于此）；MaxMetaspaceSize 192m 防类元数据失控，ReservedCodeCacheSize 64m / CICompilerCount 2 少占编译器内存
        //   不用 TieredStopAtLevel=1：只用 C1 时纯 Java 的 Opus（Concentus）慢一截（自测 opus-bench 对比），音频优先
        //   -XX:-UsePerfData：不建 hsperfdata 共享内存文件
        jvmArgs += listOf(
            "-Dfile.encoding=UTF-8", "-Dsun.stdout.encoding=UTF-8",
            "-XX:+UseSerialGC", "-Xms16m", "-Xmx256m", "-XX:MinHeapFreeRatio=10", "-XX:MaxHeapFreeRatio=30",
            "-XX:MaxMetaspaceSize=192m", "-XX:ReservedCodeCacheSize=64m", "-XX:CICompilerCount=2", "-XX:-UsePerfData",
        )
        // release 构建（packageReleaseMsi/Exe）开 ProGuard：只摇树、不混淆（日志/崩溃栈可读，反射安全），规则见 proguard-rules.pro
        buildTypes.release.proguard {
            isEnabled.set(true)
            obfuscate.set(false)
            optimize.set(true)
            joinOutputJars.set(true)
            configurationFiles.from(project.file("proguard-rules.pro"))
        }
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe, TargetFormat.AppImage, TargetFormat.Deb, TargetFormat.Rpm)
            packageName = "MicMask"
            packageVersion = pkgVersion   // MSI/EXE 数字版本，见 msiVersionOf；显示版本是 appVersion
            // MSI 元数据只用 ASCII：JDK 21 的 jpackage 用 en-us（代码页 1252）跑 WiX light，中文会报 LGHT0311 打包失败
            description = "MicMask desktop audio companion for the MicMask phone app"
            vendor = "Taocrypt"
            copyright = "Copyright (C) 2026 Taocrypt. GPL-3.0"
            licenseFile.set(rootDir.resolve("../LICENSE"))
            // 打进安装目录的附带文件：windows/vbcable/VBCABLE_Driver_Pack46.zip（CI 从 vb-audio.com 官方下载、校验 sha256 后原样放入）
            if (isWindowsHost) appResourcesRootDir.set(layout.projectDirectory.dir("resources"))
            else appResourcesRootDir.set(linuxAppResources)
            // jlink 只带需要的 JDK 模块（jdeps 结果 + 反射/服务加载/TLS 需要的）。改依赖或用到新 JDK API 时，
            // 先跑 ./gradlew suggestRuntimeModules，再在装好的程序上跑 MicMask.exe --smoke（CI 每次都跑）确认。
            //   java.desktop     AWT/Swing（Compose 窗口）、javax.sound（声卡）、ImageIO（图标）
            //   jdk.unsupported  sun.misc.Unsafe（coroutines、Skiko、Compose 用）
            //   jdk.crypto.ec    SunEC：HTTPS（更新检查、Beacon）的 ECDHE/X25519 握手和 ECDSA 证书；缺了 TLS 握手失败
            //   jdk.charsets     GBK/GB18030 等扩展字符集（中文 Windows 的 native.encoding、安装器输出）
            //   java.instrument / java.management  coroutines 调试探针、Compose/Skiko 可选引用，体积很小，留着防 NoClassDefFoundError
            //   java.naming / java.logging          JmDNS / slf4j 兜底（体积很小）
            //   jdk.zipfs        ZipFileSystem（VB-CABLE 包解压兜底）
            //   jdk.accessibility  Windows 读屏桥（无障碍）
            // 没带 jdk.localedata：界面文字由 Skia 排版、时间只用 LocalTime.toString()，不依赖 CLDR 本地化数据。
            modules(
                "java.desktop", "jdk.unsupported", "jdk.crypto.ec", "jdk.charsets",
                "java.instrument", "java.management", "java.naming", "java.logging",
                "jdk.zipfs", "jdk.accessibility",
            )
            windows {
                iconFile.set(layout.projectDirectory.file("packaging/micmask.ico"))
                menuGroup = "MicMask"
                shortcut = true
                dirChooser = true
                perUserInstall = false
                // 固定 upgradeUuid（alpha.1 起一直是这个值，切勿改）：新版 MSI 用 MajorUpgrade 自动卸载旧版，不会装出两份
                upgradeUuid = "6f1b8f3e-4a52-4c1e-9d77-3b2a7d0c5e11"
                msiPackageVersion = pkgVersion
                exePackageVersion = pkgVersion
            }
            linux {
                packageName = "micmask"
                shortcut = true
                menuGroup = "Utility"
                appCategory = "AudioVideo"
                rpmLicenseType = "GPL-3.0-only"
                iconFile.set(layout.projectDirectory.file("src/main/resources/micmask.png"))
            }
        }
    }
}

// Compose supplies packageAppImage / packageReleaseAppImage app-image inputs; wrap each as a single-file AppImage.
val linuxAppImageArch = when (System.getProperty("os.arch").lowercase()) {
    "amd64", "x86_64" -> "x86_64"
    "aarch64", "arm64" -> "aarch64"
    else -> throw GradleException("Unsupported Linux AppImage architecture: ${System.getProperty("os.arch")}")
}
fun registerSingleFileAppImage(taskName: String, dependency: String, buildTypeDir: String) {
    tasks.register(taskName) {
        group = "distribution"
        description = "Build a single-file $linuxAppImageArch AppImage from the Compose Desktop app image"
        dependsOn(dependency)
        val sourceImage = layout.buildDirectory.dir("compose/binaries/$buildTypeDir/app/MicMask")
        val outputFile = layout.buildDirectory.file("compose/binaries/$buildTypeDir/app/MicMask-$appVersion-$linuxAppImageArch.AppImage")
        val toolCache = layout.buildDirectory.file("appimage-tools/appimagetool-$linuxAppImageArch.AppImage")
        val packagingScript = layout.projectDirectory.file("packaging/build-appimage.sh")
        inputs.dir(sourceImage)
        inputs.file(packagingScript)
        inputs.property("appVersion", appVersion)
        inputs.property("appImageArch", linuxAppImageArch)
        inputs.property("appImageTool", System.getenv("APPIMAGETOOL") ?: "official-continuous")
        outputs.file(outputFile)
        doLast {
            val process = ProcessBuilder(
                "bash",
                packagingScript.asFile.absolutePath,
                sourceImage.get().asFile.absolutePath,
                outputFile.get().asFile.absolutePath,
                toolCache.get().asFile.absolutePath,
            ).directory(project.projectDir).apply {
                environment()["APPIMAGE_ARCH"] = linuxAppImageArch
            }.redirectErrorStream(true).start()
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { println("[AppImage] $it") }
            }
            val exitCode = process.waitFor()
            check(exitCode == 0) { "Single-file AppImage packaging failed for $linuxAppImageArch (exit=$exitCode)" }
        }
    }
}
registerSingleFileAppImage("packageAppImageFile", "packageAppImage", "main")
registerSingleFileAppImage("packageReleaseAppImageFile", "packageReleaseAppImage", "main-release")
