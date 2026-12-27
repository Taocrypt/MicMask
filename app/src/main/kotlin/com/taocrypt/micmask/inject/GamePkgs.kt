package com.taocrypt.micmask.inject

/**
 * 已知游戏包名（注入端「目标是游戏」判定与 App 端 AI 低延迟建议共用；纯逻辑）。
 * batch31（fb-1241）：加暗区突围 com.tencent.mf.uam（按住说话松手即截断，AI 延迟约 1 s 时句尾被吃掉）。
 */
object GamePkgs {
    val KNOWN: Set<String> = setOf("com.tencent.lolm", "com.tencent.tmgp.sgame", "com.tencent.tmgp.pubgmhd", "com.tencent.ig", "com.tencent.tmgp.cf",
        "com.tencent.tmgp.speedmobile", "com.miHoYo.Yuanshen", "com.miHoYo.hkrpg", "com.netease.party", "com.netease.dwrg", "com.tencent.jkchess",
        "com.tencent.mf.uam")

    /** 指定目标（包名集合）里有已知游戏 */
    fun anyKnown(pkgs: Collection<String>): Boolean = pkgs.any { it in KNOWN }

    /** AI 模式下是否建议改低延迟档：目标里有已知游戏、档位是「自动」(0) 或「省电 0.5s」(2)；只提示，不改设置 */
    fun suggestLowLat(pkgs: Collection<String>, aiTier: Int, mv2: Boolean): Boolean = !mv2 && (aiTier == 0 || aiTier == 2) && anyKnown(pkgs)
}
