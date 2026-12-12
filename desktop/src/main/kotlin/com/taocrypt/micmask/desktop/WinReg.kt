package com.taocrypt.micmask.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference

/**
 * 进程内只读注册表（advapi32 RegOpenKeyExW / RegEnumKeyExW / RegEnumValueW / RegQueryValueExW，经 JNA）。
 * 为什么不用 reg.exe：12-09 真机日志 `reg query …\MMDevices\Audio\Capture /s` 每次 5 秒超时（递归扫全部历史设备的属性子键），
 * 每约 26 秒卡住设备监视线程 10 秒。这里逐键非递归读，只开需要的键、只读需要的值，不起子进程。
 * 只读（KEY_READ | KEY_WOW64_64KEY），不需要管理员。非 Windows / JNA 不可用时 [ok] = false，调用方回退。
 */
object WinReg {
    @Suppress("FunctionName")
    private interface Adv : Library {
        fun RegOpenKeyExW(hKey: Pointer, subKey: WString, options: Int, sam: Int, out: PointerByReference): Int
        fun RegCloseKey(hKey: Pointer): Int
        fun RegEnumKeyExW(hKey: Pointer, index: Int, name: CharArray, nameLen: IntByReference, reserved: Pointer?, cls: Pointer?, clsLen: Pointer?, ft: Pointer?): Int
        fun RegEnumValueW(hKey: Pointer, index: Int, name: CharArray, nameLen: IntByReference, reserved: Pointer?, type: IntByReference, data: ByteArray?, dataLen: IntByReference): Int
        fun RegQueryValueExW(hKey: Pointer, name: WString, reserved: Pointer?, type: IntByReference, data: ByteArray?, dataLen: IntByReference): Int
    }

    const val REG_SZ = 1; const val REG_EXPAND_SZ = 2; const val REG_BINARY = 3; const val REG_DWORD = 4
    private const val KEY_READ = 0x20019
    private const val KEY_WOW64_64KEY = 0x0100
    private const val ERROR_SUCCESS = 0
    private const val ERROR_NO_MORE_ITEMS = 259
    private const val ERROR_MORE_DATA = 234
    /** HKEY_LOCAL_MACHINE = (HKEY)(LONG)0x80000002，64 位下符号扩展 */
    private val HKLM = Pointer(0x80000002.toInt().toLong())

    private val isWin = System.getProperty("os.name").lowercase().contains("win")
    @Volatile var loadError = ""; private set
    private val adv: Adv? by lazy {
        if (!isWin) { loadError = "非 Windows"; null }
        else runCatching { Native.load("Advapi32", Adv::class.java) }.onFailure { loadError = it.toString() }.getOrNull()
    }
    val ok: Boolean get() = adv != null

    class Key internal constructor(internal val h: Pointer) : AutoCloseable {
        override fun close() { runCatching { WinReg.adv?.RegCloseKey(h) } }
    }

    /** 打开 HKLM\sub（只读）：(键, Win32 错误码)；不存在（2）/ 无权限（5）时键为 null */
    fun openLm(sub: String): Pair<Key?, Int> = open(HKLM, sub)
    fun open(parent: Key, sub: String): Key? = open(parent.h, sub).first
    private fun open(parent: Pointer, sub: String): Pair<Key?, Int> {
        val a = adv ?: return null to -1
        val out = PointerByReference()
        val rc = a.RegOpenKeyExW(parent, WString(sub), 0, KEY_READ or KEY_WOW64_64KEY, out)
        if (rc != ERROR_SUCCESS) return null to rc
        return out.value?.let { Key(it) } to rc
    }

    /** 直接子键名（非递归） */
    fun subKeys(k: Key): List<String> {
        val a = adv ?: return emptyList()
        val r = ArrayList<String>()
        val buf = CharArray(512); val len = IntByReference()
        var i = 0
        while (true) {
            len.value = buf.size
            val rc = a.RegEnumKeyExW(k.h, i++, buf, len, null, null, null, null)
            if (rc == ERROR_NO_MORE_ITEMS) break
            if (rc == ERROR_SUCCESS) r += String(buf, 0, len.value.coerceIn(0, buf.size))
            else if (rc != ERROR_MORE_DATA) break
        }
        return r
    }

    /** 一个值的原始数据：(类型, 字节)；不存在返回 null */
    fun value(k: Key, name: String): Pair<Int, ByteArray>? {
        val a = adv ?: return null
        val type = IntByReference(); val len = IntByReference(0)
        var rc = a.RegQueryValueExW(k.h, WString(name), null, type, null, len)
        if (rc != ERROR_SUCCESS && rc != ERROR_MORE_DATA) return null
        val data = ByteArray(len.value.coerceIn(0, 1 shl 20))
        len.value = data.size
        rc = a.RegQueryValueExW(k.h, WString(name), null, type, data, len)
        if (rc != ERROR_SUCCESS) return null
        return type.value to data.copyOf(len.value.coerceIn(0, data.size))
    }

    /** 枚举键下全部值（非递归）：值名 → (类型, 字节)；超过 64 KB 的值跳过 */
    fun values(k: Key): Map<String, Pair<Int, ByteArray>> {
        val a = adv ?: return emptyMap()
        val r = LinkedHashMap<String, Pair<Int, ByteArray>>()
        val name = CharArray(16384); val nLen = IntByReference(); val type = IntByReference()
        val data = ByteArray(64 * 1024); val dLen = IntByReference()
        var i = 0
        while (true) {
            nLen.value = name.size; dLen.value = data.size
            val rc = a.RegEnumValueW(k.h, i++, name, nLen, null, type, data, dLen)
            if (rc == ERROR_NO_MORE_ITEMS) break
            if (rc == ERROR_MORE_DATA) continue
            if (rc != ERROR_SUCCESS) break
            r[String(name, 0, nLen.value.coerceIn(0, name.size))] = type.value to data.copyOf(dLen.value.coerceIn(0, data.size))
        }
        return r
    }

    // ---------------------------------------------------------------- 数据换算（纯函数，自测覆盖）

    fun dword(b: ByteArray): Long? = if (b.size < 4) null
        else ((b[0].toLong() and 0xff) or ((b[1].toLong() and 0xff) shl 8) or ((b[2].toLong() and 0xff) shl 16) or ((b[3].toLong() and 0xff) shl 24))

    /** REG_SZ / REG_EXPAND_SZ：UTF-16LE，去掉末尾 NUL */
    fun sz(b: ByteArray): String = String(b, Charsets.UTF_16LE).trimEnd('\u0000').substringBefore('\u0000')

    /** REG_BINARY → 大写十六进制（与 reg.exe 输出同格式） */
    fun hex(b: ByteArray): String { val sb = StringBuilder(b.size * 2); for (x in b) sb.append(String.format("%02X", x.toInt() and 0xff)); return sb.toString() }
}
