package com.taocrypt.micmask

import org.junit.Test

/** 音色独立配置总开关（2.1.4-alpha.5 草稿）：关时不读写每音色配置；开时行为不变；开关切换的取值规则（纯逻辑，不调 tr()） */
class VoiceCfgSwitchTest {
    private val a = VoiceTune(semis = 5f, formant = 1f, index = 0.5f)
    private val b = VoiceTune(semis = -3f, gain = 2f, f0 = "fcpe")
    private val cur = VoiceTune(semis = 9f, protect = 0.4f)

    /** 任何读取都抛：证明关着时完全不碰每音色配置表 */
    private val untouchable: Map<String, VoiceTune> = object : AbstractMap<String, VoiceTune>() {
        override val entries: Set<Map.Entry<String, VoiceTune>> get() = error("总开关关着不应读每音色配置")
        override fun get(key: String): VoiceTune? = error("总开关关着不应读每音色配置：$key")
        override fun containsKey(key: String): Boolean = error("总开关关着不应读每音色配置：$key")
    }

    @Test
    fun keyAndDefault() {
        check(VoiceCfg.KEY_ENABLED == "voice_cfg_enabled")
        check(!VoiceCfg.ENABLED_DEFAULT) { "默认关（升级用户也关）" }
    }

    @Test
    fun offNeverReadsOrWritesPerVoiceConfig() {
        // 切换音色：不读不写、全局不动（返回 null，调用方不提示）
        check(VoiceCfg.switchIf(false, untouchable, "A", cur, "B") == null)
        // 调参：不写回任何音色，也不查它有没有配置
        check(VoiceCfg.touchTarget(false, "A") { error("不应查询") } == null)
        // 导出：不附带
        check(VoiceCfg.exportCfg(false, a) == null)
        // 导入：只存不应用；本机已有不同配置时保留本机、不问
        check(!VoiceCfg.importApplies(false, "A", "A"))
        check(VoiceCfg.importAction(null, a, enabled = false) == VoiceCfg.Import.SAVE)
        check(VoiceCfg.importAction(b, a, enabled = false) == VoiceCfg.Import.KEEP)
        check(VoiceCfg.importAction(a, a, enabled = false) == VoiceCfg.Import.SAME)
        // 恢复默认：只恢复全局这一套（音高、增益不动），配置表原样返回、不读（即使勾了清除全部）
        val (store, t) = VoiceCfg.resetIf(false, untouchable, "A", cur, clearAll = true)
        check(store === untouchable)
        check(t == VoiceCfg.reset(cur) && t.semis == cur.semis && t.protect == VoiceCfg.FACTORY.protect)
    }

    @Test
    fun offThenSwitchingManyTimesKeepsStoreIntact() {
        // 模拟：关着时连续切换 A→B→A 并调参，已存的配置一个字节都不变
        val store = linkedMapOf("A" to a, "B" to b)
        val snapshot = LinkedHashMap(store)
        var global = cur
        for ((from, to) in listOf("A" to "B", "B" to "A", "A" to "B")) {
            val r = VoiceCfg.switchIf(false, store, from, global, to)
            check(r == null)
            global = global.copy(semis = global.semis + 1f)   // 用户调了音高
            check(VoiceCfg.touchTarget(false, to) { it in store } == null)
        }
        check(store == snapshot) { "已存的每音色配置应保留不变" }
    }

    @Test
    fun onBehavesAsBefore() {
        val store = mapOf("A" to a, "B" to b)
        val r = VoiceCfg.switchIf(true, store, "A", cur, "B")!!
        val old = VoiceCfg.switch(store, "A", cur, "B")
        check(r.apply == old.apply && r.store == old.store && r.loaded == old.loaded)
        check(r.apply == b && r.loaded && r.store["A"] == cur)
        check(VoiceCfg.touchTarget(true, "A") { it in store } == "A")
        check(VoiceCfg.touchTarget(true, "C") { it in store } == null)
        check(VoiceCfg.exportCfg(true, a) == a)
        check(VoiceCfg.importApplies(true, "A", "A") && !VoiceCfg.importApplies(true, "A", "B"))
        check(VoiceCfg.importAction(b, a) == VoiceCfg.Import.ASK)
        check(VoiceCfg.resetIf(true, store, "A", cur, false) == VoiceCfg.resetStore(store, "A", cur, false))
    }

    @Test
    fun enableLoadsOrAdoptsGlobal() {
        // 当前音色有配置 → 加载它
        val e1 = VoiceCfg.enable(mapOf("A" to a), "A", cur)
        check(e1.loaded && e1.apply == a && e1.active == "A" && e1.store == mapOf("A" to a))
        // 没有 → 以当前全局为准、存为它的配置，全局不变；不把全局存回别的音色
        val e2 = VoiceCfg.enable(mapOf("A" to a), "B", cur)
        check(!e2.loaded && e2.apply == null && e2.active == "B" && e2.store == mapOf("A" to a, "B" to cur))
        // 没有当前音色
        val e3 = VoiceCfg.enable(mapOf("A" to a), null, cur)
        check(!e3.loaded && e3.apply == null && e3.active == null && e3.store == mapOf("A" to a))
    }
}
