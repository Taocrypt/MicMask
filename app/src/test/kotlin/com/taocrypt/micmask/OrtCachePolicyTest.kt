package com.taocrypt.micmask

import org.junit.Assert.*
import org.junit.Test

class OrtCachePolicyTest {
    @Test fun legacyIdentityStaysUnchangedAndPoliciesCannotAlias() {
        val legacy=OrtLoad.cacheName("voice.onnx",123,456,"1.29.0")
        val candidate=OrtLoad.cacheName("voice.onnx",123,456,"1.29.0","loop2-noskip-1")
        assertEquals("voice.onnx.123.456.v1.29.0.ort",legacy)
        assertNotEquals(legacy,candidate)
        assertTrue(OrtLoad.sameCachePolicy(legacy,""))
        assertFalse(OrtLoad.sameCachePolicy(candidate,""))
        assertTrue(OrtLoad.sameCachePolicy(candidate,"loop2-noskip-1"))
        assertFalse(OrtLoad.sameCachePolicy(legacy,"loop2-noskip-1"))
        assertFalse(OrtLoad.sameCachePolicy(candidate,"loop2-noskip-2"))
        assertTrue(OrtLoad.sameCachePolicy(candidate+".tmp","loop2-noskip-1"))
        assertTrue(OrtLoad.sameCachePolicy(OrtLoad.cacheName("voice.policy-p1.onnx",123,456,"1.29.0"),""))
    }

    @Test fun sourceRuntimeAndPolicyRevisionsEachInvalidateIdentity() {
        fun name(size:Long=123,modified:Long=456,version:String="1.29.0",policy:String="p1")=
            OrtLoad.cacheName("voice.onnx",size,modified,version,policy)
        val initial=name()
        assertNotEquals(initial,name(size=124))
        assertNotEquals(initial,name(modified=457))
        assertNotEquals(initial,name(version="1.30.0"))
        assertNotEquals(initial,name(policy="p2"))
    }

    @Test(expected=IllegalArgumentException::class) fun rejectPathInPolicy() {
        OrtLoad.cacheName("voice.onnx",123,456,"1.29.0","../other")
    }
}
