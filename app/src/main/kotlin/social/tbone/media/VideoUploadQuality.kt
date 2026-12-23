package social.tbone.media

/**
 * User-selected video upload quality for hand-picked uploads (the approved
 * "run 2" settings): 720p H.264 two-pass encodes with target video bitrates,
 * matching AAC audio bitrates, and an x264 preset.
 *
 * Both passes use the same passlogfile and encode audio in pass 1 so the
 * two-pass stats match; metadata and chapters are stripped and the output is
 * faststart-ready. The transcode runs with the bundled yt-dlp FFmpeg library,
 * which ships a full build including libx264.
 */
enum class VideoUploadQuality(
    val id: String,
    val label: String,
    val videoKbps: Int,
    val audioKbps: Int,
    val preset: String,
) {
    HIGH("high", "High", 950, 128, "slow"),
    MID("mid", "Mid", 620, 96, "medium"),
    LOW("low", "Low", 300, 64, "fast");

    companion object {
        /** Every tier encodes at 720p (never upscales smaller sources). */
        const val TARGET_HEIGHT: Int = 720

        fun fromId(id: String?): VideoUploadQuality =
            entries.firstOrNull { it.id == id } ?: MID
    }
}