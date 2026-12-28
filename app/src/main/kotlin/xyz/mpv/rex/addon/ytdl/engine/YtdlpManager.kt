package xyz.mpv.rex.addon.ytdl.engine

import android.content.Context
import android.util.Log
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import xyz.mpv.rex.addon.ytdl.model.ChapterRef
import xyz.mpv.rex.addon.ytdl.model.ExtractionOptions
import xyz.mpv.rex.addon.ytdl.model.PlaylistEntry
import xyz.mpv.rex.addon.ytdl.model.PlaylistResult
import xyz.mpv.rex.addon.ytdl.model.AudioTrackRef
import xyz.mpv.rex.addon.ytdl.model.StreamResolutionResult
import xyz.mpv.rex.addon.ytdl.model.VideoQuality
import xyz.mpv.rex.addon.ytdl.model.YtdlpInstallationInfo
import xyz.mpv.rex.addon.ytdl.model.YtdlpReleaseChannel
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

object YtdlpManager {
    private const val TAG = "YtdlpManager"
    private const val YTDL_DIR = "ytdl"
    private const val PLAYBACK_RUNTIME_VERSION = "2"
    private const val PLAYBACK_RUNTIME_VERSION_FILE = "playback-runtime-version"
    private const val MAX_IMPORTED_PLAYLIST_ENTRIES = 5_000

    private val installMutex = Mutex()
    private val _installationInfo = MutableStateFlow<YtdlpInstallationInfo?>(null)
    val installationInfo: StateFlow<YtdlpInstallationInfo?> = _installationInfo.asStateFlow()

    @Volatile
    private var runtimeAssetsPrepared = false

    fun getYtdlDir(context: Context): File =
        File(context.filesDir, YTDL_DIR).apply { if (!exists()) mkdirs() }

    fun getQuickJsPath(context: Context): String =
        File(context.applicationInfo.nativeLibraryDir, "libqjs.so").absolutePath

    fun isInstalled(context: Context): Boolean {
        val ytDlp = File(getYtdlDir(context), "yt-dlp")
        return ytDlp.isFile && ytDlp.length() > 0L
    }

    private fun ensurePython(context: Context): Python {
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(context.applicationContext))
        }
        return Python.getInstance()
    }

    suspend fun refreshInstallationInfo(context: Context): YtdlpInstallationInfo =
        withContext(Dispatchers.IO) {
            installMutex.withLock {
                readInstallationInfo(context).also { info -> _installationInfo.value = info }
            }
        }

    suspend fun ensureReady(context: Context, onLog: (String) -> Unit = {}): Boolean =
        withContext(Dispatchers.IO) {
            installMutex.withLock {
                if (!prepareRuntimeAssets(context, onLog)) return@withLock false
                if (isInstalled(context)) return@withLock true
                installYtdlp(context, nightly = false, onLog = onLog)
            }
        }

    suspend fun runInstall(context: Context, onLog: (String) -> Unit = {}): Boolean =
        withContext(Dispatchers.IO) {
            installMutex.withLock {
                if (!prepareRuntimeAssets(context, onLog)) return@withLock false
                installYtdlp(context, nightly = false, onLog = onLog)
            }
        }

    suspend fun runUpdate(
        context: Context,
        nightly: Boolean = false,
        onLog: (String) -> Unit = {},
    ): Boolean =
        withContext(Dispatchers.IO) {
            installMutex.withLock {
                onLog(if (nightly) "Updating yt-dlp to nightly channel...\n" else "Updating yt-dlp...\n")
                installYtdlp(context, nightly = nightly, onLog = onLog)
            }
        }

    suspend fun resolveStream(
        context: Context,
        url: String,
        options: ExtractionOptions = ExtractionOptions(),
        onLog: (String) -> Unit = {},
    ): StreamResolutionResult =
        withContext(Dispatchers.IO) {
            try {
                if (!ensureReady(context, onLog)) {
                    return@withContext StreamResolutionResult.failure("yt-dlp engine could not be initialized")
                }

                val ytdlFile = File(getYtdlDir(context), "yt-dlp")
                val quickJs = File(getQuickJsPath(context))
                val certFile = File(context.filesDir, "cacert.pem")

                val cliArgs = buildList {
                    add("--ignore-config")
                    add("--no-playlist")
                    add("--dump-single-json")
                    add("--skip-download")
                    add("--no-warnings")
                    add("--no-progress")
                    add("--ignore-errors")

                    if (quickJs.isFile) {
                        add("--js-runtimes")
                        add("quickjs:${quickJs.absolutePath}")
                    }

                    val formatStr = options.format?.takeIf(String::isNotBlank) ?: "bestvideo+bestaudio/best"
                    add("--format")
                    add(formatStr)

                    options.userAgent?.takeIf(String::isNotBlank)?.let {
                        add("--user-agent")
                        add(it)
                    }
                    options.referer?.takeIf(String::isNotBlank)?.let {
                        add("--referer")
                        add(it)
                    }
                    options.proxy?.takeIf(String::isNotBlank)?.let {
                        add("--proxy")
                        add(it)
                    }
                    options.extractorArgs?.takeIf(String::isNotBlank)?.let {
                        add("--extractor-args")
                        add(it)
                    }
                    if (options.geoBypass) {
                        add("--geo-bypass")
                    }
                    options.cookiesFilePath?.takeIf(String::isNotBlank)?.let {
                        add("--cookies")
                        add(it)
                    }

                    val subtitleOpts = resolveSubtitleOptions(options.rawOptions)
                    val hasSubFormat = options.rawOptions.any { (k, v) ->
                        k.removePrefix("--").equals("sub-format", ignoreCase = true) && v.isNotBlank()
                    }
                    if ((subtitleOpts.writeSubs == true || subtitleOpts.writeAutoSubs == true) && !hasSubFormat) {
                        add("--sub-format=vtt/srt/best")
                    }
                    addAll(buildRawOptionArgs(options.rawOptions, isPlaylist = false))
                }

                val py = ensurePython(context)
                val rexYtdl = py.getModule("rex_ytdl")
                val cliArgsJson = JSONArray(cliArgs).toString()

                val jsonOutput = rexYtdl.callAttr(
                    "extract_media",
                    ytdlFile.absolutePath,
                    if (quickJs.isFile) quickJs.absolutePath else null,
                    url,
                    cliArgsJson,
                    if (certFile.isFile) certFile.absolutePath else null
                )?.toString()

                if (jsonOutput.isNullOrBlank()) {
                    return@withContext StreamResolutionResult.failure("yt-dlp returned empty metadata")
                }

                parseStreamMetadata(jsonOutput, options.rawOptions)
                    ?: StreamResolutionResult.failure("Unable to parse stream metadata from yt-dlp output")
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                Log.e(TAG, "Failed to resolve stream", e)
                StreamResolutionResult.failure("Extraction error: ${e.message}")
            }
        }

    suspend fun extractPlaylist(
        context: Context,
        url: String,
        options: ExtractionOptions = ExtractionOptions(),
        onLog: (String) -> Unit = {},
    ): PlaylistResult =
        withContext(Dispatchers.IO) {
            try {
                if (!ensureReady(context, onLog)) {
                    return@withContext PlaylistResult.failure(url, "yt-dlp engine is not ready")
                }

                val ytdlFile = File(getYtdlDir(context), "yt-dlp")
                val quickJs = File(getQuickJsPath(context))
                val certFile = File(context.filesDir, "cacert.pem")

                val cliArgs = buildList {
                    add("--ignore-config")
                    add("--flat-playlist")
                    add("--dump-single-json")
                    add("--yes-playlist")
                    add("--skip-download")
                    add("--no-warnings")
                    add("--no-progress")
                    add("--ignore-errors")
                    add("--playlist-end")
                    add(
                        (options.playlistLimit?.takeIf { it > 0 }
                            ?.coerceAtMost(MAX_IMPORTED_PLAYLIST_ENTRIES)
                            ?: MAX_IMPORTED_PLAYLIST_ENTRIES)
                            .toString()
                    )

                    if (quickJs.isFile) {
                        add("--js-runtimes")
                        add("quickjs:${quickJs.absolutePath}")
                    }

                    options.userAgent?.takeIf(String::isNotBlank)?.let { ua ->
                        if (isYouTubeUrl(url) && isMobileUserAgent(ua)) {
                            // YouTube serves a mobile singleColumn layout for mobile UAs, which
                            // yt-dlp's YoutubeTabIE cannot parse ("Unable to recognize tab page").
                            Log.w(TAG, "Ignoring mobile User-Agent for YouTube playlist extraction")
                        } else {
                            add("--user-agent")
                            add(ua)
                        }
                    }
                    options.referer?.takeIf(String::isNotBlank)?.let {
                        add("--referer")
                        add(it)
                    }
                    options.proxy?.takeIf(String::isNotBlank)?.let {
                        add("--proxy")
                        add(it)
                    }
                    options.extractorArgs?.takeIf(String::isNotBlank)?.let {
                        add("--extractor-args")
                        add(it)
                    }
                    options.cookiesFilePath?.takeIf(String::isNotBlank)?.let {
                        add("--cookies")
                        add(it)
                    }
                    if (options.geoBypass) {
                        add("--geo-bypass")
                    }

                    addAll(
                        buildRawOptionArgs(
                            options.rawOptions,
                            isPlaylist = true,
                            isYouTubePlaylist = isYouTubeUrl(url),
                        )
                    )
                }

                val py = ensurePython(context)
                val rexYtdl = py.getModule("rex_ytdl")
                val cliArgsJson = JSONArray(cliArgs).toString()

                val jsonOutput = rexYtdl.callAttr(
                    "extract_media",
                    ytdlFile.absolutePath,
                    if (quickJs.isFile) quickJs.absolutePath else null,
                    url,
                    cliArgsJson,
                    if (certFile.isFile) certFile.absolutePath else null
                )?.toString()

                if (jsonOutput.isNullOrBlank()) {
                    return@withContext PlaylistResult.failure(url, "yt-dlp returned empty playlist output")
                }

                parsePlaylistMetadata(url, jsonOutput)
                    ?: PlaylistResult.failure(url, "No playlist items found")
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                Log.e(TAG, "Failed to extract playlist", e)
                PlaylistResult.failure(url, "Playlist extraction error: ${e.message}")
            }
        }

    internal fun parseStreamMetadata(
        payload: String,
        rawOptions: List<Pair<String, String>> = emptyList(),
    ): StreamResolutionResult? {
        return runCatching {
            val root = JSONObject(payload)
            val title = root.optionalString("title")
            val duration = root.optDouble("duration", 0.0).toInt()
            val thumbnail = root.optionalString("thumbnail")
            val uploader = root.optionalString("uploader") ?: root.optionalString("channel")

            val headersMap = mutableMapOf<String, String>()
            val safeHeaderNames = setOf("User-Agent", "Referer", "Cookie", "Origin")
            root.optJSONObject("http_headers")?.let { headersJson ->
                val keys = headersJson.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (safeHeaderNames.any { it.equals(key, ignoreCase = true) }) {
                        headersJson.optString(key).takeIf(String::isNotBlank)?.let { value ->
                            headersMap[key] = value
                        }
                    }
                }
            }

            val subtitlesMap = extractSubtitles(root, rawOptions)

            var videoUrl: String? = null
            var audioUrl: String? = null

            val requestedFormats = root.optJSONArray("requested_formats")
            if (requestedFormats != null && requestedFormats.length() >= 2) {
                val f0 = requestedFormats.getJSONObject(0)
                val f1 = requestedFormats.getJSONObject(1)

                val v0 = f0.optionalString("vcodec") != null && f0.optionalString("vcodec") != "none"
                val v1 = f1.optionalString("vcodec") != null && f1.optionalString("vcodec") != "none"

                if (v0 && !v1) {
                    videoUrl = f0.optionalString("url")
                    audioUrl = f1.optionalString("url")
                } else if (v1 && !v0) {
                    videoUrl = f1.optionalString("url")
                    audioUrl = f0.optionalString("url")
                } else {
                    videoUrl = f0.optionalString("url")
                    audioUrl = f1.optionalString("url")
                }

                if (headersMap.isEmpty()) {
                    f0.optJSONObject("http_headers")?.let { hJson ->
                        val keys = hJson.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            if (safeHeaderNames.any { it.equals(k, ignoreCase = true) }) {
                                hJson.optString(k).takeIf(String::isNotBlank)?.let { v -> headersMap[k] = v }
                            }
                        }
                    }
                }
            } else {
                videoUrl = root.optionalString("url")
            }

            if (videoUrl.isNullOrBlank()) {
                return null
            }

            val availableQualities = extractAvailableQualities(root, videoUrl, audioUrl)
            val audioTracks = extractAudioTracks(root, audioUrl)
            val chapters = extractChapters(root)

            StreamResolutionResult(
                isSuccess = true,
                videoUrl = videoUrl,
                audioUrl = audioUrl,
                audioTracks = audioTracks,
                title = title,
                durationSeconds = duration,
                thumbnailUrl = thumbnail,
                uploader = uploader,
                httpHeaders = headersMap,
                subtitles = subtitlesMap,
                chapters = chapters,
                availableQualities = availableQualities,
            )
        }.getOrNull()
    }

    internal fun parsePlaylistMetadata(source: String, payload: String): PlaylistResult? {
        return runCatching {
            val root = JSONObject(payload)
            val entriesJson = root.optJSONArray("entries") ?: return null
            val entries = ArrayList<PlaylistEntry>(entriesJson.length().coerceAtMost(MAX_IMPORTED_PLAYLIST_ENTRIES))
            val seenUrls = HashSet<String>()

            for (index in 0 until minOf(entriesJson.length(), MAX_IMPORTED_PLAYLIST_ENTRIES)) {
                val item = entriesJson.optJSONObject(index) ?: continue
                val id = item.optionalString("id")
                val url = sequenceOf("webpage_url", "original_url", "url")
                    .mapNotNull { item.optionalString(it) }
                    .firstOrNull { it.startsWith("http://", true) || it.startsWith("https://", true) }
                    ?: (if (id != null) "https://www.youtube.com/watch?v=$id" else null)
                    ?: continue

                val title = sequenceOf("title", "fulltitle", "id")
                    .mapNotNull { item.optionalString(it) }
                    .firstOrNull() ?: "Video ${entries.size + 1}"

                val artist = sequenceOf("artist", "creator", "uploader", "channel")
                    .mapNotNull { item.optionalString(it) }
                    .firstOrNull()

                val duration = item.optDouble("duration", 0.0).toInt()

                // Skip unplayable YouTube placeholder entries emitted by --flat-playlist
                val isUnavailablePlaceholder =
                    (title == "[Deleted video]" || title == "[Private video]") &&
                        artist == null &&
                        duration <= 0
                if (isUnavailablePlaceholder) continue

                if (!seenUrls.add(url)) continue

                val thumbnail = item.optionalString("thumbnail")
                    ?: extractBestThumbnailUrl(item.optJSONArray("thumbnails"))
                    ?: (if (id != null) "https://i.ytimg.com/vi/$id/hqdefault.jpg" else null)

                entries += PlaylistEntry(
                    id = id,
                    url = url,
                    title = title,
                    artist = artist,
                    thumbnailUrl = thumbnail,
                    durationSeconds = duration,
                )
            }

            PlaylistResult(
                isSuccess = true,
                sourceUrl = source,
                title = root.optionalString("title") ?: "Playlist",
                entries = entries,
                totalCount = root.optInt("playlist_count", 0),
            )
        }.getOrNull()
    }

    private fun extractBestThumbnailUrl(thumbnails: JSONArray?): String? {
        if (thumbnails == null || thumbnails.length() == 0) return null
        var bestUrl: String? = null
        var bestArea = -1L
        for (i in 0 until thumbnails.length()) {
            val obj = thumbnails.optJSONObject(i) ?: continue
            val url = obj.optionalString("url") ?: continue
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue
            val w = obj.optLong("width", 0L)
            val h = obj.optLong("height", 0L)
            val area = w * h
            if (bestUrl == null || area >= bestArea) {
                bestUrl = url
                bestArea = area
            }
        }
        return bestUrl
    }

    private fun readInstallationInfo(context: Context): YtdlpInstallationInfo {
        val ytdlFile = File(getYtdlDir(context), "yt-dlp")
        if (!ytdlFile.isFile || ytdlFile.length() == 0L) {
            return YtdlpInstallationInfo(isInstalled = false)
        }
        return try {
            val py = ensurePython(context)
            val rexYtdl = py.getModule("rex_ytdl")
            val payload = rexYtdl.callAttr("get_version_info", ytdlFile.absolutePath)?.toString()
            if (!payload.isNullOrBlank()) {
                parseInstallationInfo(payload) ?: YtdlpInstallationInfo(isInstalled = true)
            } else {
                YtdlpInstallationInfo(isInstalled = true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query yt-dlp version info: ${e.message}", e)
            YtdlpInstallationInfo(isInstalled = true)
        }
    }

    private fun parseInstallationInfo(payload: String): YtdlpInstallationInfo? =
        runCatching {
            val json = JSONObject(payload)
            val version = json.optionalString("version")
            val channel = json.optionalString("channel")
            val origin = json.optionalString("origin")
            YtdlpInstallationInfo(
                isInstalled = true,
                version = version,
                channel = YtdlpReleaseChannel.resolve(channel, origin, version),
                commitHash = json.optionalString("commit"),
                origin = origin,
                variant = json.optionalString("variant"),
            )
        }.onFailure { error ->
            Log.w(TAG, "Failed to parse installed yt-dlp metadata", error)
        }.getOrNull()

    private fun installYtdlp(
        context: Context,
        nightly: Boolean = false,
        onLog: (String) -> Unit,
    ): Boolean {
        prepareRuntimeAssets(context, onLog)
        val ytdlFile = File(getYtdlDir(context), "yt-dlp")
        return try {
            val py = ensurePython(context)
            val rexYtdl = py.getModule("rex_ytdl")
            val logCallback = { msg: String -> onLog(msg) }

            rexYtdl.callAttr("download_ytdlp", ytdlFile.absolutePath, nightly, logCallback)
            val installed = isInstalled(context)
            if (installed) {
                markPlaybackRuntimeReady(context)
            }
            _installationInfo.value = readInstallationInfo(context)
            installed
        } catch (e: Exception) {
            Log.e(TAG, "Failed to download/install yt-dlp", e)
            onLog("Installation failed: ${e.message}\n")
            false
        }
    }

    private fun prepareRuntimeAssets(context: Context, onLog: (String) -> Unit = {}): Boolean {
        if (!runtimeAssetsPrepared) {
            val certFile = File(context.filesDir, "cacert.pem")
            copyAssetFile(context, "cacert.pem", certFile)
            runtimeAssetsPrepared = certFile.isFile && certFile.length() > 0L
        }
        if (!runtimeAssetsPrepared) onLog("Failed to prepare bundled certificate assets.\n")
        return runtimeAssetsPrepared
    }

    private fun copyAssetFile(context: Context, assetPath: String, outFile: File): Boolean {
        return try {
            context.assets.open(assetPath).use { input ->
                val size = input.available().toLong()
                if (outFile.exists() && outFile.length() == size) {
                    return true
                }
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output)
                }
                true
            }
        } catch (e: IOException) {
            Log.e(TAG, "Failed to copy asset: $assetPath", e)
            false
        }
    }

    private fun markPlaybackRuntimeReady(context: Context) {
        runCatching {
            File(getYtdlDir(context), PLAYBACK_RUNTIME_VERSION_FILE).writeText(PLAYBACK_RUNTIME_VERSION)
        }.onFailure { error ->
            Log.w(TAG, "Failed to persist runtime version", error)
        }
    }

    private fun extractAvailableQualities(
        root: JSONObject,
        selectedVideoUrl: String?,
        selectedAudioUrl: String?,
    ): List<VideoQuality> {
        val formatsJson = root.optJSONArray("formats") ?: return emptyList()

        // 1. Identify best audio stream URL
        var bestAudioUrl = selectedAudioUrl
        if (bestAudioUrl.isNullOrBlank()) {
            var highestAudioBitrate = -1.0
            for (i in 0 until formatsJson.length()) {
                val f = formatsJson.optJSONObject(i) ?: continue
                val vcodec = f.optionalString("vcodec")
                val acodec = f.optionalString("acodec")
                val url = f.optionalString("url") ?: continue
                if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) continue
                if ((vcodec == null || vcodec == "none") && (acodec != null && acodec != "none")) {
                    val abr = f.optDouble("abr", f.optDouble("tbr", 0.0))
                    if (abr > highestAudioBitrate) {
                        highestAudioBitrate = abr
                        bestAudioUrl = url
                    }
                }
            }
        }

        data class CandidateFormat(
            val formatId: String,
            val height: Int,
            val width: Int,
            val fps: Int,
            val vcodec: String,
            val acodec: String?,
            val ext: String,
            val note: String,
            val bitrate: Long,
            val url: String,
            val isVideoOnly: Boolean,
        )

        val candidates = mutableListOf<CandidateFormat>()
        for (i in 0 until formatsJson.length()) {
            val f = formatsJson.optJSONObject(i) ?: continue
            val vcodec = f.optionalString("vcodec") ?: continue
            if (vcodec == "none") continue // Skip pure audio

            val ext = f.optionalString("ext") ?: ""
            val note = f.optionalString("format_note") ?: ""
            val protocol = f.optionalString("protocol") ?: ""
            // Exclude storyboards and mhtml
            if (ext.equals("mhtml", ignoreCase = true) ||
                note.contains("storyboard", ignoreCase = true) ||
                protocol.contains("mhtml", ignoreCase = true)) {
                continue
            }

            val url = f.optionalString("url") ?: continue
            if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
                continue
            }

            var height = f.optInt("height", 0)
            if (height <= 0) {
                height = parseHeight(note) ?: parseHeight(f.optionalString("resolution")) ?: 0
            }
            if (height <= 0) continue

            val width = f.optInt("width", 0)
            val fps = f.optDouble("fps", 0.0).toInt()
            val acodec = f.optionalString("acodec")
            val isVideoOnly = acodec == null || acodec == "none"
            val bitrate = (f.optDouble("tbr", f.optDouble("vbr", 0.0)) * 1000).toLong()
            val formatId = f.optionalString("format_id") ?: "$i"

            candidates.add(
                CandidateFormat(
                    formatId = formatId,
                    height = height,
                    width = width,
                    fps = fps,
                    vcodec = vcodec,
                    acodec = acodec,
                    ext = ext,
                    note = note,
                    bitrate = bitrate,
                    url = url,
                    isVideoOnly = isVideoOnly,
                )
            )
        }

        if (candidates.isEmpty()) return emptyList()

        // Group by (height, isHighFps)
        val grouped = candidates.groupBy { candidate ->
            val is60 = candidate.fps >= 50
            Pair(candidate.height, is60)
        }

        val resultQualities = mutableListOf<VideoQuality>()
        for ((groupKey, groupCandidates) in grouped) {
            val (height, is60) = groupKey

            // Pick the best format for this resolution (prioritizing the selected video URL if in this group)
            val bestCandidate = groupCandidates.firstOrNull { it.url == selectedVideoUrl }
                ?: groupCandidates.firstOrNull { it.url.substringBefore("?") == selectedVideoUrl?.substringBefore("?") }
                ?: groupCandidates.maxWithOrNull(
                    compareBy<CandidateFormat> { candidate ->
                        val vc = candidate.vcodec.lowercase()
                        when {
                            height <= 1080 && (vc.startsWith("avc") || vc.startsWith("h264")) -> 3
                            height > 1080 && (vc.startsWith("vp9") || vc.startsWith("vp09")) -> 3
                            vc.startsWith("vp9") || vc.startsWith("vp09") -> 2
                            vc.startsWith("av01") || vc.startsWith("av1") -> 1
                            else -> 0
                        }
                    }.thenBy { it.bitrate }
                ) ?: continue

            val label = buildString {
                append("${height}p")
                if (is60) append("60")
                if (height >= 2160) append(" (4K)")
                else if (height >= 1440) append(" (2K)")
            }

            val friendlyCodec = when {
                bestCandidate.vcodec.startsWith("avc", ignoreCase = true) -> "AVC"
                bestCandidate.vcodec.startsWith("vp9", ignoreCase = true) ||
                bestCandidate.vcodec.startsWith("vp09", ignoreCase = true) -> "VP9"
                bestCandidate.vcodec.startsWith("av01", ignoreCase = true) ||
                bestCandidate.vcodec.startsWith("av1", ignoreCase = true) -> "AV1"
                else -> bestCandidate.vcodec
            }

            resultQualities.add(
                VideoQuality(
                    id = bestCandidate.formatId,
                    label = label,
                    height = height,
                    width = bestCandidate.width,
                    fps = bestCandidate.fps,
                    codec = friendlyCodec,
                    bitrate = bestCandidate.bitrate,
                    videoUrl = bestCandidate.url,
                    audioUrl = if (bestCandidate.isVideoOnly) bestAudioUrl else null,
                    isDASH = bestCandidate.isVideoOnly && !bestAudioUrl.isNullOrBlank(),
                    isAudioOnly = false,
                )
            )
        }

        // Sort descending by height, then fps
        resultQualities.sortWith(compareByDescending<VideoQuality> { it.height }.thenByDescending { it.fps })

        // If audio stream is available, append "Audio Only"
        if (!bestAudioUrl.isNullOrBlank()) {
            resultQualities.add(
                VideoQuality(
                    id = "audio_only",
                    label = "Audio Only",
                    videoUrl = bestAudioUrl,
                    audioUrl = null,
                    isDASH = false,
                    isAudioOnly = true,
                )
            )
        }

        return resultQualities
    }

    /**
     * Collects yt-dlp's `chapters` array (`[{start_time, title}]`, e.g. YouTube chapters) into
     * chapter markers the host can apply to mpv's `chapter-list` after the file loads.
     *
     * Entries without a usable start time are skipped; blank titles get the same
     * `Chapter NN` fallback mpv's own ytdl_hook uses. Results are sorted by start time.
     */
    private fun extractChapters(root: JSONObject): List<ChapterRef> {
        val chaptersJson = root.optJSONArray("chapters") ?: return emptyList()
        val chapters = ArrayList<ChapterRef>(chaptersJson.length())
        for (i in 0 until chaptersJson.length()) {
            val obj = chaptersJson.optJSONObject(i) ?: continue
            val start = obj.optDouble("start_time", Double.NaN)
            if (start.isNaN() || start < 0.0) continue
            val title = obj.optionalString("title") ?: "Chapter %02d".format(chapters.size + 1)
            chapters.add(ChapterRef(startTimeSeconds = start, title = title))
        }
        return chapters.sortedWith(compareBy<ChapterRef> { it.startTimeSeconds }.thenBy { it.title })
    }

    /**
     * Collects one alternate audio track per distinct language, excluding the
     * primary audio already chosen for the EDL merge.
     *
     * yt-dlp exposes every audio rendition of a video as a separate audio-only
     * format (e.g. opus 50k/70k/130k plus aac 128k for a single language). Treating
     * each as its own selectable track made the player attach a dozen extra HTTP
     * streams on load — the source of the bandwidth spike — and destabilised track
     * ids. We therefore group by language and keep only the highest-bitrate
     * rendition of each language, which is what a "multi-audio" selector needs.
     *
     * Returns empty when the video has only the primary audio language.
     */
    private fun extractAudioTracks(root: JSONObject, primaryAudioUrl: String?): List<AudioTrackRef> {
        val formatsJson = root.optJSONArray("formats") ?: return emptyList()

        // Primary audio's own language is already playing, so it must not be
        // offered as a duplicate alternate track.
        val primaryLangNorm = primaryAudioUrl?.let { primaryUrl ->
            var found: String? = null
            for (i in 0 until formatsJson.length()) {
                val f = formatsJson.optJSONObject(i) ?: continue
                if (primaryUrl == f.optionalString("url")) {
                    found = normalizeAudioLang(f)
                    break
                }
            }
            found
        }

        // Best rendition per language key.
        val bestPerLang = LinkedHashMap<String, AudioTrackRef>()
        val seenUrls = HashSet<String>()

        for (i in 0 until formatsJson.length()) {
            val f = formatsJson.optJSONObject(i) ?: continue
            val vcodec = f.optionalString("vcodec")
            if (vcodec != null && vcodec != "none") continue // video or muxed
            val acodec = f.optionalString("acodec") ?: continue
            if (acodec == "none") continue
            val url = f.optionalString("url") ?: continue
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue
            if (primaryAudioUrl != null && url == primaryAudioUrl) continue
            if (!seenUrls.add(url)) continue

            val lang = audioLang(f)
            val langNorm = lang?.lowercase()?.trim()
            if (langNorm != null && langNorm == primaryLangNorm) continue

            // Group by language. When yt-dlp reports no language, the renditions are
            // virtually always codec/bitrate variants of the same track, so collapse
            // them under a single key too — this is what keeps the player from
            // attaching (and downloading) a dozen streams for one video.
            val key = langNorm ?: "\u0000no-lang"

            val abr = f.optDouble("abr", f.optDouble("tbr", 0.0))
            val candidate = AudioTrackRef(
                url = url,
                lang = lang,
                codec = acodec,
                bitrate = (abr * 1000).toLong(),
                label = buildAudioLabel(lang, acodec, f.optionalString("format_id"), abr),
            )

            val existing = bestPerLang[key]
            if (existing == null || candidate.bitrate > existing.bitrate) {
                bestPerLang[key] = candidate
            }
        }

        return bestPerLang.values.sortedWith(compareByDescending<AudioTrackRef> { it.bitrate })
    }

    private fun audioLang(f: JSONObject): String? =
        f.optionalString("language")
            ?: f.optionalString("lang")
            ?: f.optionalString("format_note")?.takeIf { it.length <= 12 && !it.any(Char::isDigit) }
            ?: f.optJSONObject("http_headers")?.optionalString("X-Language")

    private fun normalizeAudioLang(f: JSONObject): String? =
        audioLang(f)?.lowercase()?.trim()?.takeIf { it.isNotEmpty() }

    private fun buildAudioLabel(lang: String?, acodec: String?, formatId: String?, abr: Double): String {
        val quality = when {
            abr >= 1 -> "${abr.toInt()}kbps"
            abr > 0 && acodec != null && acodec.contains("opus", ignoreCase = true) -> "opus"
            else -> null
        }
        return listOfNotNull(lang, acodec, quality ?: formatId).joinToString(" • ").ifBlank { "Audio" }
    }

    private fun parseHeight(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val match = Regex("(\\d{3,4})p?").find(text) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    private fun isYouTubeUrl(url: String): Boolean {
        val host = runCatching { java.net.URI(url.trim()).host?.lowercase() }.getOrNull() ?: return false
        return host == "youtube.com" ||
            host.endsWith(".youtube.com") ||
            host == "youtu.be" ||
            host.endsWith(".youtu.be") ||
            host == "youtube-nocookie.com" ||
            host.endsWith(".youtube-nocookie.com") ||
            host == "yt.be" ||
            host.endsWith(".yt.be")
    }

    private fun isMobileUserAgent(userAgent: String): Boolean =
        MOBILE_UA_REGEX.containsMatchIn(userAgent)

    private data class SubtitleOptions(
        val writeSubs: Boolean? = null,
        val writeAutoSubs: Boolean? = null,
        val subLangs: String? = null,
    )

    private fun resolveSubtitleOptions(rawOptions: List<Pair<String, String>>): SubtitleOptions {
        var writeSubs: Boolean? = null
        var writeAutoSubs: Boolean? = null
        var subLangs: String? = null
        for ((rawKey, value) in rawOptions) {
            when (rawKey.trim().removePrefix("--").lowercase()) {
                "write-subs", "write-sub" -> writeSubs = true
                "no-write-subs", "no-write-sub" -> writeSubs = false
                "write-auto-subs", "write-auto-sub", "write-automatic-subs", "write-automatic-sub" -> writeAutoSubs = true
                "no-write-auto-subs", "no-write-auto-sub", "no-write-automatic-subs", "no-write-automatic-sub" -> writeAutoSubs = false
                "sub-langs", "sub-lang" -> subLangs = value.takeIf(String::isNotBlank)
            }
        }
        return SubtitleOptions(writeSubs, writeAutoSubs, subLangs)
    }

    private fun extractSubtitles(
        root: JSONObject,
        rawOptions: List<Pair<String, String>>,
    ): Map<String, String> {
        val opts = resolveSubtitleOptions(rawOptions)
        val hasAnySubtitleOption = opts.writeSubs != null || opts.writeAutoSubs != null || opts.subLangs != null
        if (!hasAnySubtitleOption) {
            return collectSubtitleTracks(root.optJSONObject("subtitles"), allowExtendedExts = false)
        }
        if (opts.writeSubs == false && opts.writeAutoSubs != true) {
            return emptyMap()
        }

        if (opts.writeSubs == true || opts.writeAutoSubs == true) {
            val requested = root.optJSONObject("requested_subtitles")
            if (requested != null) {
                val manualSubs = if (opts.writeSubs != false) root.optJSONObject("subtitles") else null
                val autoSubs = if (opts.writeAutoSubs == true) root.optJSONObject("automatic_captions") else null
                val result = LinkedHashMap<String, String>()
                val langs = requested.keys()
                while (langs.hasNext()) {
                    val lang = langs.next()
                    val track = requested.optJSONObject(lang) ?: continue
                    val ext = track.optString("ext").lowercase()
                    val trackUrl = track.optionalString("url")
                    val resolvedUrl = when {
                        trackUrl != null && ext in PREFERRED_SUB_EXTS -> trackUrl
                        else -> pickSubtitleUrl(manualSubs?.optJSONArray(lang), allowExtendedExts = true)
                            ?: pickSubtitleUrl(autoSubs?.optJSONArray(lang), allowExtendedExts = true)
                            ?: trackUrl?.takeIf { ext in EXTENDED_SUB_EXTS }
                    }
                    if (resolvedUrl != null) {
                        result[lang] = resolvedUrl
                    }
                }
                return result
            }

            val merged = LinkedHashMap<String, String>()
            if (opts.writeSubs != false) {
                merged.putAll(collectSubtitleTracks(root.optJSONObject("subtitles"), allowExtendedExts = true))
            }
            if (opts.writeAutoSubs == true) {
                for ((lang, url) in collectSubtitleTracks(root.optJSONObject("automatic_captions"), allowExtendedExts = true)) {
                    merged.putIfAbsent(lang, url)
                }
            }
            return filterSubtitlesByLangs(merged, opts.subLangs)
        }

        // Only sub-langs was specified: keep manual subtitles filtered by sub-langs.
        val manual = collectSubtitleTracks(root.optJSONObject("subtitles"), allowExtendedExts = false)
        return filterSubtitlesByLangs(manual, opts.subLangs)
    }

    private fun collectSubtitleTracks(
        subsJson: JSONObject?,
        allowExtendedExts: Boolean,
    ): LinkedHashMap<String, String> {
        val result = LinkedHashMap<String, String>()
        if (subsJson == null) return result
        val langs = subsJson.keys()
        while (langs.hasNext()) {
            val lang = langs.next()
            val url = pickSubtitleUrl(subsJson.optJSONArray(lang), allowExtendedExts)
            if (url != null) {
                result[lang] = url
            }
        }
        return result
    }

    private fun pickSubtitleUrl(tracks: JSONArray?, allowExtendedExts: Boolean): String? {
        if (tracks == null) return null
        for (i in 0 until tracks.length()) {
            val trackObj = tracks.optJSONObject(i) ?: continue
            val ext = trackObj.optString("ext").lowercase()
            val subUrl = trackObj.optionalString("url") ?: continue
            if (ext in PREFERRED_SUB_EXTS) return subUrl
        }
        if (allowExtendedExts) {
            for (i in 0 until tracks.length()) {
                val trackObj = tracks.optJSONObject(i) ?: continue
                val ext = trackObj.optString("ext").lowercase()
                val subUrl = trackObj.optionalString("url") ?: continue
                if (ext in EXTENDED_SUB_EXTS) return subUrl
            }
        }
        return null
    }

    private fun filterSubtitlesByLangs(
        subtitles: Map<String, String>,
        subLangsSpec: String?,
    ): Map<String, String> {
        if (subtitles.isEmpty() || subLangsSpec.isNullOrBlank()) return subtitles
        val tokens = subLangsSpec.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return subtitles

        val hasPositive = tokens.any { !it.startsWith("-") }
        val selected = LinkedHashMap<String, String>()
        if (!hasPositive) {
            selected.putAll(subtitles)
        }
        for (token in tokens) {
            val isExclusion = token.startsWith("-")
            val patternText = if (isExclusion) token.substring(1).trim() else token
            if (patternText.isEmpty()) continue
            val matcher: (String) -> Boolean = if (patternText.equals("all", ignoreCase = true)) {
                { true }
            } else {
                val regex = runCatching {
                    Regex("^(?:$patternText)$", RegexOption.IGNORE_CASE)
                }.getOrElse {
                    val glob = patternText.split('*').joinToString(".*") { Regex.escape(it) }
                    Regex("^$glob$", RegexOption.IGNORE_CASE)
                }
                val matchFn: (String) -> Boolean = { lang -> regex.matches(lang) }
                matchFn
            }
            if (isExclusion) {
                selected.keys.removeAll { matcher(it) }
            } else {
                for ((lang, url) in subtitles) {
                    if (lang !in selected && matcher(lang)) {
                        selected[lang] = url
                    }
                }
            }
        }
        return selected
    }

    internal fun buildRawOptionArgs(
        rawOptions: List<Pair<String, String>>,
        isPlaylist: Boolean,
        isYouTubePlaylist: Boolean = false,
    ): List<String> {
        if (rawOptions.isEmpty()) return emptyList()
        val args = mutableListOf<String>()
        for ((rawKey, value) in rawOptions) {
            val key = rawKey.trim().removePrefix("--").trim()
            if (key.isEmpty() || !VALID_OPTION_KEY.matches(key)) continue
            if (value.contains('\u0000')) continue

            val lower = key.lowercase()
            if (lower in BLOCKED_RAW_OPTIONS) continue
            if (isPlaylist) {
                if (lower in BLOCKED_PLAYLIST_RAW_OPTIONS) continue
                if (isYouTubePlaylist && lower == "user-agent" && isMobileUserAgent(value)) {
                    Log.w(TAG, "Ignoring mobile User-Agent from raw options for YouTube playlist extraction")
                    continue
                }
            } else if (lower in BLOCKED_STREAM_RAW_OPTIONS) {
                continue
            }

            if (value.isEmpty()) {
                if (lower in VALUE_REQUIRED_OPTIONS) continue
                args.add("--$key")
            } else {
                args.add("--$key=$value")
            }
        }
        return args
    }

    private fun JSONObject.optionalString(key: String): String? =
        optString(key)
            .trim()
            .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

    private val MOBILE_UA_REGEX = Regex("\\b(Mobile|Android|iPhone|iPad|iPod)\\b", RegexOption.IGNORE_CASE)
    private val VALID_OPTION_KEY = Regex("^[A-Za-z0-9][A-Za-z0-9_-]*$")
    private val PREFERRED_SUB_EXTS = setOf("vtt", "srt")
    private val EXTENDED_SUB_EXTS = setOf("ass", "ssa", "ttml")
    private val BLOCKED_RAW_OPTIONS = setOf(
        "exec",
        "exec-before-download",
        "print-to-file",
        "config-location",
        "config-locations",
        "ignore-config",
        "plugin-dirs",
        "no-plugin-dirs",
        "update",
        "update-to",
        "rm-cache-dir",
        "batch-file",
        "download-archive",
        "output",
        "paths",
        "dump-json",
        "dump-single-json",
        "print",
        "print-json",
        "get-url",
        "get-title",
        "get-id",
        "get-thumbnail",
        "get-description",
        "get-duration",
        "get-filename",
        "get-format",
        "list-formats",
        "list-subs",
        "list-extractors",
        "skip-download",
        "no-download",
        "simulate",
        "no-simulate",
        "write-info-json",
        "write-description",
        "write-annotations",
        "write-thumbnail",
        "write-all-thumbnails",
        "write-link",
        "write-url-link",
        "write-webloc-link",
        "write-desktop-link",
        "write-playlist-metafiles",
        "write-comments",
        "js-runtimes",
        "no-js-runtimes",
        "load-info-json",
        "cache-dir",
        "no-cache-dir",
        "no-progress",
        "progress",
        "quiet",
        "verbose",
        "cookies-from-browser",
        "no-cookies-from-browser",
        "color",
        "newline",
        "console-title",
    )
    private val BLOCKED_STREAM_RAW_OPTIONS = setOf(
        "yes-playlist",
        "no-playlist",
        "playlist-end",
        "flat-playlist",
    )
    private val BLOCKED_PLAYLIST_RAW_OPTIONS = setOf(
        "yes-playlist",
        "no-playlist",
        "playlist-end",
        "flat-playlist",
        "no-flat-playlist",
        "format",
        "format-sort",
        "format-sort-force",
        "no-format-sort-force",
        "write-subs",
        "write-sub",
        "no-write-subs",
        "no-write-sub",
        "write-auto-subs",
        "write-auto-sub",
        "write-automatic-subs",
        "write-automatic-sub",
        "no-write-auto-subs",
        "no-write-auto-sub",
        "no-write-automatic-subs",
        "no-write-automatic-sub",
        "sub-langs",
        "sub-lang",
        "sub-format",
    )
    private val VALUE_REQUIRED_OPTIONS = setOf(
        "proxy",
        "user-agent",
        "referer",
        "cookies",
        "extractor-args",
        "format",
        "format-sort",
        "sub-langs",
        "sub-lang",
        "sub-format",
        "add-headers",
        "add-header",
        "source-address",
        "socket-timeout",
        "retries",
        "extractor-retries",
        "geo-verification-proxy",
        "geo-bypass-country",
        "geo-bypass-ip-block",
    )
}
