package app.touchai.android

import app.touchai.core.openai.*
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*

data class ChatHistoryEntry(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val turnCount: Int,
    val pending: Boolean = false,
    val pairedChatId: String? = null,
    val pairSlot: Int? = null,
)

internal fun collapsePairedEntries(entries: List<ChatHistoryEntry>): List<ChatHistoryEntry> {
    val byId = entries.associateBy { it.id }
    val seen = HashSet<String>(entries.size)
    val result = ArrayList<ChatHistoryEntry>(entries.size)
    for (entry in entries) {
        if (!seen.add(entry.id)) continue
        val partner = entry.pairedChatId?.let(byId::get)
        if (partner != null && seen.add(partner.id)) {
            val primary = if (partner.pairSlot == 0 && entry.pairSlot != 0) partner else entry
            val other = if (primary.id == entry.id) partner else entry
            result.add(
                primary.copy(
                    updatedAt = maxOf(primary.updatedAt, other.updatedAt),
                    pending = primary.pending || other.pending,
                    pairedChatId = other.id,
                ),
            )
        } else {
            result.add(entry)
        }
    }
    return result.sortedByDescending { it.updatedAt }
}

data class SavedChat(
    val id: String,
    val updatedAt: Long,
    val selectedPreset: String?,
    val turns: List<ChatTurn>,
    val tree: ChatTree? = null,
    val pairedChatId: String? = null,
    val pairSlot: Int? = null,
) {
    val resolvedTree: ChatTree get() = tree ?: ChatTree.fromLinear(turns)
    val latestTurns: List<ChatTurn> get() = tree?.latestTurns()?.takeIf { it.isNotEmpty() } ?: turns
    val entry: ChatHistoryEntry
        get() {
            val latest = latestTurns
            return ChatHistoryEntry(
                id = id,
                title = latest.first().user.text.replace(Regex("\\s+"), " ").trim().take(80).ifEmpty {
                    latest.first().user.files.firstOrNull()?.name?.take(80) ?: "Image chat"
                },
                updatedAt = updatedAt,
                turnCount = latest.size,
                pending = tree?.hasRunningNodes == true || turns.any { it.isRunning } || latest.last().isRunning,
                pairedChatId = pairedChatId,
                pairSlot = pairSlot,
            )
        }

    fun updateActiveLeaf(updatedAt: Long, transform: (ChatTurn) -> ChatTurn): SavedChat {
        val currentTree = tree
        if (currentTree != null) {
            val updatedTree = currentTree.updateActiveLeaf(transform)
            return copy(updatedAt = updatedAt, turns = updatedTree.activeTurns(), tree = updatedTree.takeIf { it.hasBranches })
        }
        return copy(updatedAt = updatedAt, turns = turns.dropLast(1) + transform(turns.last()))
    }

    fun updateNode(nodeId: String?, updatedAt: Long, transform: (ChatTurn) -> ChatTurn): SavedChat {
        val currentTree = tree
        if (currentTree != null && nodeId != null) {
            val updatedTree = currentTree.updateNode(nodeId, transform)
            return copy(updatedAt = updatedAt, turns = updatedTree.activeTurns(), tree = updatedTree.takeIf { it.hasBranches })
        }
        return updateActiveLeaf(updatedAt, transform)
    }

    fun selectBranch(nodeId: String): SavedChat {
        val currentTree = tree ?: return this
        val updatedTree = currentTree.selectBranch(nodeId)
        return copy(turns = updatedTree.activeTurns(), tree = updatedTree.takeIf { it.hasBranches })
    }
}

interface ChatHistoryRepository {
    suspend fun save(chat: SavedChat)
    suspend fun list(): List<ChatHistoryEntry>
    suspend fun search(query: String): List<ChatHistorySearchResult>
    suspend fun load(id: String): SavedChat
    suspend fun delete(id: String)
}

class ChatHistoryStore(private val directory: File, private val cipher: ApiKeyCipher) : ChatHistoryRepository {
    private class BlobCacheEntry(
        val ref: WeakReference<String>,
        val chatId: String,
        val fileName: String,
    )

    private val mutex = Mutex()
    private val index = ChatHistorySearchIndex()
    @Volatile private var indexLoaded = false
    private var journalLines = 0
    private val pendingPersisted = HashSet<String>()
    private val blobCache = ArrayList<BlobCacheEntry>()

    @OptIn(ExperimentalSerializationApi::class)
    override suspend fun save(chat: SavedChat) = access {
        val entry = chat.entry
        val header = buildJsonObject {
            put("id", entry.id); put("title", entry.title); put("updatedAt", entry.updatedAt); put("turnCount", entry.turnCount)
            put("pending", entry.pending)
            entry.pairedChatId?.let { put("pairedChatId", it) }
            entry.pairSlot?.let { put("pairSlot", it) }
        }
        val referencedBlobs = HashSet<String>()
        val body = encodeChatBody(
            selectedPreset = chat.selectedPreset,
            turns = chat.turns,
            tree = chat.tree,
            pairedChatId = chat.pairedChatId,
            pairSlot = chat.pairSlot,
            encodeImageUrl = { url -> externalizeImageUrl(chat.id, url, referencedBlobs) },
        ) { turn ->
            cipher.encrypt(turn.ai.api.apiKey)
        }
        // Keep the small list entry on its own line so browsing history never loads image data.
        // Stream JSON directly to UTF-8 bytes to avoid materializing giant intermediate Strings.
        val temporary = File(directory, "${chat.id}.tmp")
        BufferedOutputStream(FileOutputStream(temporary)).use { output ->
            Json.encodeToStream(JsonObject.serializer(), header, output)
            output.write('\n'.code)
            Json.encodeToStream(JsonObject.serializer(), body, output)
        }
        val target = file(chat.id)
        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        pruneUnreferencedBlobs(chat.id, referencedBlobs)
        val record = IndexedChatRecord(entry, target.length(), target.lastModified(), extractSearchText(chat))
        if (indexLoaded) index.upsert(record)
        // Avoid rewriting the search index on every 1 Hz streaming save; persist on transitions and final saves.
        val shouldPersist = if (entry.pending) pendingPersisted.add(chat.id) else { pendingPersisted.remove(chat.id); true }
        if (shouldPersist) appendIndexLine(encodeIndexUpsert(record))
        Unit
    }

    override suspend fun list(): List<ChatHistoryEntry> = access {
        ensureIndexLoaded()
        index.listEntries()
    }

    override suspend fun search(query: String): List<ChatHistorySearchResult> {
        if (!indexLoaded) access { ensureIndexLoaded() }
        return withContext(Dispatchers.Default) {
            mutex.withLock { index.search(query) }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    override suspend fun load(id: String): SavedChat = access {
        BufferedInputStream(FileInputStream(file(id))).use { stream ->
            val header = Json.parseToJsonElement(readUtf8Line(stream)).jsonObject
            val body = Json.decodeFromStream(JsonElement.serializer(), stream).jsonObject
            val loadedBlobs = HashMap<String, String>()
            val decoded = decodeChatBody(
                body = body,
                decodeImageUrl = { url -> resolveImageUrl(id, url, loadedBlobs, mimeTypeHint = null) },
                decodeFileUrl = { url, mimeType -> resolveImageUrl(id, url, loadedBlobs, mimeTypeHint = mimeType) },
            ) { turnObj ->
                cipher.decrypt(turnObj.getValue("ai").jsonObject.string("encryptedApiKey"))
            }
            val pairedChatId = header["pairedChatId"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                ?: decoded.pairedChatId
            val pairSlot = header["pairSlot"]?.jsonPrimitive?.intOrNull ?: decoded.pairSlot
            SavedChat(id, header.getValue("updatedAt").jsonPrimitive.long, decoded.selectedPreset, decoded.turns, decoded.tree, pairedChatId, pairSlot)
        }
    }

    override suspend fun delete(id: String) = access {
        Files.delete(file(id).toPath())
        deleteBlobDirectory(id)
        blobCache.removeAll { it.chatId == id || it.ref.get() == null }
        pendingPersisted.remove(id)
        if (indexLoaded) index.remove(id)
        if (indexFile().exists()) appendIndexLine(encodeIndexDelete(id))
    }

    private fun ensureIndexLoaded() {
        if (indexLoaded) return
        index.clear()
        journalLines = 0
        var needsCompact = false
        val persisted = indexFile()
        if (persisted.exists()) {
            persisted.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.isBlank()) continue
                    journalLines++
                    if (!applyIndexLine(line)) needsCompact = true
                }
            }
            if (journalLines > COMPACT_MIN_LINES && journalLines > index.size * 2) needsCompact = true
        }
        val diskIds = HashSet<String>()
        Files.list(directory.toPath()).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".jsonl") }.forEach { path ->
                val id = path.fileName.toString().removeSuffix(".jsonl")
                diskIds.add(id)
                val target = path.toFile()
                val size = target.length()
                val modified = target.lastModified()
                val cached = index.get(id)
                if (cached != null && !cached.entry.pending && cached.fileSize == size && cached.fileModified == modified) {
                    return@forEach
                }
                val record = indexFromChatFile(target, size, modified)
                index.upsert(record)
                if (record.entry.pending) pendingPersisted.add(record.entry.id)
                needsCompact = true
            }
        }
        for (staleId in index.ids()) {
            if (staleId !in diskIds) {
                index.remove(staleId)
                needsCompact = true
            }
        }
        if (needsCompact || (!persisted.exists() && index.size > 0)) compactIndex()
        indexLoaded = true
    }

    private fun indexFromChatFile(file: File, size: Long, modified: Long): IndexedChatRecord =
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            val header = Json.parseToJsonElement(reader.readLine()).jsonObject
            val entry = ChatHistoryEntry(
                header.string("id"),
                header.string("title"),
                header.getValue("updatedAt").jsonPrimitive.long,
                header.getValue("turnCount").jsonPrimitive.int,
                header["pending"]?.jsonPrimitive?.boolean ?: false,
                header["pairedChatId"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
                header["pairSlot"]?.jsonPrimitive?.intOrNull,
            )
            IndexedChatRecord(entry, size, modified, extractSearchTextFromBody(reader))
        }

    private fun applyIndexLine(line: String): Boolean = try {
        val obj = Json.parseToJsonElement(line).jsonObject
        if (obj["v"]?.jsonPrimitive?.intOrNull != INDEX_VERSION) return false
        when (obj["op"]?.jsonPrimitive?.contentOrNull) {
            "u" -> {
                val entry = ChatHistoryEntry(
                    obj.string("id"),
                    obj.string("title"),
                    obj.getValue("updatedAt").jsonPrimitive.long,
                    obj.getValue("turnCount").jsonPrimitive.int,
                    obj["pending"]?.jsonPrimitive?.boolean ?: false,
                    obj["pairedChatId"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
                    obj["pairSlot"]?.jsonPrimitive?.intOrNull,
                )
                index.upsert(IndexedChatRecord(
                    entry,
                    obj.getValue("fileSize").jsonPrimitive.long,
                    obj.getValue("fileModified").jsonPrimitive.long,
                    obj.string("text"),
                ))
                true
            }
            "d" -> {
                index.remove(obj.string("id"))
                true
            }
            else -> false
        }
    } catch (_: Exception) {
        false
    }

    private fun appendIndexLine(line: String) {
        FileOutputStream(indexFile(), true).bufferedWriter(Charsets.UTF_8).use { it.appendLine(line) }
        journalLines++
        if (indexLoaded && journalLines > COMPACT_MIN_LINES && journalLines > index.size * 2) {
            compactIndex()
        }
    }

    private fun compactIndex() {
        val temporary = File(directory, "search.index.tmp")
        temporary.bufferedWriter(Charsets.UTF_8).use { writer ->
            index.allRecords().forEach { writer.appendLine(encodeIndexUpsert(it)) }
        }
        Files.move(temporary.toPath(), indexFile().toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        journalLines = index.size
    }

    private fun encodeIndexUpsert(record: IndexedChatRecord): String = buildJsonObject {
        put("v", INDEX_VERSION)
        put("op", "u")
        put("id", record.entry.id)
        put("title", record.entry.title)
        put("updatedAt", record.entry.updatedAt)
        put("turnCount", record.entry.turnCount)
        put("pending", record.entry.pending)
        record.entry.pairedChatId?.let { put("pairedChatId", it) }
        record.entry.pairSlot?.let { put("pairSlot", it) }
        put("fileSize", record.fileSize)
        put("fileModified", record.fileModified)
        put("text", record.searchText)
    }.toString()

    private fun encodeIndexDelete(id: String): String = buildJsonObject {
        put("v", INDEX_VERSION)
        put("op", "d")
        put("id", id)
    }.toString()

    private fun externalizeImageUrl(chatId: String, url: String, referencedBlobs: MutableSet<String>): String {
        findCachedBlob(chatId, url)?.let { cachedFile ->
            if (File(blobDir(chatId), cachedFile).exists()) {
                referencedBlobs.add(cachedFile)
                return "$BLOB_PREFIX$cachedFile"
            }
        }
        if (!url.startsWith(DATA_PREFIX)) return url
        val marker = url.indexOf(BASE64_MARKER, startIndex = DATA_PREFIX.length)
        if (marker < 0) return url
        val mime = url.substring(DATA_PREFIX.length, marker)
        if (mime.isBlank()) return url
        val ext = if (mime.startsWith("image/")) {
            extensionForSubtype(mime.removePrefix("image/")) ?: "bin"
        } else {
            "bin"
        }
        val payload = url.substring(marker + BASE64_MARKER.length)
        if (payload.isEmpty()) return url
        val bytes = try { Base64.getDecoder().decode(payload) } catch (_: IllegalArgumentException) { return url }
        if (payload.length != ((bytes.size + 2) / 3) * 4) return url
        val fileName = "${sha256Hex(bytes)}.$ext"
        val dir = blobDir(chatId)
        Files.createDirectories(dir.toPath())
        val target = File(dir, fileName)
        if (!target.exists()) {
            val temporary = File(dir, "$fileName.tmp")
            FileOutputStream(temporary).use { it.write(bytes) }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        referencedBlobs.add(fileName)
        rememberBlob(chatId, url, fileName)
        return "$BLOB_PREFIX$fileName"
    }

    private fun resolveImageUrl(
        chatId: String,
        url: String,
        loadedBlobs: MutableMap<String, String>,
        mimeTypeHint: String? = null,
    ): String {
        if (!url.startsWith(BLOB_PREFIX)) return url
        val fileName = url.removePrefix(BLOB_PREFIX)
        val mime = mimeTypeForBlob(fileName, mimeTypeHint) ?: throw IOException("Invalid blob reference: $fileName")
        val cacheKey = "$fileName|$mime"
        loadedBlobs[cacheKey]?.let { return it }
        val bytes = File(blobDir(chatId), fileName).readBytes()
        val dataUrl = "data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}"
        loadedBlobs[cacheKey] = dataUrl
        rememberBlob(chatId, dataUrl, fileName)
        return dataUrl
    }

    private fun pruneUnreferencedBlobs(chatId: String, referencedBlobs: Set<String>) {
        val dir = blobDir(chatId)
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            if (child.name !in referencedBlobs) child.delete()
        }
        if (referencedBlobs.isEmpty()) dir.delete()
    }

    private fun deleteBlobDirectory(chatId: String) {
        val dir = blobDir(chatId)
        if (!dir.exists()) return
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
    }

    private fun findCachedBlob(chatId: String, url: String): String? {
        var matched: String? = null
        val iterator = blobCache.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val referent = entry.ref.get()
            if (referent == null) {
                iterator.remove()
            } else if (entry.chatId == chatId && referent === url) {
                matched = entry.fileName
            }
        }
        return matched
    }

    private fun rememberBlob(chatId: String, url: String, fileName: String) {
        blobCache.removeAll { entry ->
            val referent = entry.ref.get()
            referent == null || (entry.chatId == chatId && referent === url)
        }
        if (blobCache.size >= MAX_BLOB_CACHE_ENTRIES) blobCache.removeAt(0)
        blobCache.add(BlobCacheEntry(WeakReference(url), chatId, fileName))
    }

    private fun readUtf8Line(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1 || b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun file(id: String) = File(directory, "$id.jsonl")
    private fun blobDir(id: String) = File(File(directory, BLOBS_DIR), id)
    private fun indexFile() = File(directory, "search.index")
    private suspend fun <T> access(block: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock { Files.createDirectories(directory.toPath()); block() }
    }

    private companion object {
        const val INDEX_VERSION = 1
        const val COMPACT_MIN_LINES = 64
        const val BLOBS_DIR = "blobs"
        const val BLOB_PREFIX = "blob:"
        const val DATA_PREFIX = "data:"
        const val BASE64_MARKER = ";base64,"
        const val MAX_BLOB_CACHE_ENTRIES = 128
        val BLOB_FILE_REGEX = Regex("^[0-9a-f]{64}\\.(png|jpg|webp|gif|bin)$")
        val HEX_DIGITS = "0123456789abcdef".toCharArray()

        fun extensionForSubtype(subtype: String): String? = when (subtype) {
            "png" -> "png"
            "jpeg" -> "jpg"
            "webp" -> "webp"
            "gif" -> "gif"
            else -> null
        }

        fun mimeTypeForBlob(fileName: String, mimeTypeHint: String? = null): String? {
            if (!BLOB_FILE_REGEX.matches(fileName)) return null
            return when (fileName.substringAfterLast('.')) {
                "png" -> "image/png"
                "jpg" -> "image/jpeg"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "bin" -> mimeTypeHint?.takeIf(String::isNotBlank) ?: "application/octet-stream"
                else -> null
            }
        }

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val chars = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val value = digest[i].toInt() and 0xFF
                chars[i * 2] = HEX_DIGITS[value ushr 4]
                chars[i * 2 + 1] = HEX_DIGITS[value and 0x0F]
            }
            return String(chars)
        }
    }
}


private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.optionalString(key: String) = getValue(key).jsonPrimitive.contentOrNull
