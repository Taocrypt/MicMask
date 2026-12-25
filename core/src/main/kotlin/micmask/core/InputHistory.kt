package micmask.core

/**
 * 文件变声「历史输入」里的外部文件记录（阶段 B8）。
 * 用户在「选择音频」里选过的文件只记位置（SAF 的 content:// URI，持久读权限由 App 层申请），不复制到 App 私有目录；
 * 记显示名、时长、选择时间。按选择时间倒序，同一个 URI 只留一条（再选一次更新名字、时长、时间并移到最前），最多 [MAX] 条。
 * App 录的音不在这里，录音目录里的 wav 就是记录；两种在界面上合并、按时间倒序显示。
 * 存储格式：每条一行「时间\t时长ms\tURI\t显示名」，显示名里的制表符和换行换成空格（纯文本，单测不依赖 Android）。
 */
object InputHistory {
    const val MAX = 30

    data class Ext(val uri: String, val name: String, val durMs: Long, val time: Long)

    /** 新选一个（或从列表里重新选）：去重、移到最前、截到 [max] 条。返回新列表和被挤掉的记录（调用方释放它们的持久权限） */
    fun add(list: List<Ext>, e: Ext, max: Int = MAX): Pair<List<Ext>, List<Ext>> {
        val all = (listOf(e) + list.filter { it.uri != e.uri }).sortedByDescending { it.time }
        return all.take(max) to all.drop(max)
    }

    /** 只移除记录（不碰原文件） */
    fun remove(list: List<Ext>, uris: Collection<String>): List<Ext> = list.filter { it.uri !in uris }

    /** 改显示名 / 时长（重新读到元数据时） */
    fun update(list: List<Ext>, uri: String, name: String? = null, durMs: Long? = null): List<Ext> =
        list.map { if (it.uri == uri) it.copy(name = name ?: it.name, durMs = durMs ?: it.durMs) else it }

    fun encode(list: List<Ext>): String = list.joinToString("\n") { e ->
        listOf(e.time.toString(), e.durMs.toString(), e.uri.replace(Regex("[\t\n\r]"), ""), e.name.replace(Regex("[\t\n\r]"), " ")).joinToString("\t")
    }

    /** 坏行跳过；结果按时间倒序、同 URI 去重、最多 [MAX] 条 */
    fun decode(s: String?): List<Ext> {
        if (s.isNullOrBlank()) return emptyList()
        val out = ArrayList<Ext>()
        for (line in s.split('\n')) {
            val p = line.split('\t', limit = 4)
            if (p.size < 4) continue
            val t = p[0].toLongOrNull() ?: continue; val d = p[1].toLongOrNull() ?: continue
            if (p[2].isBlank()) continue
            out += Ext(p[2], p[3], d, t)
        }
        return out.sortedByDescending { it.time }.distinctBy { it.uri }.take(MAX)
    }

    /** 能不能打开：[open] 打开并关闭一次（App 层用 ContentResolver.openFileDescriptor）；返回 null、抛异常（找不到、权限失效）都算失效 */
    fun reachable(open: () -> Boolean?): Boolean = try { open() == true } catch (_: Throwable) { false }
}
