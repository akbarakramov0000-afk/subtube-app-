package com.example.data

import kotlinx.coroutines.flow.Flow

class SubtitleRepository(
    private val dao: SubtitleDao,
    private val youTubeService: YouTubeService = YouTubeService(),
) {
    val projects: Flow<List<VideoProjectEntity>> = dao.observeProjects()

    fun observeProject(projectId: Long): Flow<VideoProjectEntity?> = dao.observeProject(projectId)

    fun observeCues(projectId: Long): Flow<List<SubtitleCueEntity>> = dao.observeCues(projectId)

    suspend fun getOrCreateInitialProject(): VideoProjectEntity {
        val existing = dao.getLatestProject()
        if (existing != null) return existing
        val id = SubtitleDatabase.seedInitialProject(dao)
        return dao.getLatestProject() ?: VideoProjectEntity(
            id = id,
            videoId = "aqz-KE-bpKQ",
            url = "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
            title = "Arabcha kundalik suhbat",
            author = "SubTube namuna",
        )
    }

    suspend fun getCuesOnce(projectId: Long): List<SubtitleCueEntity> = dao.getCuesOnce(projectId)

    fun extractYouTubeId(url: String): String? = youTubeService.extractVideoId(url)

    suspend fun loadOrCreateYouTubeProject(rawUrl: String): VideoProjectEntity? {
        val metadata = youTubeService.fetchMetadata(rawUrl) ?: return null
        val existing = dao.getProjectByVideoId(metadata.videoId)
        if (existing != null) {
            val updated = existing.copy(
                title = if (metadata.title.startsWith("YouTube Video (")) existing.title else metadata.title,
                author = metadata.author.ifBlank { existing.author },
                url = metadata.url,
                updatedAtMs = System.currentTimeMillis(),
            )
            dao.updateProject(updated)
            return updated
        }

        val newId = dao.insertProject(
            VideoProjectEntity(
                videoId = metadata.videoId,
                url = metadata.url,
                title = metadata.title,
                author = metadata.author,
                updatedAtMs = System.currentTimeMillis(),
            )
        )
        return VideoProjectEntity(
            id = newId,
            videoId = metadata.videoId,
            url = metadata.url,
            title = metadata.title,
            author = metadata.author,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    suspend fun updateProjectTitle(project: VideoProjectEntity, newTitle: String) {
        dao.updateProject(
            project.copy(
                title = newTitle.trim().ifEmpty { project.title },
                updatedAtMs = System.currentTimeMillis(),
            )
        )
    }

    suspend fun deleteProject(project: VideoProjectEntity) {
        dao.deleteProject(project)
    }

    suspend fun updateCue(cue: SubtitleCueEntity) {
        dao.updateCue(cue)
        dao.touchProject(cue.projectId)
    }

    suspend fun addCue(
        projectId: Long,
        uzText: String = "",
        arText: String = "",
    ): SubtitleCueEntity {
        val current = dao.getCuesOnce(projectId)
        val startMs = if (current.isEmpty()) 0L else current.last().endMs
        val endMs = startMs + 12_000L
        val cue = SubtitleCueEntity(
            projectId = projectId,
            orderIndex = current.size,
            startMs = startMs,
            endMs = endMs,
            uzText = uzText,
            arText = arText,
        )
        val newId = dao.insertCue(cue)
        dao.touchProject(projectId)
        return cue.copy(id = newId)
    }

    suspend fun restoreCue(cue: SubtitleCueEntity) {
        dao.insertCue(cue.copy(id = 0))
        val all = dao.getCuesOnce(cue.projectId).sortedBy { it.startMs }
        all.forEachIndexed { idx, item ->
            if (item.orderIndex != idx) {
                dao.updateCue(item.copy(orderIndex = idx))
            }
        }
        dao.touchProject(cue.projectId)
    }

    suspend fun deleteCue(projectId: Long, cueId: Long) {
        dao.deleteCueAndReindex(projectId, cueId)
    }

    suspend fun replaceCues(projectId: Long, cues: List<SubtitleCueEntity>) {
        dao.replaceCuesForProject(projectId, cues)
    }
}
