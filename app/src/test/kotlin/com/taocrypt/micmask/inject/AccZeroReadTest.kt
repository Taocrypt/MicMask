package com.taocrypt.micmask.inject

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccZeroReadTest {
    private val ms = 1_000_000L

    /** fb-0612-nohear：sink 没在录，read 一直 0 帧 → 满 1 s 才判定 */
    @Test fun zeroForOneSecondTriggers() {
        val z = AccZeroRead()
        var t = 5_000 * ms
        assertFalse(z.onRead(0, t))
        t += 999 * ms; assertFalse(z.onRead(0, t))
        t += 1 * ms; assertTrue(z.onRead(0, t))
    }

    /** 中间读到过数据就重新计时；正常抓取（每次都有帧）永不触发 */
    @Test fun dataResets() {
        val z = AccZeroRead()
        var t = 0L + 1
        assertFalse(z.onRead(0, t))
        t += 900 * ms; assertFalse(z.onRead(480, t))
        t += 900 * ms; assertFalse(z.onRead(0, t))
        t += 900 * ms; assertFalse(z.onRead(0, t))
        t += 200 * ms; assertTrue(z.onRead(0, t))
        z.reset()
        assertFalse(z.onRead(0, t + 10 * ms))
        val n = AccZeroRead()
        for (i in 0 until 1000) assertFalse(n.onRead(960, i * 10 * ms))
    }

    /** 自动模式：两条都运行中出错 → allFailed；有一条只是「全 0」不算；固定方式不算 */
    @Test fun autoAllFailed() {
        val sw = AccCapSwitch(AccCapMode.AUTO)
        val a = sw.first()
        sw.onStarted(a)
        val b = sw.onRunFail(a, AccCapture.NOTE_NOT_RECORDING)!!
        assertFalse(sw.allFailed())
        sw.onStarted(b)
        sw.onRunFail(b, AccCapture.NOTE_NOT_RECORDING)
        assertTrue(sw.allFailed())

        val s2 = AccCapSwitch(AccCapMode.AUTO)
        val c = s2.first(); s2.onStarted(c)
        val d = s2.onSilent(c)!!; s2.onStarted(d)
        s2.onRunFail(d, "read=-3")
        assertFalse(s2.allFailed())

        val fixed = AccCapSwitch(AccCapMode.QUVE)
        fixed.onStarted(fixed.first()); fixed.onRunFail(AccCapPath.QUVE, "x")
        assertFalse(fixed.allFailed())
    }

    /** 两条都注册失败也算 */
    @Test fun autoBothStartFail() {
        val sw = AccCapSwitch(AccCapMode.AUTO)
        val a = sw.first()
        val b = sw.onStartFail(a, "register=-1")!!
        assertFalse(sw.allFailed())
        sw.onStartFail(b, "sink state=0")
        assertTrue(sw.allFailed())
    }
}
