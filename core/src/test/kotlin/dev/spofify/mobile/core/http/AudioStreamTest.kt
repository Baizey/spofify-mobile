package dev.spofify.mobile.core.http

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class AudioStreamTest {
    private val wav = ByteBuffer.allocate(44 + 16_000).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".encodeToByteArray()).putInt(36 + 16_000).put("WAVEfmt ".encodeToByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
        .put("data".encodeToByteArray()).putInt(16_000).array()

    private fun chunked(unambiguous: Boolean = true) = AudioStream(wav.inputStream(), length = -1,
        representation = AudioRepresentation(null, null, null, "audio/wav", unambiguous, false),
        permitted = { true }, finish = {})

    @Test fun firstSuccessfulFullOpenCanHaveUnknownLengthAfterAnInterruptedOpen() {
        chunked().use {
            // No earlier response opened, so the existing loader retry is still the first stream.
            it.checkContinuation(previous = null, position = 0, requestedLength = null)
            assertArrayEquals(wav, it.input.readBytes())
        }
    }

    @Test fun unknownLengthStillCannotAuthorizeASpliceOrAnInexactRange() {
        chunked().use {
            assertThrows(IOException::class.java) { it.checkContinuation(it.representation, 0, null) }
            assertThrows(IOException::class.java) { it.checkContinuation(null, 4, null) }
            assertThrows(IOException::class.java) { it.checkContinuation(null, 0, 4) }
        }
        chunked(unambiguous = false).use {
            assertThrows(IOException::class.java) { it.checkContinuation(null, 0, null) }
        }
    }
}
