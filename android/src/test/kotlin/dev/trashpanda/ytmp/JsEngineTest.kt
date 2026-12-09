package dev.trashpanda.ytmp

import kotlin.test.Test
import kotlin.test.assertEquals

class JsEngineTest {
    @Test
    fun `a script error keeps V8's message, not the minified line it adds`() {
        // As the phone logged it, three times per song, ~70 KB each.
        val v8 = "Uncaught ReferenceError: structuredClone is not defined\n`):e;n.options.raw&&(n.tokenRaw=o)" + "x".repeat(70_000)
        assertEquals("Uncaught ReferenceError: structuredClone is not defined", JsEngine.shortMessage(v8))
        assertEquals(300, JsEngine.shortMessage("y".repeat(1_000)).length)
        assertEquals("", JsEngine.shortMessage(null))
    }
}
