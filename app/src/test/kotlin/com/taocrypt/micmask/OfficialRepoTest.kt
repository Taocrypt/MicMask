package com.taocrypt.micmask

import com.taocrypt.micmask.repo.OfficialRepo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialRepoTest {
    @Test fun cnb() = assertTrue(OfficialRepo.isOfficial("https://cnb.cool/taocrypt/MicMask"))
    @Test fun upperCase() = assertTrue(OfficialRepo.isOfficial("https://example.com/Taocrypt/MicMask/raw/main/models.json"))
    @Test fun other() = assertFalse(OfficialRepo.isOfficial("https://cnb.cool/someone/voices"))
    @Test fun similarName() = assertFalse(OfficialRepo.isOfficial("https://cnb.cool/taocrypt/Mic-Mask"))
}
