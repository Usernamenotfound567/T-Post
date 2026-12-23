package social.tbone.media

import kotlinx.serialization.Serializable

/** Whether to download video (with merged audio) or audio-only from a media URL. */
@Serializable
enum class LinkedMediaType(val id: String, val label: String) {
    VIDEO("video", "Video"),
    AUDIO("audio", "Audio"),
    ;

    companion object {
        fun fromId(id: String?): LinkedMediaType =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: VIDEO
    }
}

/** Output container format when downloading video. */
@Serializable
enum class LinkedVideoFormat(
    val id: String,
    val label: String,
    val extension: String,
    val mime: String,
) {
    MP4("mp4", "MP4", "mp4", "video/mp4"),
    WEBM("webm", "WebM", "webm", "video/webm"),
    ORIGINAL("original", "Original", "", "video/mp4"),
    ;

    companion object {
        fun fromId(id: String?): LinkedVideoFormat =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: MP4
    }
}

/** Output codec/container format when extracting audio. */
@Serializable
enum class LinkedAudioFormat(
    val id: String,
    val label: String,
    val extension: String,
    val mime: String,
) {
    MP3("mp3", "MP3", "mp3", "audio/mpeg"),
    M4A("m4a", "M4A", "m4a", "audio/mp4"),
    OPUS("opus", "Opus", "opus", "audio/opus"),
    ORIGINAL("original", "Original", "", "audio/mp4"),
    ;

    companion object {
        fun fromId(id: String?): LinkedAudioFormat =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: MP3
    }
}

/**
 * Download quality tiers (the approved "run 2" settings): every tier downloads
 * at 720p max and is transcoded to 720p H.264 two-pass with tier bitrates
 * before upload. [maxHeight] stays 720 for all tiers so the yt-dlp format
 * selection is unchanged; [videoKbps]/[audioKbps]/[preset] drive the transcode.
 */
@Serializable
enum class LinkedVideoQuality(
    val id: String,
    val label: String,
    val maxHeight: Int?,
    val videoKbps: Int,
    val audioKbps: Int,
    val preset: String,
) {
    HIGH("high", "High", 720, 950, 128, "slow"),
    MID("mid", "Mid", 720, 620, 96, "medium"),
    LOW("low", "Low", 720, 300, 64, "fast"),
    ;

    companion object {
        /** Hard ceiling for any download, in pixels of height. */
        const val MAX_SUPPORTED_HEIGHT: Int = 720

        /** Quality used for bridged-account media: small, fast, unattended. */
        val BRIDGE: LinkedVideoQuality = LOW

        /** Ids that existed before the High/Mid/Low tiers and degrade gracefully. */
        private val LEGACY_IDS = setOf("best", "720p", "1080p", "1440p", "2160p", "4320p", "4k")

        fun fromId(id: String?): LinkedVideoQuality {
            val raw = id?.trim().orEmpty()
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) }?.let { return it }
            if (LEGACY_IDS.any { it.equals(raw, ignoreCase = true) }) return HIGH
            return MID
        }

        /** Clamps an arbitrary requested height to [MAX_SUPPORTED_HEIGHT]. */
        fun clampHeight(requested: Int?): Int =
            (requested ?: MAX_SUPPORTED_HEIGHT).coerceIn(1, MAX_SUPPORTED_HEIGHT)
    }
}

/** Audio quality tier paired with [LinkedVideoQuality] (yt-dlp extract arg + transcode bitrate). */
@Serializable
enum class LinkedAudioQuality(
    val id: String,
    val label: String,
    val ytDlpQualityArg: String,
) {
    HIGH("high", "High", "128K"),
    MID("mid", "Mid", "96K"),
    LOW("low", "Low", "64K"),
    ;

    companion object {
        fun fromId(id: String?): LinkedAudioQuality =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: MID
    }
}

/** One selectable stream/format reported by yt-dlp metadata extraction. */
@Serializable
data class LinkedMediaFormatOption(
    val formatId: String,
    val ext: String = "",
    val resolution: String = "",
    val height: Int? = null,
    val width: Int? = null,
    val fps: Int? = null,
    val vcodec: String = "",
    val acodec: String = "",
    val abrKbps: Int? = null,
    val filesizeBytes: Long? = null,
    val formatNote: String = "",
) {
    val hasVideo: Boolean
        get() = vcodec.isNotBlank() && !vcodec.equals("none", ignoreCase = true)

    val hasAudio: Boolean
        get() = acodec.isNotBlank() && !acodec.equals("none", ignoreCase = true)

    val displayLabel: String
        get() = buildString {
            when {
                hasVideo && height != null && height > 0 -> {
                    append("${height}p")
                    if (fps != null && fps > 30) append("${fps}")
                }
                hasVideo && resolution.isNotBlank() -> append(resolution)
                hasAudio && abrKbps != null && abrKbps > 0 -> append("${abrKbps}kbps audio")
                formatNote.isNotBlank() -> append(formatNote)
                else -> append(formatId)
            }
            if (ext.isNotBlank()) append(" · ${ext.lowercase()}")
            if (hasVideo && !hasAudio) append(" +audio")
            filesizeBytes?.takeIf { it > 0L }?.let { bytes ->
                append(" · ${MediaFormat.bytes(bytes)}")
            }
        }
}

/** Extracted metadata preview for a pasted or shared media URL. */
@Serializable
data class LinkedMediaInfo(
    val url: String,
    val title: String,
    val uploader: String = "",
    val durationSeconds: Long? = null,
    val thumbnailUrl: String? = null,
    val extractor: String = "",
    val providerName: String = "",
    val webpageUrl: String = url,
    val formats: List<LinkedMediaFormatOption> = emptyList(),
) {
    val availableHeights: List<Int>
        get() = formats
            .filter { it.hasVideo && (it.height ?: 0) > 0 }
            .mapNotNull { it.height }
            // The 720p ceiling applies to what the picker offers, not just to
            // what the command builder will accept.
            .filter { it <= LinkedVideoQuality.MAX_SUPPORTED_HEIGHT }
            .distinct()
            .sortedDescending()

    /** Every height the source actually has, including ones above the ceiling. */
    val allHeights: List<Int>
        get() = formats
            .filter { it.hasVideo && (it.height ?: 0) > 0 }
            .mapNotNull { it.height }
            .distinct()
            .sortedDescending()

    /** True when the source has anything taller than the 720p ceiling. */
    val hasStreamsAboveCap: Boolean
        get() = allHeights.any { it > LinkedVideoQuality.MAX_SUPPORTED_HEIGHT }

    val formattedDuration: String?
        get() {
            val total = durationSeconds?.takeIf { it > 0L } ?: return null
            val hours = total / 3600L
            val mins = (total % 3600L) / 60L
            val secs = total % 60L
            return if (hours > 0L) "%d:%02d:%02d".format(hours, mins, secs)
            else "%d:%02d".format(mins, secs)
        }
}

/** Complete download + Blossom upload request constructed by the UI. */
@Serializable
data class LinkedMediaDownloadRequest(
    val url: String,
    val mediaType: LinkedMediaType = LinkedMediaType.VIDEO,
    val videoFormat: LinkedVideoFormat = LinkedVideoFormat.MP4,
    val audioFormat: LinkedAudioFormat = LinkedAudioFormat.MP3,
    val videoQuality: LinkedVideoQuality = LinkedVideoQuality.MID,
    val audioQuality: LinkedAudioQuality = LinkedAudioQuality.MID,
    val explicitFormatId: String? = null,
    /**
     * Height of [explicitFormatId] as reported by the probe. Required to honour
     * the 720p ceiling for hand-picked streams, whose ids carry no height.
     */
    val explicitFormatHeight: Int? = null,
    val targetBlossomServer: String? = null,
) {
    companion object {
        /**
         * The unattended-media request used by Social Bridges: 360p MP4, merged
         * with the smallest audio stream, so the file is small *before* any
         * compression runs.
         */
        fun forBridge(url: String): LinkedMediaDownloadRequest = LinkedMediaDownloadRequest(
            url = url,
            mediaType = LinkedMediaType.VIDEO,
            videoFormat = LinkedVideoFormat.MP4,
            videoQuality = LinkedVideoQuality.BRIDGE,
        )
    }
}

/** Live stage of a linked-media download → Blossom upload pipeline. */
sealed class LinkedMediaDownloadStage {
    data object Idle : LinkedMediaDownloadStage()
    data class Initializing(val detail: String = "Initializing yt-dlp engine…") : LinkedMediaDownloadStage()
    data class Probing(val detail: String = "Fetching media info…") : LinkedMediaDownloadStage()
    data class Downloading(
        val progressPercent: Float = -1f,
        val etaSeconds: Long = -1L,
        val detail: String = "Downloading media…",
    ) : LinkedMediaDownloadStage()
    data class UploadingToBlossom(
        val filename: String,
        val server: String? = null,
    ) : LinkedMediaDownloadStage()
    data class Done(
        val blossomUrl: String,
        val filename: String,
        val server: String,
    ) : LinkedMediaDownloadStage()
    data class Error(val message: String) : LinkedMediaDownloadStage()

    val isBusy: Boolean
        get() = this is Initializing || this is Probing || this is Downloading || this is UploadingToBlossom
}
