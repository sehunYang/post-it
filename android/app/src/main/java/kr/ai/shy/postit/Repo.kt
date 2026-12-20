package kr.ai.shy.postit

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ServerValue
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Collections

/**
 * 저장된 글 하나. 웹앱의 users/{uid}/notes/{id} 와 같은 모양입니다.
 * [files] 가 있으면 사진·파일 글이고, [text] 에는 파일 이름들이 들어 있습니다(docs/FILES.md).
 */
data class Note(
    val id: String,
    val text: String,
    val createdAt: Long,
    val updatedAt: Long,
    val files: List<NoteFile> = emptyList(),
    val thumb: String? = null
) {
    val isFileNote: Boolean get() = files.isNotEmpty()
}

/**
 * 위젯이 그려야 할 상태. 네트워크가 없으면 마지막으로 받아 둔 값을 씁니다.
 * [stale] 은 서버에서 받지 못하고 캐시로 대신했다는 뜻이며, 저장하지 않습니다.
 */
data class WidgetState(
    val kind: Kind,
    val text: String = "",
    val syncedAt: Long = 0L,
    val stale: Boolean = false,
    /** 고정된 글의 id. 파일을 받아 둘 폴더 이름으로 씁니다. */
    val noteId: String = "",
    /** 사진·파일 글이면 그 파일들, 아니면 비어 있습니다. */
    val files: List<NoteFile> = emptyList(),
    /** 첫 번째 이미지의 미리보기 data URL (없으면 null) */
    val thumb: String? = null
) {
    enum class Kind { SIGNED_OUT, NOTHING_PINNED, OK }
}

/** 올리기 진행 상황. [percent] 는 보낸 바이트 기준(0~100)입니다. */
data class UploadProgress(val doneFiles: Int, val totalFiles: Int, val percent: Int)

/**
 * 여러 파일을 한꺼번에 올릴 때의 진행 상황을 모아 메인 스레드로 알려 줍니다.
 * 크기를 모르는 파일(-1)은 다 올린 뒤에야 셈에 들어갑니다.
 */
private class ProgressMeter(sizes: List<Long>, private val onProgress: (UploadProgress) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val totals = LongArray(sizes.size) { sizes[it].coerceAtLeast(0) }
    private val sent = LongArray(sizes.size)
    private var done = 0
    private var shown: UploadProgress? = null

    init {
        report()
    }

    @Synchronized
    fun sent(index: Int, bytes: Long) {
        sent[index] = bytes
        report()
    }

    /** 줄여서 올리는 사진은 보낼 크기가 원래보다 작으므로, 줄인 뒤의 크기로 맞춥니다. */
    @Synchronized
    fun sized(index: Int, bytes: Long) {
        totals[index] = bytes
        report()
    }

    @Synchronized
    fun finished(index: Int, bytes: Long) {
        totals[index] = bytes
        sent[index] = bytes
        done++
        report()
    }

    private fun report() {
        val total = totals.sum()
        val percent = if (total > 0) (sent.sum().coerceAtMost(total) * 100 / total).toInt() else 0
        val now = UploadProgress(done, totals.size, percent)
        if (now == shown) return
        shown = now
        main.post { onProgress(now) }
    }
}

object Repo {

    private const val PREFS = "postit.widget"
    private const val KEY_KIND = "kind"
    private const val KEY_TEXT = "text"
    private const val KEY_SYNCED_AT = "syncedAt"
    private const val KEY_NOTE_ID = "noteId"
    private const val KEY_FILES = "files"
    private const val KEY_THUMB = "thumb"

    /** 소유자 UID — 파일 하나 100MB 까지 (storage.rules 와 같은 값) */
    private const val OWNER_UID = "PKfixfmWHlVOfBMPPvaileeINRC3"
    private const val MAX_BYTES = 10L * 1024 * 1024
    private const val OWNER_MAX_BYTES = 100L * 1024 * 1024

    /** 파일 글의 text 는 이름들을 ", " 로 이어 이 길이에서 자릅니다. */
    private const val FILE_TEXT_MAX = 200

    /** 위젯을 눌러 앱이 새로 뜰 때 서버 연결을 기다리는 최대 시간 */
    private const val CONNECT_TIMEOUT_MS = 6_000L

    /* ---------- Firebase ---------- */

    val auth: FirebaseAuth get() = FirebaseAuth.getInstance()

    fun uid(): String? = auth.currentUser?.uid

    private fun userRef(uid: String): DatabaseReference =
        FirebaseDatabase.getInstance().reference.child("users").child(uid)

    fun notesRef(uid: String): DatabaseReference = userRef(uid).child("notes")

    fun pinnedRef(uid: String): DatabaseReference = userRef(uid).child("pinned")

    fun rootRef(uid: String): DatabaseReference = userRef(uid)

    /**
     * 새 글을 저장하고 그 id 를 돌려줍니다. 새 글은 곧바로 위젯에 고정됩니다.
     * 한 번의 쓰기로 묶어 글만 저장되고 고정이 빠지는 일이 없게 합니다.
     */
    suspend fun addNote(uid: String, text: String): String {
        val id = notesRef(uid).push().key!!
        rootRef(uid).updateChildren(
            mapOf(
                "notes/$id" to mapOf(
                    "text" to text,
                    "createdAt" to ServerValue.TIMESTAMP,
                    "updatedAt" to ServerValue.TIMESTAMP
                ),
                "pinned" to id
            )
        ).await()
        return id
    }

    /**
     * 사진·파일 글을 저장하고 그 id 를 돌려줍니다. 순서는 docs/FILES.md 를 따릅니다.
     *
     * 1. 글 id 를 먼저 받고 2. 파일을 Storage `users/{uid}/{noteId}/{i}/{name}` 에 올린 뒤
     * 3. 한 번의 쓰기로 글과 `pinned` 를 함께 씁니다. 중간에 실패하면 올린 파일을 지웁니다.
     *
     * 사진은 설정에 따라 줄여서 올리고([NoteFiles.shrinkPhoto]), 여러 개면 [NoteFiles.PARALLEL] 개씩
     * 한꺼번에 올립니다. [fallbackNames] 는 ContentResolver 가 이름을 알려 주지 않을 때 쓸 이름(같은 순서),
     * [onProgress] 는 메인 스레드에서 불립니다.
     */
    suspend fun addFileNote(
        context: Context,
        uid: String,
        uris: List<Uri>,
        fallbackNames: List<String?> = emptyList(),
        onProgress: (UploadProgress) -> Unit = {}
    ): String {
        if (uris.isEmpty()) throw IOException(context.getString(R.string.files_none))
        if (uris.size > NoteFiles.MAX_FILES) {
            throw IOException(context.getString(R.string.files_too_many, NoteFiles.MAX_FILES))
        }

        val started = System.currentTimeMillis()
        val picked = withContext(Dispatchers.IO) {
            uris.mapIndexed { i, uri -> NoteFiles.describe(context, uri, fallbackNames.getOrNull(i)) }
        }
        val maxBytes = if (uid == OWNER_UID) OWNER_MAX_BYTES else MAX_BYTES
        val limitText = context.getString(if (uid == OWNER_UID) R.string.files_limit_owner else R.string.files_limit)
        val shrink = !NoteFiles.keepOriginal(context)

        val id = notesRef(uid).push().key!!
        val progress = ProgressMeter(picked.map { it.size }, onProgress)
        // 올리다 만 것까지 지울 수 있게, 올리기 시작한 경로를 모두 적어 둡니다.
        val paths = Collections.synchronizedList(mutableListOf<String>())
        try {
            val gate = Semaphore(NoteFiles.PARALLEL)
            val (files, thumb) = coroutineScope {
                val thumb = async {
                    picked.firstOrNull { it.type.startsWith("image/") }?.let { NoteFiles.makeThumb(context, it.uri) }
                }
                val files = picked.mapIndexed { i, p ->
                    async {
                        gate.withPermit {
                            uploadOne(context, "users/$uid/$id/$i", id, i, p, shrink, maxBytes, limitText, paths, progress)
                        }
                    }
                }.awaitAll()
                files to thumb.await()
            }

            val note = mutableMapOf<String, Any>(
                "text" to files.joinToString(", ") { it.name }.take(FILE_TEXT_MAX),
                "createdAt" to ServerValue.TIMESTAMP,
                "updatedAt" to ServerValue.TIMESTAMP,
                "files" to files.map {
                    mapOf("path" to it.path, "name" to it.name, "type" to it.type, "size" to it.size)
                }
            )
            if (thumb != null) note["thumb"] = thumb

            rootRef(uid).updateChildren(mapOf("notes/$id" to note, "pinned" to id)).await()
            Log.i(
                NoteFiles.TAG,
                "upload ${files.size} files, ${files.sumOf { it.size } / 1024}KB" +
                    " (원래 ${picked.sumOf { it.size.coerceAtLeast(0) } / 1024}KB) in ${System.currentTimeMillis() - started}ms"
            )
            return id
        } catch (t: Throwable) {
            // 글이 써지지 않았으면 올려 둔 파일은 아무도 가리키지 않으므로 지웁니다(실패해도 무시).
            for (path in paths.toList()) runCatching { NoteFiles.storage.reference.child(path).delete() }
            NoteFiles.forget(context, id)
            throw t
        }
    }

    /**
     * 파일 하나를 [dir]`/{이름}` 에 올리고 글에 적을 정보를 돌려줍니다.
     * 사진이면 먼저 줄여 보고, 올린 것은 받은 파일 자리에도 둡니다([NoteFiles.seed]).
     */
    private suspend fun uploadOne(
        context: Context,
        dir: String,
        noteId: String,
        index: Int,
        file: PickedFile,
        shrink: Boolean,
        maxBytes: Long,
        limitText: String,
        paths: MutableList<String>,
        progress: ProgressMeter
    ): NoteFile {
        val small = if (shrink) shrinkGate.withPermit { NoteFiles.shrinkPhoto(context, file) } else null
        var copy: File? = null
        val onSent = { bytes: Long -> progress.sent(index, bytes) }
        try {
            if (small != null) progress.sized(index, small.length())
            val name = if (small != null) NoteFiles.shrunkName(file.name) else file.name
            val type = if (small != null) "image/jpeg" else file.type
            // 규칙이 서버에서도 막지만, 올리기 전에 알 수 있으면 헛수고를 하지 않습니다.
            if ((small?.length() ?: file.size) > maxBytes) {
                throw IOException(context.getString(R.string.files_too_big, file.name, limitText))
            }
            val path = "$dir/$name"
            paths += path

            val size = when {
                small != null -> StorageApi.upload(context, path, type, small.length(), onSent) { small.inputStream() }
                // 크기를 아는 파일은 그대로 흘려보내고, 중간에 끊기거나 크기가 달랐으면 사본을 떠서 한 번 더 해 봅니다.
                file.size >= 0 -> try {
                    StorageApi.upload(context, path, type, file.size, onSent) {
                        context.contentResolver.openInputStream(file.uri)
                            ?: throw IOException(context.getString(R.string.files_unreadable, file.name))
                    }
                } catch (e: StorageApi.Refused) {
                    throw e
                } catch (e: IOException) {
                    val temp = copyToTemp(context, file, maxBytes, limitText).also { copy = it }
                    StorageApi.upload(context, path, type, temp.length(), onSent) { temp.inputStream() }
                }
                else -> {
                    val temp = copyToTemp(context, file, maxBytes, limitText).also { copy = it }
                    StorageApi.upload(context, path, type, temp.length(), onSent) { temp.inputStream() }
                }
            }

            val noteFile = NoteFile(path, name, type, size)
            progress.finished(index, size)
            withContext(Dispatchers.IO) {
                NoteFiles.seed(context, noteId, index, noteFile, small ?: copy) {
                    context.contentResolver.openInputStream(file.uri)
                }
            }
            return noteFile
        } finally {
            withContext(Dispatchers.IO) {
                small?.delete()
                copy?.delete()
            }
        }
    }

    /** 사진 줄이기는 메모리를 많이 쓰므로 한 번에 둘까지만 합니다. */
    private val shrinkGate = Semaphore(2)

    /** 크기를 알 수 없는 파일을 임시 폴더에 복사합니다. 복사하면서 크기를 재고, 넘으면 올리지 않습니다. */
    @SuppressLint("Recycle") // 스트림은 use { } 로 닫습니다(lint 가 suspend 안의 use 를 따라가지 못함).
    private suspend fun copyToTemp(context: Context, file: PickedFile, maxBytes: Long, limitText: String): File =
        withContext(Dispatchers.IO) {
            val temp = File.createTempFile("up", null, NoteFiles.uploadDir(context))
            try {
                val input = context.contentResolver.openInputStream(file.uri)
                    ?: throw IOException(context.getString(R.string.files_unreadable, file.name))
                input.use { src ->
                    temp.outputStream().use { dst ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = src.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > maxBytes) {
                                throw IOException(context.getString(R.string.files_too_big, file.name, limitText))
                            }
                            dst.write(buffer, 0, n)
                        }
                    }
                }
                temp
            } catch (t: Throwable) {
                temp.delete()
                throw t
            }
        }

    suspend fun updateNote(uid: String, id: String, text: String) {
        notesRef(uid).child(id)
            .updateChildren(mapOf("text" to text, "updatedAt" to ServerValue.TIMESTAMP))
            .await()
    }

    suspend fun deleteNote(context: Context, uid: String, note: Note) {
        deleteNotes(context, uid, listOf(note))
    }

    /**
     * 여러 글을 한 번의 쓰기로 지웁니다.
     * 고정된 글이 포함돼 있으면 같은 쓰기에서 고정도 함께 해제하므로,
     * 중간 상태(없는 글을 가리키는 pinned)가 생기지 않습니다.
     *
     * 사진·파일 글이면 글을 지운 뒤 Storage 의 파일과 기기에 받아 둔 파일도 지웁니다.
     * 이쪽은 기다리지 않고, 실패해도 무시합니다(docs/FILES.md "지우기").
     */
    suspend fun deleteNotes(context: Context, uid: String, notes: List<Note>) {
        if (notes.isEmpty()) return
        val ids = notes.map { it.id }

        val updates = mutableMapOf<String, Any?>()
        for (id in ids) updates["notes/$id"] = null

        val pinned = pinnedRef(uid).get().await().getValue(String::class.java)
        if (pinned != null && pinned in ids) updates["pinned"] = null

        rootRef(uid).updateChildren(updates).await()

        for (note in notes) {
            for (file in note.files) {
                runCatching { NoteFiles.storage.reference.child(file.path).delete() }
            }
            if (note.isFileNote) NoteFiles.forget(context, note.id)
        }
    }

    /* ---------- 읽기 ---------- */

    /** 글 하나를 읽습니다. files · thumb 가 없으면 기존 텍스트 글입니다. */
    fun parseNote(child: DataSnapshot): Note? {
        val id = child.key ?: return null
        val files = child.child("files").children.mapNotNull { f ->
            val path = f.child("path").getValue(String::class.java) ?: return@mapNotNull null
            NoteFile(
                path = path,
                name = f.child("name").getValue(String::class.java)?.takeIf { it.isNotEmpty() }
                    ?: path.substringAfterLast('/'),
                type = f.child("type").getValue(String::class.java)?.takeIf { it.isNotEmpty() }
                    ?: "application/octet-stream",
                size = f.child("size").getValue(Long::class.java) ?: 0L
            )
        }
        return Note(
            id = id,
            text = child.child("text").getValue(String::class.java).orEmpty(),
            createdAt = child.child("createdAt").getValue(Long::class.java) ?: 0L,
            updatedAt = child.child("updatedAt").getValue(Long::class.java) ?: 0L,
            files = files,
            thumb = child.child("thumb").getValue(String::class.java)?.takeIf { it.startsWith("data:image/") }
        )
    }

    suspend fun setPinned(uid: String, id: String?) {
        pinnedRef(uid).setValue(id).await()
    }

    /**
     * 서버와 실제로 연결될 때까지 기다립니다.
     *
     * 위젯을 눌러 앱 프로세스가 새로 뜨면 연결에 몇 초가 걸리는데, 그 전에 부른 get() 은
     * 약 3초 만에 "Client is offline" 으로 실패합니다. 그러면 예전 캐시가 복사되므로,
     * 연결을 먼저 확인한 뒤에 읽습니다.
     */
    private suspend fun awaitConnected(): Boolean {
        val db = FirebaseDatabase.getInstance()
        db.goOnline()
        val ref = db.getReference(".info/connected")
        val connected = callbackFlow {
            val listener = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    trySend(snapshot.getValue(Boolean::class.java) == true)
                }

                override fun onCancelled(error: DatabaseError) {
                    close(error.toException())
                }
            }
            ref.addValueEventListener(listener)
            awaitClose { ref.removeEventListener(listener) }
        }
        return withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connected.first { it } } == true
    }

    /**
     * 위젯이 표시하거나 복사할 최신 글을 서버에서 한 번 읽어 옵니다.
     *
     * 위젯을 눌러 앱이 새로 뜬 직후에는 실시간 연결(웹소켓)을 맺는 데만 1~2초가 걸립니다.
     * 그래서 같은 내용을 REST 로도 함께 물어보고, 먼저 온 답을 씁니다.
     * (앱이 떠 있어 이미 연결돼 있으면 실시간 쪽이, 새로 뜬 때는 REST 쪽이 빠릅니다.)
     */
    suspend fun fetchWidgetState(): WidgetState {
        val uid = uid() ?: return WidgetState(WidgetState.Kind.SIGNED_OUT)
        // 진 쪽을 기다리지 않도록(막힌 HTTP 요청은 바로 멈추지 않습니다) 따로 띄워 두고 먼저 온 답만 받습니다.
        val live = raceScope.async { runCatching { fetchLive(uid) } }
        val rest = raceScope.async { runCatching { fetchRest(uid) } }
        try {
            val (first, other, via) = select {
                live.onAwait { Triple(it, rest, "live") }
                rest.onAwait { Triple(it, live, "rest") }
            }
            if (first.isSuccess) {
                Log.i(NoteFiles.TAG, "sync via $via")
                return first.getOrThrow()
            }
            return other.await().getOrThrow()
        } finally {
            live.cancel()
            rest.cancel()
        }
    }

    private val raceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun toWidgetState(note: Note?): WidgetState =
        if (note == null || note.text.isEmpty()) WidgetState(WidgetState.Kind.NOTHING_PINNED)
        else WidgetState(
            WidgetState.Kind.OK, note.text, System.currentTimeMillis(),
            noteId = note.id, files = note.files, thumb = note.thumb
        )

    /** 실시간 연결로 읽습니다. */
    private suspend fun fetchLive(uid: String): WidgetState {
        if (!awaitConnected()) throw IOException("서버에 연결하지 못했습니다.")
        val pinnedId = pinnedRef(uid).get().await().getValue(String::class.java)
        if (pinnedId.isNullOrEmpty()) return WidgetState(WidgetState.Kind.NOTHING_PINNED)
        return toWidgetState(parseNote(notesRef(uid).child(pinnedId).get().await()))

    }

    /** REST 로 읽습니다. 권한은 실시간 연결과 같은 ID 토큰·같은 규칙으로 판단됩니다. */
    private suspend fun fetchRest(uid: String): WidgetState {
        val token = auth.currentUser?.getIdToken(false)?.await()?.token ?: throw IOException("로그인 토큰이 없습니다.")
        val base = FirebaseDatabase.getInstance().reference.toString().trimEnd('/')
        val auth = URLEncoder.encode(token, "UTF-8")
        return withContext(Dispatchers.IO) {
            val pinnedId = JSONTokener(restGet("$base/users/$uid/pinned.json?auth=$auth")).nextValue() as? String
            if (pinnedId.isNullOrEmpty()) return@withContext WidgetState(WidgetState.Kind.NOTHING_PINNED)
            val id = URLEncoder.encode(pinnedId, "UTF-8")
            val json = JSONTokener(restGet("$base/users/$uid/notes/$id.json?auth=$auth")).nextValue() as? JSONObject
            toWidgetState(json?.let { parseNote(pinnedId, it) })
        }
    }

    private fun restGet(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS.toInt()
            conn.readTimeout = CONNECT_TIMEOUT_MS.toInt()
            if (conn.responseCode !in 200..299) throw IOException("서버 응답 ${conn.responseCode}")
            // 잘 끝난 연결은 끊지 않습니다. 바로 이어지는 두 번째 요청이 같은 연결을 다시 씁니다.
            return conn.inputStream.bufferedReader().use { it.readText() }
        } catch (t: Throwable) {
            conn.disconnect()
            throw t
        }
    }

    /** REST 로 받은 글 하나를 읽습니다. [parseNote] 와 같은 규칙입니다. */
    private fun parseNote(id: String, json: JSONObject): Note {
        // RTDB 는 배열을 {"0": …} 모양으로 돌려줄 때도 있어서 둘 다 받습니다.
        val items: List<JSONObject> = when (val raw = json.opt("files")) {
            is JSONArray -> (0 until raw.length()).mapNotNull { raw.optJSONObject(it) }
            is JSONObject -> raw.keys().asSequence().sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }
                .mapNotNull { raw.optJSONObject(it) }.toList()
            else -> emptyList()
        }
        val files = items.mapNotNull { f ->
            val path = f.optString("path").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            NoteFile(
                path = path,
                name = f.optString("name").takeIf { it.isNotEmpty() } ?: path.substringAfterLast('/'),
                type = f.optString("type").takeIf { it.isNotEmpty() } ?: "application/octet-stream",
                size = f.optLong("size", 0L)
            )
        }
        return Note(
            id = id,
            text = json.optString("text"),
            createdAt = json.optLong("createdAt", 0L),
            updatedAt = json.optLong("updatedAt", 0L),
            files = files,
            thumb = json.optString("thumb").takeIf { it.startsWith("data:image/") }
        )
    }

    /* ---------- 위젯용 로컬 캐시 ---------- */

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun readCache(context: Context): WidgetState {
        val p = prefs(context)
        val kind = runCatching { WidgetState.Kind.valueOf(p.getString(KEY_KIND, null) ?: "") }
            .getOrDefault(WidgetState.Kind.SIGNED_OUT)
        return WidgetState(
            kind,
            p.getString(KEY_TEXT, "") ?: "",
            p.getLong(KEY_SYNCED_AT, 0L),
            noteId = p.getString(KEY_NOTE_ID, "") ?: "",
            files = decodeFiles(p.getString(KEY_FILES, null)),
            thumb = p.getString(KEY_THUMB, null)
        )
    }

    fun writeCache(context: Context, state: WidgetState) {
        prefs(context).edit()
            .putString(KEY_KIND, state.kind.name)
            .putString(KEY_TEXT, state.text)
            .putLong(KEY_SYNCED_AT, if (state.syncedAt > 0) state.syncedAt else System.currentTimeMillis())
            .putString(KEY_NOTE_ID, state.noteId)
            .putString(KEY_FILES, encodeFiles(state.files))
            .putString(KEY_THUMB, state.thumb)
            .apply()
    }

    /** 파일 목록은 작은 JSON 문자열 하나로 캐시에 둡니다. (없으면 null 로 지움) */
    private fun encodeFiles(files: List<NoteFile>): String? {
        if (files.isEmpty()) return null
        val array = JSONArray()
        for (f in files) {
            array.put(
                JSONObject().put("path", f.path).put("name", f.name).put("type", f.type).put("size", f.size)
            )
        }
        return array.toString()
    }

    private fun decodeFiles(json: String?): List<NoteFile> {
        if (json.isNullOrEmpty()) return emptyList()
        return runCatching {
            val array = JSONArray(json)
            (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                NoteFile(o.getString("path"), o.getString("name"), o.getString("type"), o.getLong("size"))
            }
        }.getOrDefault(emptyList())
    }

    fun clearCache(context: Context) {
        writeCache(context, WidgetState(WidgetState.Kind.SIGNED_OUT))
    }

    /**
     * 서버에서 최신 상태를 받아 캐시에 넣고 돌려줍니다.
     * 네트워크 오류 등으로 실패하면 캐시에 있던 값을 그대로 돌려줍니다.
     * 인터넷이 아예 끊겨 있으면 연결을 기다리지 않고 바로 캐시를 씁니다.
     */
    suspend fun syncWidgetState(context: Context): WidgetState {
        val started = System.currentTimeMillis()
        return try {
            if (!hasNetwork(context)) throw IOException("인터넷에 연결되어 있지 않습니다.")
            val fresh = fetchWidgetState()
            writeCache(context, fresh)
            Log.i(NoteFiles.TAG, "sync ${fresh.kind} in ${System.currentTimeMillis() - started}ms")
            fresh
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w(NoteFiles.TAG, "sync failed in ${System.currentTimeMillis() - started}ms: $t")
            readCache(context).copy(stale = true)
        }
    }

    private fun hasNetwork(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)
}
