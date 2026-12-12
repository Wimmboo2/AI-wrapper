package dev.wimmboo.omni.data.local

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import dev.wimmboo.omni.data.model.Chat
import dev.wimmboo.omni.data.model.ChatComparator
import dev.wimmboo.omni.data.model.OmniJson
import dev.wimmboo.omni.data.model.migrateChatBranches
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Entity(tableName = "chats")
data class ChatEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val pinnedAt: Long?,
    val payloadJson: String,
)

/**
 * Lightweight projection used for sidebar listings and startup metadata
 * so multi-MB chat payloads and Base64 images aren't loaded into memory
 * until a conversation is actually opened or exported.
 */
@Immutable
data class ChatSummary(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val pinnedAt: Long?,
) {
    fun recency(): Long = if (updatedAt > 0L) updatedAt else createdAt
}

val ChatSummaryComparator: Comparator<ChatSummary> = Comparator { a, b ->
    val pa = if (a.pinnedAt != null) 1 else 0
    val pb = if (b.pinnedAt != null) 1 else 0
    if (pa != pb) return@Comparator pb - pa
    val ra = a.recency()
    val rb = b.recency()
    if (ra != rb) return@Comparator rb.compareTo(ra)
    b.createdAt.compareTo(a.createdAt)
}

fun Chat.toSummary(): ChatSummary = ChatSummary(
    id = id,
    title = title,
    createdAt = createdAt,
    updatedAt = recency(),
    pinnedAt = pinnedAt,
)

@Dao
interface ChatDao {
    @Query("SELECT * FROM chats ORDER BY CASE WHEN pinnedAt IS NOT NULL THEN 0 ELSE 1 END, updatedAt DESC, createdAt DESC")
    suspend fun getAll(): List<ChatEntity>

    @Query("SELECT id, title, createdAt, updatedAt, pinnedAt FROM chats ORDER BY CASE WHEN pinnedAt IS NOT NULL THEN 0 ELSE 1 END, updatedAt DESC, createdAt DESC")
    suspend fun getSummaries(): List<ChatSummary>

    @Query("SELECT * FROM chats WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ChatEntity?

    @Query(
        "SELECT * FROM chats " +
            "WHERE title LIKE :pattern ESCAPE '\\' OR payloadJson LIKE :pattern ESCAPE '\\' " +
            "ORDER BY CASE WHEN pinnedAt IS NOT NULL THEN 0 ELSE 1 END, updatedAt DESC, createdAt DESC",
    )
    suspend fun searchCandidates(pattern: String): List<ChatEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ChatEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<ChatEntity>)

    @Query("DELETE FROM chats WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM chats")
    suspend fun deleteAll()
}

@Database(entities = [ChatEntity::class], version = 1, exportSchema = false)
abstract class OmniDatabase : RoomDatabase() {
    abstract fun chatDao(): ChatDao

    companion object {
        @Volatile
        private var instance: OmniDatabase? = null

        fun getInstance(context: Context): OmniDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    OmniDatabase::class.java,
                    "omni_chats.db",
                ).build().also { instance = it }
            }
    }
}

/**
 * Room-backed persistence for non-incognito chats.
 * Strict invariant: incognito chats are NEVER persisted to Room or disk.
 */
class ChatRepository(private val dao: ChatDao) {
    private val json = OmniJson.Storage

    suspend fun loadChatSummaries(): List<ChatSummary> = withContext(Dispatchers.IO) {
        dao.getSummaries().sortedWith(ChatSummaryComparator)
    }

    suspend fun loadChatById(id: String): Chat? = withContext(Dispatchers.IO) {
        if (id.isBlank()) return@withContext null
        val entity = dao.getById(id) ?: return@withContext null
        decodeEntity(entity)
    }

    suspend fun loadAllChats(): List<Chat> = withContext(Dispatchers.IO) {
        dao.getAll().mapNotNull(::decodeEntity).sortedWith(ChatComparator)
    }

    suspend fun searchChats(query: String): List<Chat> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val pattern = "%${escapeLikeQuery(trimmed)}%"
        dao.searchCandidates(pattern)
            .mapNotNull(::decodeEntity)
            .filter { chat ->
                chat.title.contains(trimmed, ignoreCase = true) ||
                    chat.messages.any { it.content.contains(trimmed, ignoreCase = true) }
            }
            .sortedWith(ChatComparator)
    }

    suspend fun saveChat(chat: Chat) = withContext(Dispatchers.IO) {
        val entity = encodeChat(chat) ?: return@withContext
        dao.upsert(entity)
    }

    suspend fun saveChats(chats: List<Chat>) = withContext(Dispatchers.IO) {
        val entities = chats.mapNotNull(::encodeChat)
        if (entities.isEmpty()) return@withContext
        dao.upsertAll(entities)
    }

    suspend fun deleteChat(id: String) = withContext(Dispatchers.IO) {
        if (id.isBlank()) return@withContext
        dao.deleteById(id)
    }

    private fun decodeEntity(entity: ChatEntity): Chat? = try {
        val decoded = json.decodeFromString(Chat.serializer(), entity.payloadJson)
        if (decoded.incognito) null
        else migrateChatBranches(decoded.copy(incognito = false))
    } catch (_: Exception) {
        null
    }

    private fun encodeChat(chat: Chat): ChatEntity? {
        if (chat.incognito || chat.id.isBlank()) return null
        val clean = chat.copy(incognito = false)
        val payload = json.encodeToString(Chat.serializer(), clean)
        return ChatEntity(
            id = clean.id,
            title = clean.title,
            createdAt = clean.createdAt,
            updatedAt = clean.recency(),
            pinnedAt = clean.pinnedAt,
            payloadJson = payload,
        )
    }

    private fun escapeLikeQuery(raw: String): String {
        val sb = StringBuilder(raw.length + 4)
        for (c in raw) {
            if (c == '\\' || c == '%' || c == '_') sb.append('\\')
            sb.append(c)
        }
        return sb.toString()
    }
}
