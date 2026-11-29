package com.taocrypt.micmask.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference

/**
 * 用原样的命令行启动进程（Windows CreateProcessW）。
 * 为什么不用 ProcessBuilder：msiexec 的属性参数必须写成 INSTALLDIR="C:\Program Files\MicMask"（只给值加引号），
 * 而 Java 会把含空格的参数整体加引号成 "INSTALLDIR=C:\Program Files\MicMask"，msiexec 不认（CI 46260899084 实测：
 * 安装程序弹出用法说明、不写日志也不安装）。这里自己拼命令行，不做任何二次转义。
 */
object WinProc {
    @Suppress("FunctionName")
    private interface K32 : Library {
        fun CreateProcessW(app: WString?, cmd: CharArray, pa: Pointer?, ta: Pointer?, inherit: Boolean, flags: Int,
                           env: Pointer?, dir: WString?, si: StartupInfo, pi: ProcInfo): Boolean
        fun WaitForSingleObject(h: Pointer, ms: Int): Int
        fun GetExitCodeProcess(h: Pointer, code: IntByReference): Boolean
        fun CloseHandle(h: Pointer): Boolean
    }

    @Structure.FieldOrder("cb", "lpReserved", "lpDesktop", "lpTitle", "dwX", "dwY", "dwXSize", "dwYSize", "dwXCountChars", "dwYCountChars",
        "dwFillAttribute", "dwFlags", "wShowWindow", "cbReserved2", "lpReserved2", "hStdInput", "hStdOutput", "hStdError")
    class StartupInfo : Structure() {
        @JvmField var cb = 0; @JvmField var lpReserved: Pointer? = null; @JvmField var lpDesktop: Pointer? = null; @JvmField var lpTitle: Pointer? = null
        @JvmField var dwX = 0; @JvmField var dwY = 0; @JvmField var dwXSize = 0; @JvmField var dwYSize = 0; @JvmField var dwXCountChars = 0; @JvmField var dwYCountChars = 0
        @JvmField var dwFillAttribute = 0; @JvmField var dwFlags = 0; @JvmField var wShowWindow: Short = 0; @JvmField var cbReserved2: Short = 0
        @JvmField var lpReserved2: Pointer? = null; @JvmField var hStdInput: Pointer? = null; @JvmField var hStdOutput: Pointer? = null; @JvmField var hStdError: Pointer? = null
        init { cb = size() }
    }

    @Structure.FieldOrder("hProcess", "hThread", "dwProcessId", "dwThreadId")
    class ProcInfo : Structure() {
        @JvmField var hProcess: Pointer? = null; @JvmField var hThread: Pointer? = null; @JvmField var dwProcessId = 0; @JvmField var dwThreadId = 0
    }

    private val k32: K32 by lazy { Native.load("kernel32", K32::class.java) }

    /** 一个参数按 Windows（CommandLineToArgvW）规则加引号；不含空格/制表/引号的原样返回（纯函数，自测覆盖） */
    fun quote(a: String): String {
        if (a.isNotEmpty() && a.none { it == ' ' || it == '\t' || it == '"' }) return a
        val sb = StringBuilder("\"")
        var bs = 0
        for (c in a) {
            when (c) {
                '\\' -> bs++
                '"' -> { sb.append("\\".repeat(bs * 2 + 1)).append('"'); bs = 0 }
                else -> { sb.append("\\".repeat(bs)).append(c); bs = 0 }
            }
        }
        sb.append("\\".repeat(bs * 2)).append('"')
        return sb.toString()
    }

    class Proc(private val h: Pointer, val pid: Int) {
        /** 等最多 ms 毫秒；已退出返回退出码，还在运行返回 null */
        fun waitFor(ms: Int): Int? {
            if (k32.WaitForSingleObject(h, ms) != 0) return null
            val c = IntByReference(); k32.GetExitCodeProcess(h, c); return c.value
        }
        fun close() { k32.CloseHandle(h) }
    }

    /** 用原样命令行启动（不继承句柄、不弹控制台）；失败抛异常 */
    fun start(cmdLine: String): Proc {
        val si = StartupInfo(); val pi = ProcInfo()
        val buf = (cmdLine + "\u0000").toCharArray()   // CreateProcessW 可能改写命令行缓冲，必须可写
        val CREATE_NO_WINDOW = 0x08000000
        if (!k32.CreateProcessW(null, buf, null, null, false, CREATE_NO_WINDOW, null, null, si, pi))
            throw IllegalStateException("CreateProcess 失败（错误 ${Native.getLastError()}）：$cmdLine")
        pi.hThread?.let { k32.CloseHandle(it) }
        return Proc(pi.hProcess!!, pi.dwProcessId)
    }
}
