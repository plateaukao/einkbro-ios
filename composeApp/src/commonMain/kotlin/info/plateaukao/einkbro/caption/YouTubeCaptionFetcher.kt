package info.plateaukao.einkbro.caption

import info.plateaukao.einkbro.AppServices
import info.plateaukao.einkbro.data.remote.HttpClientProvider
import info.plateaukao.einkbro.database.BookmarkManager
import info.plateaukao.einkbro.database.VideoTranscript
import info.plateaukao.einkbro.preference.ConfigManager
import info.plateaukao.einkbro.preference.AiConfig
import info.plateaukao.einkbro.util.System
import info.plateaukao.einkbro.util.platformDefaultLanguage
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class YouTubeCaptionTrack(
    val baseUrl: String = "",
    val languageCode: String = "",
    val kind: String = "",
)

@Serializable
private data class PlayerResponse(
    val captions: PlayerCaptions = PlayerCaptions(),
    val playabilityStatus: PlayabilityStatus = PlayabilityStatus(),
)

@Serializable
private data class PlayabilityStatus(
    val status: String = "",
    val reason: String = "",
)

@Serializable
private data class PlayerCaptions(
    @SerialName("playerCaptionsTracklistRenderer")
    val tracklist: CaptionTracklist = CaptionTracklist(),
)

@Serializable
private data class CaptionTracklist(val captionTracks: List<YouTubeCaptionTrack> = emptyList())

@Serializable
private data class GeminiFileData(@SerialName("file_uri") val fileUri: String)

@Serializable
private data class GeminiPart(
    val text: String? = null,
    @SerialName("file_data") val fileData: GeminiFileData? = null,
)

@Serializable
private data class GeminiContent(val parts: List<GeminiPart>)

@Serializable
private data class GeminiSafetySetting(val category: String, val threshold: String)

@Serializable
private data class GeminiThinkingConfig(
    val thinkingBudget: Int? = null,
    val thinkingLevel: String? = null,
)

@Serializable
private data class GeminiGenerationConfig(
    val thinkingConfig: GeminiThinkingConfig? = null,
    val mediaResolution: String,
)

@Serializable
private data class GeminiRequest(
    val contents: List<GeminiContent>,
    val safety_settings: List<GeminiSafetySetting>,
    val generationConfig: GeminiGenerationConfig,
)

@Serializable
private data class GeminiResponse(val candidates: List<GeminiCandidate> = emptyList())

@Serializable
private data class GeminiCandidate(val content: GeminiResponseContent = GeminiResponseContent())

@Serializable
private data class GeminiResponseContent(val parts: List<GeminiResponsePart> = emptyList())

// thought=true marks a Gemini 3 reasoning summary; text defaults so the
// signature-bearing final part decodes even when it carries no text key.
@Serializable
private data class GeminiResponsePart(val text: String = "", val thought: Boolean = false)

@Serializable
private data class GeminiErrorResponse(val error: GeminiErrorBody = GeminiErrorBody())

@Serializable
private data class GeminiErrorBody(val message: String = "", val status: String = "")

/** Outcome of a caption/transcript lookup for a video page. */
sealed interface CaptionFetchResult {
    /** Timedtext JSON in the shape the caption pipeline expects. */
    data class Captions(val timedTextJson: String) : CaptionFetchResult

    /** No captions and nothing to transcribe with — fall back to page text quietly. */
    data object None : CaptionFetchResult

    /**
     * Captions/transcription were expected but could not be obtained; [message] is
     * user-showable. [transient] failures (rate limit, network) may succeed on a
     * later attempt and shouldn't be remembered against the video.
     */
    data class Failed(val message: String, val transient: Boolean) : CaptionFetchResult
}

/**
 * Actively fetches the caption transcript of a YouTube video so AI features can work
 * on it instead of the noisy watch-page DOM. Caption tracks are looked up through the
 * InnerTube player API with the ANDROID client: the web player's timedtext URLs (in
 * ytInitialPlayerResponse or the watch page HTML) are gated by a proof-of-origin
 * token and return an empty body when fetched outside the player, while the ANDROID
 * client's URLs are served without it.
 *
 * For videos with no caption track at all, falls back to asking Gemini to watch the
 * video (the API accepts public YouTube URLs directly) when a Gemini key is
 * configured. Generated transcripts are cached permanently in Room so a video is
 * only ever transcribed once.
 */
class YouTubeCaptionFetcher(
    private val config: ConfigManager = AppServices.config,
    private val bookmarkManager: BookmarkManager = AppServices.bookmarkManager,
) {
    private val client = HttpClientProvider.client
    private val dualCaptionProcessor = DualCaptionProcessor(config)
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Returns [CaptionFetchResult.Captions] with timedtext JSON (the [TimedText]
     * shape the caption pipeline stores) when a caption track or transcript is
     * available. [onGeminiTranscribe] fires on the main thread right before a (slow)
     * Gemini transcription request starts — not on cache hits — so callers can tell
     * the user why the AI action is taking minutes instead of seconds.
     */
    suspend fun fetchCaption(
        pageUrl: String,
        onGeminiTranscribe: (() -> Unit)? = null,
    ): CaptionFetchResult {
        val videoId = extractVideoId(pageUrl) ?: return CaptionFetchResult.None
        val player = fetchPlayerResponse(videoId)
        val tracks = player?.captions?.tracklist?.captionTracks
            ?.filter { it.baseUrl.isNotEmpty() }
            .orEmpty()
        fetchTimedTextFromTracks(tracks)?.let { return CaptionFetchResult.Captions(it) }

        // Gemini can only watch videos the anonymous YouTube API can play. For
        // members-only / private / age-gated videos it would return a bare 403, so
        // report YouTube's own reason instead of attempting a doomed transcription.
        val playability = player?.playabilityStatus
        if (playability != null && playability.status.isNotEmpty() && playability.status != "OK") {
            return CaptionFetchResult.Failed(
                playability.reason.ifBlank { playability.status },
                transient = false,
            )
        }
        return fetchTranscriptWithGemini(videoId, onGeminiTranscribe)
    }

    private suspend fun fetchTimedTextFromTracks(tracks: List<YouTubeCaptionTrack>): String? {
        val track = pickTrack(tracks, platformDefaultLanguage()) ?: return null
        val captionJson = dualCaptionProcessor.processUrl(captionUrl(track.baseUrl)) ?: return null
        return captionJson.takeIf(::isTimedTextWithContent)
    }

    /**
     * Timedtext JSON for [pageUrl]'s caption track, translated to [locale] plus the
     * untranslated original — the dual-caption pair (`dual_caption_shim.js`). The
     * original may be null (translated alone still serves the in-page overlay, which
     * draws under the player's own caption); the pair is what native fullscreen
     * shows, where the page can't draw and the player renders nothing.
     *
     * Deliberately narrower than [fetchCaption]: no Gemini fallback and no transcript
     * cache. The overlay is decoration on top of the player's own captions, so a video
     * without a caption track simply doesn't get a second line — it must never trigger
     * a minutes-long transcription behind the user's back.
     */
    suspend fun fetchDualCaptionTracks(pageUrl: String, locale: String): Pair<String, String?>? {
        if (locale.isBlank()) return null
        val videoId = extractVideoId(pageUrl) ?: return null
        val tracks = fetchPlayerResponse(videoId)?.captions?.tracklist?.captionTracks
            ?.filter { it.baseUrl.isNotEmpty() }
            .orEmpty()
        val track = pickTrack(tracks, platformDefaultLanguage()) ?: return null
        // `tlang` asks YouTube for the machine translation of that track; the
        // ANDROID client's URLs are served without a proof-of-origin token.
        val translated = fetchTimedText(captionUrl(track.baseUrl) + "&tlang=$locale")
            ?.takeIf(::isTimedTextWithContent) ?: return null
        val original = fetchTimedText(captionUrl(track.baseUrl))
            ?.takeIf(::isTimedTextWithContent)
        return translated to original
    }

    private suspend fun fetchTimedText(url: String): String? = try {
        val response = client.get(url) {
            header("User-Agent", ANDROID_CLIENT_USER_AGENT)
            timeout { requestTimeoutMillis = 10_000 }
        }
        if (response.status.value == 200) response.bodyAsText() else null
    } catch (e: Exception) {
        null
    }

    private suspend fun fetchPlayerResponse(videoId: String): PlayerResponse? = try {
        val response = client.post(PLAYER_API_URL) {
            contentType(ContentType.Application.Json)
            header("User-Agent", ANDROID_CLIENT_USER_AGENT)
            setBody(playerRequestBody(videoId))
            timeout { requestTimeoutMillis = 10_000 }
        }
        if (response.status.value != 200) null
        else json.decodeFromString(PlayerResponse.serializer(), response.bodyAsText())
    } catch (e: Exception) {
        null
    }

    private suspend fun fetchTranscriptWithGemini(
        videoId: String,
        onTranscribeStart: (() -> Unit)?,
    ): CaptionFetchResult {
        if (config.ai.geminiApiKey.isBlank()) return CaptionFetchResult.None

        bookmarkManager.getVideoTranscript(videoId)?.let {
            return CaptionFetchResult.Captions(transcriptToTimedTextJson(it.transcript))
        }

        onTranscribeStart?.let { withContext(Dispatchers.Main) { it() } }
        return when (val outcome = requestGeminiTranscript(videoId)) {
            is GeminiOutcome.Transcript -> {
                bookmarkManager.insertVideoTranscript(
                    VideoTranscript(videoId, outcome.text, System.currentTimeMillis())
                )
                CaptionFetchResult.Captions(transcriptToTimedTextJson(outcome.text))
            }
            // The transcription prompt asks for empty output when there's no speech;
            // fall back to page text without complaining.
            GeminiOutcome.NoSpeech -> CaptionFetchResult.None
            is GeminiOutcome.Error ->
                CaptionFetchResult.Failed(outcome.message, outcome.transient)
        }
    }

    private sealed interface GeminiOutcome {
        data class Transcript(val text: String) : GeminiOutcome
        data object NoSpeech : GeminiOutcome
        data class Error(val message: String, val transient: Boolean, val httpCode: Int = 0) : GeminiOutcome
    }

    private suspend fun requestGeminiTranscript(videoId: String): GeminiOutcome {
        val model = config.ai.geminiTranscribeModel.ifBlank { AiConfig.DEFAULT_GEMINI_TRANSCRIBE_MODEL }
        val outcome = postGenerateContent(model, geminiRequestBody(videoId, thinkingConfigFor(model)))
        // Older and newer Gemini families accept different thinking knobs.
        return if (outcome is GeminiOutcome.Error && outcome.httpCode == 400) {
            postGenerateContent(model, geminiRequestBody(videoId, null))
        } else outcome
    }

    private fun thinkingConfigFor(model: String): GeminiThinkingConfig =
        if (model.startsWith("gemini-2")) GeminiThinkingConfig(thinkingBudget = 0)
        else GeminiThinkingConfig(thinkingLevel = "low")

    private suspend fun postGenerateContent(model: String, body: String): GeminiOutcome = try {
        val response = client.post("$GEMINI_API_PREFIX$model:generateContent") {
            contentType(ContentType.Application.Json)
            header("x-goog-api-key", config.ai.geminiApiKey)
            setBody(body)
            timeout { requestTimeoutMillis = 600_000 }
        }
        val code = response.status.value
        val body = response.bodyAsText()
        if (code != 200) {
            GeminiOutcome.Error(
                "Gemini ($code): ${parseGeminiError(body)}",
                transient = code == 429 || code >= 500,
                httpCode = code,
            )
        } else {
            val text = json.decodeFromString(GeminiResponse.serializer(), body)
                .candidates.firstOrNull()
                ?.content?.parts
                // A model may still include thinking output even when asked for less.
                ?.filterNot { it.thought }
                ?.joinToString("") { it.text }
                ?.trim()
            if (text.isNullOrBlank()) GeminiOutcome.NoSpeech
            else GeminiOutcome.Transcript(text)
        }
    } catch (e: Exception) {
        GeminiOutcome.Error(e.message ?: "network error", transient = true)
    }

    private fun parseGeminiError(errorBody: String): String = try {
        val error = json.decodeFromString(GeminiErrorResponse.serializer(), errorBody).error
        error.message.ifBlank { error.status.ifBlank { "unknown error" } }
    } catch (e: Exception) {
        "unknown error"
    }

    private fun geminiRequestBody(videoId: String, thinkingConfig: GeminiThinkingConfig?): String {
        val request = GeminiRequest(
            contents = listOf(
                GeminiContent(
                    parts = listOf(
                        GeminiPart(fileData = GeminiFileData(fileUri = "https://www.youtube.com/watch?v=$videoId")),
                        GeminiPart(text = TRANSCRIBE_PROMPT),
                    )
                )
            ),
            safety_settings = listOf(
                GeminiSafetySetting("HARM_CATEGORY_SEXUALLY_EXPLICIT", "BLOCK_NONE"),
                GeminiSafetySetting("HARM_CATEGORY_HATE_SPEECH", "BLOCK_NONE"),
                GeminiSafetySetting("HARM_CATEGORY_HARASSMENT", "BLOCK_ONLY_HIGH"),
                GeminiSafetySetting("HARM_CATEGORY_DANGEROUS_CONTENT", "BLOCK_NONE"),
            ),
            generationConfig = GeminiGenerationConfig(
                thinkingConfig = thinkingConfig,
                // Transcription only needs the audio track; low resolution cuts the
                // video-frame token cost roughly 4x, which matters on the free tier.
                mediaResolution = "MEDIA_RESOLUTION_LOW",
            ),
        )
        return json.encodeToString(GeminiRequest.serializer(), request)
    }

    private fun isTimedTextWithContent(jsonString: String): Boolean = try {
        json.decodeFromString(TimedText.serializer(), jsonString)
            .events.any { event -> event.segs?.any { it.utf8.isNotBlank() } == true }
    } catch (e: Exception) {
        false
    }

    companion object {
        private const val PLAYER_API_URL = "https://www.youtube.com/youtubei/v1/player"
        private const val GEMINI_API_PREFIX =
            "https://generativelanguage.googleapis.com/v1beta/models/"
        private const val ANDROID_CLIENT_USER_AGENT =
            "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip"
        private const val TRANSCRIBE_PROMPT =
            "Transcribe all spoken content of this video in its original spoken language. " +
                    "Output only the transcript as plain text paragraphs. Do not include " +
                    "timestamps, speaker labels, or any commentary. If the video has no " +
                    "speech, output nothing."
        private val videoIdPattern = Regex("^[A-Za-z0-9_-]{6,20}$")
        private val timedTextJson = Json { ignoreUnknownKeys = true }

        // hl localizes playabilityStatus.reason, which is shown to the user on failure.
        private fun playerRequestBody(videoId: String): String {
            val hl = platformDefaultLanguage().ifBlank { "en" }
            return """{"context":{"client":{"clientName":"ANDROID","clientVersion":"20.10.38","androidSdkVersion":30,"hl":"$hl"}},"videoId":"$videoId"}"""
        }

        fun isVideoUrl(url: String?): Boolean = url != null && extractVideoId(url) != null

        /**
         * Android splits the URL with java.net.URI; this walks the string instead
         * (the port's [info.plateaukao.einkbro.util.Uri] only resolves the host)
         * but keeps the same host/path/query decomposition.
         */
        fun extractVideoId(url: String): String? = try {
            val afterScheme = url.substringAfter("://", "")
            if (afterScheme.isEmpty()) {
                null
            } else {
                val authority = afterScheme.substringBefore('/')
                    .substringBefore('?').substringBefore('#')
                val host = authority.substringAfterLast('@').substringBefore(':')
                    .removePrefix("www.").removePrefix("m.")
                val rest = afterScheme.substring(authority.length)
                val path = rest.substringBefore('?').substringBefore('#')
                val rawQuery = rest.substringAfter('?', "").substringBefore('#')
                when {
                    host == "youtu.be" -> path.trim('/').substringBefore('/')

                    host.endsWith("youtube.com") && path == "/watch" ->
                        rawQuery.split('&')
                            .firstOrNull { it.startsWith("v=") }
                            ?.substringAfter('=')

                    host.endsWith("youtube.com") &&
                            (path.startsWith("/shorts/") || path.startsWith("/live/")) ->
                        path.split('/').getOrNull(2)

                    else -> null
                }?.takeIf { videoIdPattern.matches(it) }
            }
        } catch (e: Exception) {
            null
        }

        fun pickTrack(
            tracks: List<YouTubeCaptionTrack>,
            preferredLanguage: String,
        ): YouTubeCaptionTrack? {
            val matchesLanguage = { track: YouTubeCaptionTrack ->
                preferredLanguage.isNotBlank() && track.languageCode.startsWith(preferredLanguage)
            }
            return tracks.firstOrNull { it.kind != "asr" && matchesLanguage(it) }
                ?: tracks.firstOrNull { it.kind != "asr" }
                ?: tracks.firstOrNull(matchesLanguage)
                ?: tracks.firstOrNull()
        }

        // The ANDROID client hands out srv3 (XML) URLs; TimedText needs json3.
        fun captionUrl(baseUrl: String): String {
            val absolute =
                if (baseUrl.startsWith("/")) "https://www.youtube.com$baseUrl" else baseUrl
            return if (absolute.contains("fmt=")) {
                absolute.replace(Regex("fmt=[^&]*"), "fmt=json3")
            } else {
                "$absolute&fmt=json3"
            }
        }

        // Wraps a plain-text transcript in the TimedText shape so it flows through the
        // same dualCaption pipeline (getRawText, TTS, EPUB export) as real captions.
        fun transcriptToTimedTextJson(transcript: String): String {
            val events = transcript.split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { line -> Event(segs = mutableListOf(Segment(utf8 = line))) }
            return timedTextJson.encodeToString(
                TimedText.serializer(),
                TimedText(events = events.toMutableList())
            )
        }
    }
}
