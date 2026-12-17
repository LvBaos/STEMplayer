package com.stemplayer

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "folders")
data class FolderEntity(@PrimaryKey val uri: String, val name: String)

/** status: NONE | QUEUED | PROCESSING | DONE | FAILED */
@Entity(tableName = "tracks")
data class TrackEntity(
    @PrimaryKey val uri: String,
    val folderUri: String,
    val title: String,
    val sizeBytes: Long = 0,
    val status: String = "NONE",
    val modelId: String? = null,
    val lastChunk: Int = 0,
    val totalChunks: Int = 0,
    val error: String? = null,
)

@Dao
interface AppDao {
    @Query("SELECT * FROM folders ORDER BY name") fun folders(): Flow<List<FolderEntity>>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsertFolder(f: FolderEntity)
    @Query("DELETE FROM folders WHERE uri = :uri") suspend fun deleteFolder(uri: String)
    @Query("DELETE FROM tracks WHERE folderUri = :uri") suspend fun deleteTracksOf(uri: String)

    @Query("SELECT * FROM tracks ORDER BY title COLLATE NOCASE") fun tracks(): Flow<List<TrackEntity>>
    @Query("SELECT * FROM tracks WHERE status IN ('QUEUED','PROCESSING') ORDER BY title COLLATE NOCASE")
    fun queue(): Flow<List<TrackEntity>>
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertTracks(t: List<TrackEntity>)

    @Query("SELECT * FROM tracks WHERE status = 'QUEUED' ORDER BY title COLLATE NOCASE LIMIT 1")
    suspend fun nextQueued(): TrackEntity?
    @Query("SELECT COUNT(*) FROM tracks WHERE status = 'QUEUED'") suspend fun queuedCount(): Int

    /** Đưa vào hàng đợi; giữ tiến độ nếu cùng model, reset nếu đổi model, bỏ qua bài đã xong với model này. */
    @Query(
        """UPDATE tracks SET
           lastChunk = CASE WHEN modelId = :modelId THEN lastChunk ELSE 0 END,
           totalChunks = CASE WHEN modelId = :modelId THEN totalChunks ELSE 0 END,
           status = 'QUEUED', modelId = :modelId, error = NULL
           WHERE uri IN (:uris) AND NOT (status = 'DONE' AND modelId = :modelId)"""
    )
    suspend fun enqueue(uris: List<String>, modelId: String)

    @Update suspend fun update(t: TrackEntity)
    @Query("UPDATE tracks SET status = 'QUEUED' WHERE status = 'PROCESSING'") suspend fun requeueInterrupted()
    @Query("UPDATE tracks SET status = 'NONE' WHERE status IN ('QUEUED','PROCESSING')") suspend fun clearQueue()
    @Query("UPDATE tracks SET status='NONE', modelId=NULL, lastChunk=0, totalChunks=0, error=NULL WHERE status IN ('DONE','FAILED')")
    suspend fun resetFinished()
}

@Database(entities = [FolderEntity::class, TrackEntity::class], version = 1, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): AppDao

    companion object {
        @Volatile private var inst: AppDb? = null
        fun get(c: Context): AppDb = inst ?: synchronized(this) {
            inst ?: Room.databaseBuilder(c.applicationContext, AppDb::class.java, "stemplayer.db")
                .build().also { inst = it }
        }
    }
}

/** Quét đệ quy folder SAF bằng DocumentsContract (nhanh hơn DocumentFile nhiều). */
object Scanner {
    private val exts = setOf("mp3", "wav", "flac", "m4a", "ogg", "opus", "aac", "wma")

    fun scan(ctx: Context, tree: Uri): List<TrackEntity> {
        val out = mutableListOf<TrackEntity>()
        fun walk(docId: String) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
            )
            ctx.contentResolver.query(children, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val name = c.getString(1) ?: ""
                    val mime = c.getString(2) ?: ""
                    val size = c.getLong(3)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) walk(id)
                    else if (mime.startsWith("audio/") || name.substringAfterLast('.', "").lowercase() in exts) {
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id).toString()
                        out += TrackEntity(uri, tree.toString(), name.substringBeforeLast('.'), size)
                    }
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree))
        return out
    }
}
