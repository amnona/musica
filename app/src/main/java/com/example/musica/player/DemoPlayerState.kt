package com.example.musica.player

data class DemoPlayerState(
    val episodeId: String? = null,
    val isPlaying: Boolean = false,
    val positionSeconds: Int = 0,
    val volume: Float = 0.5f
) {
    fun selectEpisode(id: String): DemoPlayerState =
        copy(episodeId = id, isPlaying = true, positionSeconds = 0)

    fun togglePlayback(durationSeconds: Int?): DemoPlayerState {
        if (episodeId == null) return this
        return if (!isPlaying && durationSeconds != null && positionSeconds >= durationSeconds) {
            copy(isPlaying = true, positionSeconds = 0)
        } else {
            copy(isPlaying = !isPlaying)
        }
    }

    fun seek(offsetSeconds: Int, durationSeconds: Int?): DemoPlayerState {
        if (episodeId == null) return this
        val position = (positionSeconds.toLong() + offsetSeconds).coerceIn(0, (durationSeconds ?: Int.MAX_VALUE).toLong())
        return copy(positionSeconds = position.toInt())
    }

    fun tick(durationSeconds: Int?): DemoPlayerState {
        if (!isPlaying || episodeId == null) return this
        val nextPosition = (positionSeconds.toLong() + 1).coerceAtMost((durationSeconds ?: Int.MAX_VALUE).toLong()).toInt()
        return copy(positionSeconds = nextPosition, isPlaying = durationSeconds == null || nextPosition < durationSeconds)
    }

    fun setVolume(value: Float): DemoPlayerState = copy(volume = value.coerceIn(0f, 1f))
}
