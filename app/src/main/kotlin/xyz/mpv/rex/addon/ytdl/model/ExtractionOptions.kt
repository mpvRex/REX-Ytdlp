package xyz.mpv.rex.addon.ytdl.model

data class ExtractionOptions(
    val format: String? = null,
    val userAgent: String? = null,
    val referer: String? = null,
    val proxy: String? = null,
    val cookiesFilePath: String? = null,
    val extractorArgs: String? = null,
    val geoBypass: Boolean = true,
    /**
     * Caps playlist extraction entries (`--playlist-end`).
     * Callers choose this (e.g. playlist import) to keep IDs payloads small;
     * null = extractor default (MAX_IMPORTED_PLAYLIST_ENTRIES).
     * Added in interface v2 — older hosts never send it, so it is optional.
     */
    val playlistLimit: Int? = null,
    /**
     * Raw yt-dlp options forwarded from the host's `mpv.conf` `ytdl-raw-options`.
     * Added in interface v4 — older hosts never send it, so it defaults to empty.
     */
    val rawOptions: List<Pair<String, String>> = emptyList(),
)
