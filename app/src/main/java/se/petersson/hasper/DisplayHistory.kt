package se.petersson.hasper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.IOException

data class DisplayHistoryConfig(
    val path: String,
    val format: String,
    val seriesCount: Int,
    val sampleCount: Int,
    val series: List<DisplayHistorySeries>,
)

data class DisplayHistorySeries(
    val index: Int,
    val page: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val minimum: Float,
    val maximum: Float,
    val color: Int,
    val trendX: Int?,
    val trendY: Int?,
    val deadband: Float?,
)

object DisplayHistoryConfigParser {
    fun parse(rawYaml: String): DisplayHistoryConfig? {
        val lines = rawYaml.lines()
        val start = lines.indexOfFirst { it.trimStart() == "# hasper:" }
        if (start < 0) return null

        val configLines = mutableListOf<String>()
        for (index in (start + 1) until lines.size) {
            val line = lines[index]
            if (line.trimStart().startsWith("# ---")) break
            if (!line.trimStart().startsWith("#")) break
            configLines += line.trimStart().removePrefix("#").removePrefix(" ")
        }

        val root = Yaml(SafeConstructor(LoaderOptions())).load<Any>(configLines.joinToString("\n")) as? Map<*, *>
            ?: return null
        val history = root["display_history"] as? Map<*, *> ?: return null
        val path = history["path"]?.toString()?.takeIf { it.isNotBlank() } ?: return null
        val format = history["format"]?.toString() ?: "gmh1"
        val seriesCount = (history["series_count"] as? Number)?.toInt() ?: return null
        val sampleCount = (history["sample_count"] as? Number)?.toInt() ?: return null
        val entries = history["series"] as? List<*> ?: return null
        val series = entries.mapNotNull { entry ->
            val item = entry as? Map<*, *> ?: return@mapNotNull null
            val trend = item["trend"] as? Map<*, *>
            DisplayHistorySeries(
                index = (item["index"] as? Number)?.toInt() ?: return@mapNotNull null,
                page = (item["page"] as? Number)?.toInt() ?: return@mapNotNull null,
                x = (item["x"] as? Number)?.toInt() ?: return@mapNotNull null,
                y = (item["y"] as? Number)?.toInt() ?: return@mapNotNull null,
                width = (item["width"] as? Number)?.toInt() ?: return@mapNotNull null,
                height = (item["height"] as? Number)?.toInt() ?: return@mapNotNull null,
                minimum = (item["min"] as? Number)?.toFloat() ?: return@mapNotNull null,
                maximum = (item["max"] as? Number)?.toFloat() ?: return@mapNotNull null,
                color = parseColor(item["color"]) ?: return@mapNotNull null,
                trendX = (trend?.get("x") as? Number)?.toInt(),
                trendY = (trend?.get("y") as? Number)?.toInt(),
                deadband = (trend?.get("deadband") as? Number)?.toFloat(),
            )
        }
        if (series.size != entries.size || series.any { it.index !in 0 until seriesCount }) return null
        return DisplayHistoryConfig(path, format, seriesCount, sampleCount, series)
    }

    private fun parseColor(value: Any?): Int? = when (value) {
        is Number -> value.toInt()
        is String -> value.removePrefix("0x").toIntOrNull(16)
        else -> null
    }
}

object Gmh1HistoryDecoder {
    fun decode(payload: ByteArray, expectedSeries: Int, expectedSamples: Int): List<FloatArray> {
        require(payload.size >= HEADER_SIZE) { "GMH1 payload is too short" }
        require(payload.copyOfRange(0, 4).contentEquals(MAGIC)) { "Invalid GMH1 magic" }
        val seriesCount = payload[4].toInt() and 0xff
        val sampleCount = payload[5].toInt() and 0xff
        require(seriesCount == expectedSeries && sampleCount == expectedSamples) {
            "Unexpected GMH1 dimensions ${seriesCount}x${sampleCount}"
        }
        val expectedSize = HEADER_SIZE + seriesCount * sampleCount * 2
        require(payload.size == expectedSize) { "Unexpected GMH1 length ${payload.size}, expected $expectedSize" }

        return List(seriesCount) { series ->
            FloatArray(sampleCount) { sample ->
                val offset = HEADER_SIZE + (series * sampleCount + sample) * 2
                val encoded = ((payload[offset].toInt() and 0xff) shl 8) or
                    (payload[offset + 1].toInt() and 0xff)
                val signed = encoded.toShort().toInt()
                if (signed == Short.MIN_VALUE.toInt()) Float.NaN else signed / 10f
            }
        }
    }

    private val MAGIC = byteArrayOf('G'.code.toByte(), 'M'.code.toByte(), 'H'.code.toByte(), '1'.code.toByte())
    private const val HEADER_SIZE = 12
}

class DisplayHistoryLoader(private val client: OkHttpClient = OkHttpClient()) {
    suspend fun load(baseUrl: String, path: String, token: String): ByteArray = withContext(Dispatchers.IO) {
        val url = if (path.startsWith("http://") || path.startsWith("https://")) {
            path
        } else {
            "${baseUrl.trimEnd('/')}/${path.trimStart('/')}"
        }
        val request = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-cache")
            .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("History request failed: HTTP ${response.code}")
            val bytes = response.body.bytes()
            if (bytes.size > MAX_PAYLOAD_BYTES) throw IOException("History payload is unexpectedly large")
            bytes
        }
    }

    private companion object {
        const val MAX_PAYLOAD_BYTES = 64 * 1024
    }
}
