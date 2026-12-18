package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

@Dao
interface SubtitleDao {

    @Query("SELECT * FROM video_projects ORDER BY updatedAtMs DESC")
    fun observeProjects(): Flow<List<VideoProjectEntity>>

    @Query("SELECT * FROM video_projects WHERE id = :projectId LIMIT 1")
    fun observeProject(projectId: Long): Flow<VideoProjectEntity?>

    @Query("SELECT * FROM subtitle_cues WHERE projectId = :projectId ORDER BY orderIndex ASC, startMs ASC")
    fun observeCues(projectId: Long): Flow<List<SubtitleCueEntity>>

    @Query("SELECT * FROM subtitle_cues WHERE projectId = :projectId ORDER BY orderIndex ASC, startMs ASC")
    suspend fun getCuesOnce(projectId: Long): List<SubtitleCueEntity>

    @Query("SELECT * FROM video_projects ORDER BY updatedAtMs DESC LIMIT 1")
    suspend fun getLatestProject(): VideoProjectEntity?

    @Query("SELECT * FROM video_projects WHERE videoId = :videoId LIMIT 1")
    suspend fun getProjectByVideoId(videoId: String): VideoProjectEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertProject(project: VideoProjectEntity): Long

    @Update
    suspend fun updateProject(project: VideoProjectEntity)

    @Delete
    suspend fun deleteProject(project: VideoProjectEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCue(cue: SubtitleCueEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCues(cues: List<SubtitleCueEntity>)

    @Update
    suspend fun updateCue(cue: SubtitleCueEntity)

    @Query("DELETE FROM subtitle_cues WHERE id = :cueId")
    suspend fun deleteCueById(cueId: Long)

    @Query("DELETE FROM subtitle_cues WHERE projectId = :projectId")
    suspend fun clearCuesForProject(projectId: Long)

    @Query("UPDATE video_projects SET updatedAtMs = :updatedAt WHERE id = :projectId")
    suspend fun touchProject(projectId: Long, updatedAt: Long = System.currentTimeMillis())

    @Transaction
    suspend fun replaceCuesForProject(projectId: Long, newCues: List<SubtitleCueEntity>) {
        clearCuesForProject(projectId)
        insertCues(
            newCues.mapIndexed { index, cue ->
                cue.copy(id = 0, projectId = projectId, orderIndex = index)
            }
        )
        touchProject(projectId)
    }

    @Transaction
    suspend fun deleteCueAndReindex(projectId: Long, cueId: Long) {
        deleteCueById(cueId)
        val remaining = getCuesOnce(projectId)
        remaining.forEachIndexed { idx, cue ->
            if (cue.orderIndex != idx) {
                updateCue(cue.copy(orderIndex = idx))
            }
        }
        touchProject(projectId)
    }
}

@Database(
    entities = [VideoProjectEntity::class, SubtitleCueEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class SubtitleDatabase : RoomDatabase() {

    abstract fun subtitleDao(): SubtitleDao

    companion object {
        @Volatile
        private var instance: SubtitleDatabase? = null

        fun getInstance(context: Context): SubtitleDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    SubtitleDatabase::class.java,
                    "subtube_database.db",
                )
                    .addCallback(SeedCallback(context.applicationContext))
                    .build()
                    .also { instance = it }
            }
        }

        private class SeedCallback(private val appContext: Context) : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                super.onCreate(db)
                CoroutineScope(Dispatchers.IO).launch {
                    val dao = getInstance(appContext).subtitleDao()
                    seedInitialProject(dao)
                }
            }
        }

        suspend fun seedInitialProject(dao: SubtitleDao): Long {
            val projectId = dao.insertProject(
                VideoProjectEntity(
                    videoId = "aqz-KE-bpKQ",
                    url = "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
                    title = "Arabcha kundalik suhbat",
                    author = "SubTube namuna",
                )
            )
            dao.insertCues(
                listOf(
                    SubtitleCueEntity(
                        projectId = projectId,
                        orderIndex = 0,
                        startMs = 0L,
                        endMs = 12_000L,
                        uzText = "Assalomu alaykum! Bugun biz arab tilidagi asosiy iboralarni o'rganamiz.",
                        arText = "السلام عليكم! اليوم سنتعلم العبارات الأساسية في اللغة العربية.",
                    ),
                    SubtitleCueEntity(
                        projectId = projectId,
                        orderIndex = 1,
                        startMs = 12_000L,
                        endMs = 26_000L,
                        uzText = "Har bir so'zni diqqat bilan tinglang va pastdagi subtitr bilan solishtiring.",
                        arText = "استمع بعناية إلى كل كلمة وقارنها بالترجمة في الأسفل.",
                    ),
                    SubtitleCueEntity(
                        projectId = projectId,
                        orderIndex = 2,
                        startMs = 26_000L,
                        endMs = 45_000L,
                        uzText = "Gemini AI yordamida istalgan video uchun bir zumda tarjima va yaxshilangan subtitr yarating.",
                        arText = "بمساعدة الذكاء الاصطناعي، يمكنك إنشاء ترجمات محسّنة وفورية لأي فيديو.",
                    ),
                )
            )
            return projectId
        }
    }
}
