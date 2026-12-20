package xyz.mpv.rex.addon.ytdl.model

data class AudioTrackRef(
    val url: String,
    val lang: String? = null,
    val codec: String? = null,
    val bitrate: Long = 0L,
    val label: String? = null,
)

/**
 * One chapter marker reported by yt-dlp (`chapters` array: `start_time` + `title`).
 * YouTube is the main producer; many extractors don't report chapters at all.
 */
data class ChapterRef(
    val startTimeSeconds: Double,
    val title: String,
)

data class StreamResolutionResult(
    val isSuccess: Boolean,
    val videoUrl: String? = null,
    val audioUrl: String? = null,
    val audioTracks: List<AudioTrackRef> = emptyList(),
    val title: String? = null,
    val durationSeconds: Int = 0,
    val thumbnailUrl: String? = null,
    val uploader: String? = null,
    val httpHeaders: Map<String, String> = emptyMap(),
    val subtitles: Map<String, String> = emptyMap(),
    val chapters: List<ChapterRef> = emptyList(),
    val availableQualities: List<VideoQuality> = emptyList(),
    val errorMessage: String? = null,
) {
    companion object {
        fun failure(message: String): StreamResolutionResult =
            StreamResolutionResult(
                isSuccess = false,
                errorMessage = message,
            )
    }
}

data class PlaylistEntry(
    val id: String?,
    val url: String,
    val title: String,
    val artist: String?,
    val thumbnailUrl: String?,
    val durationSeconds: Int,
)

data class PlaylistResult(
    val isSuccess: Boolean,
    val sourceUrl: String,
    val title: String? = null,
    val entries: List<PlaylistEntry> = emptyList(),
    val errorMessage: String? = null,
    /**
     * Total entries reported by the source platform (yt-dlp `playlist_count`).
     * 0 = unknown (extraction capped or not reported).
     */
    val totalCount: Int = 0,
) {
    companion object {
        fun failure(sourceUrl: String, message: String): PlaylistResult =
            PlaylistResult(
                isSuccess = false,
                sourceUrl = sourceUrl,
                errorMessage = message,
            )
    }
}
