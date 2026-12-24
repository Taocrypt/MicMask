package com.taocrypt.micmask

import android.content.Context
import com.taocrypt.micmask.skin.ConsoleSkin
import com.taocrypt.micmask.skin.ConsoleSkinStore

/** test17：调音台皮肤的 Android 侧入口：存储目录（filesDir/console_skins）、当前皮肤（Prefs cm_skin，空 = 内置青绿）、内置皮肤显示名 */
object ConsoleSkins {
    fun store(ctx: Context) = ConsoleSkinStore(java.io.File(ctx.filesDir, "console_skins"))
    fun currentId(ctx: Context): String = Prefs.main(ctx).getString("cm_skin", "").orEmpty().ifEmpty { ConsoleSkin.DEFAULT_ID }
    fun setCurrent(ctx: Context, id: String) {
        Prefs.main(ctx).edit().putString("cm_skin", if (id == ConsoleSkin.DEFAULT_ID) "" else id).apply()
        ConsoleFloatService.skinChanged(ctx)
    }
    /** 内置皮肤名走翻译；导入 / 自制的显示包里的名字 */
    fun label(s: ConsoleSkin): String = when (s.id) {
        ConsoleSkin.DEFAULT_ID -> tr("青绿")
        "micmask.console.night" -> tr("夜蓝")
        "micmask.console.amber" -> tr("琥珀")
        "micmask.console.mono" -> tr("高对比")
        else -> s.name
    }
}
