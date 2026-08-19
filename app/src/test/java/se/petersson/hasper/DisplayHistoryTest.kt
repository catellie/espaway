package se.petersson.hasper

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DisplayHistoryTest {
    @Test
    fun parsesDeclarativeHistoryMetadata() {
        val config = DisplayHistoryConfigParser.parse(
            """
            esphome:
              name: test
            # hasper:
            #   display_history:
            #     format: gmh1
            #     path: /local/history.bin
            #     series_count: 2
            #     sample_count: 24
            #     series:
            #       - { index: 0, page: 1, x: 10, y: 20, width: 200, height: 40, min: -20, max: 35, color: 0x660000, trend: { x: 90, y: 30, deadband: 0.3 } }
            #       - { index: 1, page: 1, x: 10, y: 20, width: 200, height: 40, min: 0, max: 100, color: 0x000066 }
            # --- End Hasper display history ---
            display:
              - lambda: it.fill(Color(0, 0, 0));
            """.trimIndent(),
        )

        val history = assertNotNull(config)
        assertEquals("/local/history.bin", history.path)
        assertEquals(2, history.seriesCount)
        assertEquals(0x660000, history.series.first().color)
        assertEquals(0.3f, history.series.first().deadband)
        assertEquals(null, history.series.last().trendX)
    }

    @Test
    fun decodesSignedAndMissingGmh1Samples() {
        val payload = ByteArray(12 + 2 * 3 * 2)
        "GMH1".encodeToByteArray().copyInto(payload)
        payload[4] = 2
        payload[5] = 3
        listOf(125, -42, Short.MIN_VALUE.toInt(), 0, 999, 1000).forEachIndexed { index, value ->
            val encoded = value and 0xffff
            val offset = 12 + index * 2
            payload[offset] = (encoded shr 8).toByte()
            payload[offset + 1] = encoded.toByte()
        }

        val values = Gmh1HistoryDecoder.decode(payload, 2, 3)

        assertEquals(12.5f, values[0][0])
        assertEquals(-4.2f, values[0][1])
        assertTrue(values[0][2].isNaN())
        assertEquals(99.9f, values[1][1])
        assertEquals(100f, values[1][2])
    }
}
