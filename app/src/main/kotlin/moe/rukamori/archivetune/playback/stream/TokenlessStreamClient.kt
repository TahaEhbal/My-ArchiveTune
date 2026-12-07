package moe.rukamori.archivetune.playback.stream

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Last-resort stream lookup that needs no PO token, login or BotGuard, for when YouTube refuses the
 * normal web routes (rejected tokens, or Google's "unusual traffic" page). Client identities and
 * request shapes follow Metrolist's InnerTubeX device benchmarks (November 2026):
 *
 * 1. visionOS 0.1 (client 101) on the YouTube Music player endpoint: with visitor data it returns
 *    direct, unciphered adaptive audio that plays and seeks normally. Full quality.
 * 2. iOS Producer (client 92): direct muxed itag 18 (360p video + low-quality AAC). Lower quality,
 *    but it plays almost everything.
 *
 * The JSON is read by hand rather than with the shared PlayerResponse model, because these clients
 * leave out fields (such as adaptiveFormats) that model treats as required.
 */
internal object TokenlessStreamClient {
    private const val TAG = "AudioStreamResolver"

    private data class Identity(
        val label: String,
        val clientName: String,
        val clientVersion: String,
        val clientId: String,
        val userAgent: String,
        val osName: String,
        val osVersion: String,
        val deviceMake: String,
        val deviceModel: String,
        val platform: String? = null,
        val musicEndpoint: Boolean,
    )

    private val identities =
        listOf(
            Identity(
                label = "visionOS",
                clientName = "VISIONOS",
                clientVersion = "0.1",
                clientId = "101",
                userAgent =
                    "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_6) AppleWebKit/605.1.15 (KHTML, like Gecko) " +
                        "Version/17.5 Safari/605.1.15",
                osName = "VISION_OS",
                osVersion = "1.3",
                deviceMake = "Apple",
                deviceModel = "RealityDevice14,1",
                platform = "MOBILE",
                musicEndpoint = true,
            ),
            Identity(
                label = "iOS Producer",
                clientName = "IOS_PRODUCER",
                clientVersion = "0.10",
                clientId = "92",
                userAgent = "com.google.ios.youtubeproducer/0.10 (iPhone16,2; U; CPU iOS 18_6_2 like Mac OS X;)",
                osName = "iPhone",
                osVersion = "18.6.2.22G100",
                deviceMake = "Apple",
                deviceModel = "iPhone16,2",
                musicEndpoint = false,
            ),
        )

    private val http =
        OkHttpClient
            .Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

    private val jsonType = "application/json".toMediaType()

    // Which identity last gave a stream for a song, and when. Resolved streams are cached, so the same
    // song coming back here within a few minutes means that stream was refused: start with the next
    // identity instead of handing out the same failing one again.
    private val lastIssued = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()
    private const val REISSUE_WINDOW_MS = 5 * 60_000L

    suspend fun resolve(
        videoId: String,
        playlistId: String?,
        visitorData: String?,
        authFingerprint: String,
    ): ResolvedAudioStream? =
        withContext(Dispatchers.IO) {
            val previous = lastIssued[videoId]?.takeIf { System.currentTimeMillis() - it.second < REISSUE_WINDOW_MS }
            val start = previous?.let { it.first + 1 } ?: 0
            if (previous != null) {
                Timber.tag(TAG).w("Tokenless %s stream for %s was refused; trying the next route", identities[previous.first].label, videoId)
            }
            for (index in start until identities.size) {
                val identity = identities[index]
                try {
                    resolveWith(identity, videoId, playlistId, visitorData, authFingerprint)?.let {
                        lastIssued[videoId] = index to System.currentTimeMillis()
                        return@withContext it
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w("Tokenless %s failed for %s: %s", identity.label, videoId, e.toString().take(200))
                }
            }
            lastIssued.remove(videoId) // every route failed: start from the best one next time
            null
        }

    private fun resolveWith(
        id: Identity,
        videoId: String,
        playlistId: String?,
        visitorData: String?,
        authFingerprint: String,
    ): ResolvedAudioStream? {
        val locale = Locale.getDefault()
        val hl = locale.language.ifBlank { "en" }
        val gl = locale.country.ifBlank { "US" }
        val body =
            buildJsonObject {
                putJsonObject("context") {
                    putJsonObject("client") {
                        put("clientName", id.clientName)
                        put("clientVersion", id.clientVersion)
                        put("osName", id.osName)
                        put("osVersion", id.osVersion)
                        put("deviceMake", id.deviceMake)
                        put("deviceModel", id.deviceModel)
                        id.platform?.let { put("platform", it) }
                        put("hl", hl)
                        put("gl", gl)
                        visitorData?.let { put("visitorData", it) }
                    }
                }
                put("videoId", videoId)
                playlistId?.let { put("playlistId", it) }
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                if (!id.musicEndpoint) put("videoCheckOk", true)
            }
        val origin = if (id.musicEndpoint) "https://music.youtube.com" else "https://www.youtube.com"
        val request =
            Request
                .Builder()
                .url("$origin/youtubei/v1/player?prettyPrint=false")
                .post(body.toString().toRequestBody(jsonType))
                .header("User-Agent", id.userAgent)
                .header("X-Goog-Api-Format-Version", "1")
                .header("X-YouTube-Client-Name", id.clientId)
                .header("X-YouTube-Client-Version", id.clientVersion)
                .header("Origin", origin)
                .header("X-Origin", origin)
                .header("Referer", "$origin/")
                .header("Accept-Language", "$hl-$gl,$hl;q=0.9")
                .apply { visitorData?.let { header("X-Goog-Visitor-Id", it) } }
                .build()
        val text =
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Timber.tag(TAG).w("Tokenless %s for %s: HTTP %d", id.label, videoId, response.code)
                    return null
                }
                response.body.string()
            }
        val root = Json.parseToJsonElement(text).obj() ?: return null
        val playability = root["playabilityStatus"].obj()
        val status = playability?.get("status").str()
        if (!status.equals("OK", ignoreCase = true)) {
            Timber.tag(TAG).w(
                "Tokenless %s refused %s: %s %s (visitorId=%s)",
                id.label, videoId, status, playability?.get("reason").str().orEmpty(), visitorData != null,
            )
            return null
        }
        val streaming = root["streamingData"].obj() ?: return null
        val adaptive = streaming["adaptiveFormats"].arr()
        val muxed = streaming["formats"].arr()
        val audio =
            adaptive
                .filter { it["mimeType"].str().orEmpty().startsWith("audio/") && !it["url"].str().isNullOrBlank() }
                .maxByOrNull { it["bitrate"].num() ?: 0.0 }
        val chosen =
            audio ?: muxed
                .filter { !it["url"].str().isNullOrBlank() && it["audioSampleRate"].str() != null }
                .maxByOrNull { it["bitrate"].num() ?: 0.0 }
        if (chosen == null) {
            Timber.tag(TAG).w(
                "Tokenless %s for %s: no direct format (%d adaptive, %d muxed)",
                id.label, videoId, adaptive.size, muxed.size,
            )
            return null
        }
        val mime = chosen["mimeType"].str().orEmpty()
        val details = root["videoDetails"].obj()
        val expiresIn = streaming["expiresInSeconds"].str()?.toLongOrNull() ?: 1800L
        Timber.tag(TAG).i("Using tokenless %s stream for %s itag=%s", id.label, videoId, chosen["itag"].str())
        return ResolvedAudioStream(
            url = chosen["url"].str()!!,
            requestHeaders = mapOf("User-Agent" to id.userAgent),
            formatId = chosen["itag"].num()?.toInt() ?: 0,
            mimeType = mime.substringBefore(';').trim(),
            codecs = Regex("codecs=\"([^\"]+)\"").find(mime)?.groupValues?.get(1).orEmpty(),
            bitrate = chosen["bitrate"].num()?.toInt() ?: 0,
            sampleRate = chosen["audioSampleRate"].str()?.toIntOrNull(),
            contentLength = chosen["contentLength"].str()?.toLongOrNull() ?: -1L,
            expiresAtMs = System.currentTimeMillis() + expiresIn.coerceAtLeast(60) * 1000L,
            authFingerprint = authFingerprint,
            source = StreamSource.YOUTUBEI,
            title = details?.get("title").str(),
            durationSeconds = details?.get("lengthSeconds").str()?.toIntOrNull(),
            loudnessDb = chosen["loudnessDb"].num(),
            playbackTrackingUrl =
                root["playbackTracking"].obj()?.get("videostatsPlaybackUrl").obj()?.get("baseUrl").str(),
        )
    }

    private fun JsonElement?.obj(): JsonObject? = this as? JsonObject

    private fun JsonElement?.arr(): List<JsonObject> = (this as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun JsonElement?.num(): Double? = (this as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
}
