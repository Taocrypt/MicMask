package com.taocrypt.micmask

import com.taocrypt.micmask.repo.ModelRepo.normalizeInput
import org.junit.Assert.assertEquals
import org.junit.Test

class RepoUrlFixTest {
    @Test fun schemeTypos() {
        assertEquals("https://cnb.cool/taocrypt/MicMask", normalizeInput("htps://cnb.cool/taocrypt/MicMask"))
        assertEquals("https://cnb.cool/taocrypt/MicMask", normalizeInput("https//cnb.cool/taocrypt/MicMask"))
        assertEquals("https://cnb.cool/taocrypt/MicMask", normalizeInput("https:/cnb.cool/taocrypt/MicMask"))
        assertEquals("https://cnb.cool/taocrypt/MicMask", normalizeInput("HTTPS://CNB.cool/taocrypt/MicMask"))
        assertEquals("https://cnb.cool/taocrypt/MicMask", normalizeInput("https://https://cnb.cool/taocrypt/MicMask"))
        assertEquals("http://x.com/m.json", normalizeInput("http;//x.com/m.json"))
    }
    @Test fun spacesAndFullWidth() {
        assertEquals("https://cnb.cool/taocrypt/MicMask", normalizeInput("  https：／／cnb。cool/taocrypt /MicMask\u3000"))
        assertEquals("https://cnb.cool/taocrypt/MicMask", normalizeInput("“https://cnb.cool/taocrypt/MicMask”"))
    }
    @Test fun missingScheme() {
        assertEquals("https://cnb.cool/taocrypt/MicMask", normalizeInput("cnb.cool/taocrypt/MicMask"))
        assertEquals("Taocrypt/MicMask", normalizeInput("Taocrypt/MicMask"))
    }
    @Test fun keepsGood() {
        val u = "https://www.modelscope.ai/models/Taocrypt/MicMask/resolve/master/models.json"
        assertEquals(u, normalizeInput(u))
    }
}
