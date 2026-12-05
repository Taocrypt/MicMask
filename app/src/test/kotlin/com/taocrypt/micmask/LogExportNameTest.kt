package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Test

class LogExportNameTest {
    @Test fun kindPrefixed() = assertEquals("【延迟高】开黑延迟 1200", LogExportCheck.exportBaseName("开黑延迟 1200", "延迟高", "20261205-150000"))
    @Test fun noKind() = assertEquals("开黑延迟", LogExportCheck.exportBaseName("开黑延迟", "", "20261205-150000"))
    @Test fun emptyTitleWithKind() = assertEquals("【下载慢或中断】micmask-logs-20261205-150000", LogExportCheck.exportBaseName("  ", "下载慢或中断", "20261205-150000"))
    @Test fun illegalCharsCleaned() = assertEquals("a_b", LogExportCheck.safeExportName("a/b"))
}
