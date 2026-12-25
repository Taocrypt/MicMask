package com.taocrypt.micmask

import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class RvcPolyphaseFailureTest {
    @Test fun byteOnlyLoadFailureUsesOriginalLoaderOnce() {
        var originals = 0; var rejected = 0
        val loaded = RvcPolyphaseFailure.experimentalOrOriginal(
            { error("external_data_requires_source_path") },
            { originals++; "original-session" }, { rejected++ })
        assertEquals("original-session", loaded); assertEquals(1, originals); assertEquals(1, rejected)
    }
    @Test fun onlyAnOriginalLoaderFailureEscapesToCorruptionHandling() {
        val originalFailure = IllegalStateException("original-loader")
        val caught = assertThrows(IllegalStateException::class.java) {
            RvcPolyphaseFailure.experimentalOrOriginal({ error("byte-only") }, { throw originalFailure }, {})
        }
        assertSame(originalFailure, caught)
    }
    @Test fun wrappedCancellationDoesNotLoadOrInferOriginal() {
        val cancellation = CancellationException("stop")
        var originals = 0
        assertSame(cancellation, assertThrows(CancellationException::class.java) {
            RvcPolyphaseFailure.experimentalOrOriginal({ throw IllegalArgumentException(cancellation) }, { originals++; 1 }, {})
        })
        assertSame(cancellation, assertThrows(CancellationException::class.java) {
            RvcPolyphaseFailure.infer<Int>({ throw IllegalArgumentException(cancellation) }, {}, { originals++; 1 })
        })
        assertEquals(0, originals)
    }
    @Test fun interruptedCauseAlsoPropagatesWithoutRecomputation() {
        var originals = 0
        val cause = InterruptedException("stop")
        val thrown = assertThrows(CancellationException::class.java) {
            RvcPolyphaseFailure.infer<Int>({ throw RuntimeException(cause) }, {}, { originals++; 1 })
        }
        assertSame(cause, thrown.cause); assertEquals(0, originals)
    }
    @Test fun ordinaryOrMemoryFailureGetsAtMostOneOriginalAttempt() {
        for (failure in listOf(IllegalStateException("bad_output"), OutOfMemoryError("candidate-memory"))) {
            var retired = 0; var originals = 0
            assertEquals(7, RvcPolyphaseFailure.infer<Int>({ throw failure }, { retired++ }, { originals++; 7 }))
            assertEquals(1, retired); assertEquals(1, originals)
        }
        var attempts = 0
        val originalFailure = IllegalStateException("source-run")
        assertSame(originalFailure, assertThrows(IllegalStateException::class.java) {
            RvcPolyphaseFailure.infer<Int>({ throw IllegalStateException("candidate") }, {}, { attempts++; throw originalFailure })
        })
        assertEquals(1, attempts)
    }
}
