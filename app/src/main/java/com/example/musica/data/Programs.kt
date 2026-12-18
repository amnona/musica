package com.example.musica.data

data class Show(
    val id: String,
    val url: String,
    val customName: String?,
    val feedTitle: String?,
    val description: String,
    val artwork: ByteArray?,
    val episodes: List<Episode>,
    val refreshFailed: Boolean,
    val customArtwork: Boolean = false
) {
    val title: String get() = customName ?: feedTitle ?: url
}

data class Episode(
    val id: String,
    val title: String,
    val description: String,
    val streamUrl: String?,
    val durationSeconds: Int?
)
