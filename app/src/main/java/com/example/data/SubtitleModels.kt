package com.example.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class ExportFormat(
    val extension: String,
    val badge: String,
    val chipLabel: String,
    val mimeType: String,
) {
    SRT(extension = "srt", badge = "SRT", chipLabel = ".SRT", mimeType = "application/x-subrip"),
    VTT(extension = "vtt", badge = "VTT", chipLabel = ".VTT", mimeType = "text/vtt"),
    TXT(extension = "txt", badge = "TXT", chipLabel = ".TXT", mimeType = "text/plain"),
}

enum class LanguageFilter(val label: String) {
    BOTH("O'zbekcha + العربية"),
    UZ("Faqat O'zbekcha"),
    AR("Faqat العربية"),
}

@Entity(tableName = "video_projects")
data class VideoProjectEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val videoId: String,
    val url: String,
    val title: String,
    val author: String = "",
    val updatedAtMs: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "subtitle_cues",
    foreignKeys = [
        ForeignKey(
            entity = VideoProjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["projectId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("projectId")],
)
data class SubtitleCueEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val projectId: Long,
    val orderIndex: Int,
    val startMs: Long,
    val endMs: Long,
    val uzText: String,
    val arText: String,
)

data class YouTubeMetadata(
    val videoId: String,
    val url: String,
    val title: String,
    val author: String,
)
