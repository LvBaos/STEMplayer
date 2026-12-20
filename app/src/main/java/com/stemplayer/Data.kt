package com.stemplayer

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/** folderUri của bài được nhập từ .stemproj / stem rời (không có file nhạc gốc). */
const val IMPORTED = "__imported__"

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
    val stemList: String? = null,   // "drums,bass,other,vocals"
    val stemDir: String? = null,    // thư mục chứa <stem>.wav
    val gainList: String? = null,   // "1.0,1.0,0.0,1.0"
    val remoteJob: String? = null,  // id job trên PC (status = REMOTE)
)

@Dao
interface AppDao {
    @Query("SELECT * FROM folders ORDER BY name") fun folders(): Flow<List<FolderEntity>>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsertFolder(f: FolderEntity)
    @Query("DELETE FROM folders WHERE uri = :uri") suspend fun deleteFolder(uri: String)
    @Query("DELETE FROM tracks WHERE folderUri = :uri") suspend fun deleteTracksOf(uri: String)

    @Query("SELECT * FROM tracks ORDER BY title COLLATE NOCASE") fun tracks(): Flow<List<TrackEntity>>
    @Query("SELECT * FROM tracks WHERE status IN ('QUEUED','PROCESSING','REMOTE') ORDER BY title COLLATE NOCASE")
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
           status = 'QUEUED', modelId = :modelId, error = NULL, remoteJob = NULL
           WHERE uri IN (:uris) AND NOT (status = 'DONE' AND modelId = :modelId)"""
    )
    suspend fun enqueue(uris: List<String>, modelId: String)

    @Query("SELECT * FROM tracks WHERE status = 'DONE' AND stemDir IS NOT NULL ORDER BY title COLLATE NOCASE")
    fun done(): Flow<List<TrackEntity>>
    @Query("DELETE FROM tracks WHERE uri = :uri") suspend fun deleteTrack(uri: String)
    @Query("UPDATE tracks SET status='NONE', modelId=NULL, lastChunk=0, totalChunks=0, stemList=NULL, stemDir=NULL, gainList=NULL, remoteJob=NULL WHERE uri = :uri")
    suspend fun forgetStems(uri: String)

    // --- xử lý trên PC ---
    @Query("SELECT * FROM tracks WHERE status = 'REMOTE' ORDER BY (remoteJob IS NULL), title COLLATE NOCASE LIMIT 1")
    suspend fun nextRemote(): TrackEntity?
    @Query("SELECT COUNT(*) FROM tracks WHERE status = 'REMOTE'") suspend fun remoteCount(): Int
    @Query("UPDATE tracks SET status='REMOTE', remoteJob=NULL, modelId='pc', lastChunk=0, totalChunks=100, error='Đang chờ gửi sang PC' WHERE uri IN (:uris) AND status != 'DONE'")
    suspend fun queueRemote(uris: List<String>)

    @Update suspend fun update(t: TrackEntity)
    @Query("UPDATE tracks SET status = 'QUEUED' WHERE status = 'PROCESSING'") suspend fun requeueInterrupted()
    @Query("UPDATE tracks SET status = 'NONE', remoteJob = NULL WHERE status IN ('QUEUED','PROCESSING','REMOTE')") suspend fun clearQueue()
    @Query("UPDATE tracks SET status='NONE', modelId=NULL, lastChunk=0, totalChunks=0, error=NULL, stemList=NULL, stemDir=NULL, gainList=NULL WHERE status IN ('DONE','FAILED') AND folderUri != '__imported__'")
    suspend fun resetFinished()
}

@Database(entities = [FolderEntity::class, TrackEntity::class], version = 2, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): AppDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) { db.execSQL("ALTER TABLE tracks ADD COLUMN remoteJob TEXT") }
        }
        @Volatile private var inst: AppDb? = null
        fun get(c: Context): AppDb = inst ?: synchronized(this) {
            inst ?: Room.databaseBuilder(c.applicationContext, AppDb::class.java, "stemplayer.db")
                .addMigrations(MIGRATION_1_2).fallbackToDestructiveMigration().build().also { inst = it }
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
