package kr.ai.shy.postit

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.core.graphics.createBitmap
import com.google.firebase.storage.FirebaseStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 글에 붙은 파일 하나. 본체는 Storage 의 [path] 에 있습니다(docs/FILES.md).
 * 이미지인지는 [type] 으로만 판단합니다.
 */
data class NoteFile(
    val path: String,
    val name: String,
    val type: String,
    val size: Long
) {
    val isImage: Boolean get() = type.startsWith("image/")

    /** 내용을 글자로 복사할 수 있는 파일(txt·md·csv 등). 종류를 모르고 올라온 경우가 있어 확장자도 봅니다. */
    val isText: Boolean
        get() = type.startsWith("text/") || type in TEXT_TYPES ||
            name.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS

    private companion object {
        val TEXT_TYPES = setOf("application/json", "application/xml", "application/x-yaml", "application/yaml")
        val TEXT_EXTENSIONS = setOf(
            "txt", "text", "md", "markdown", "csv", "tsv", "log", "json", "xml", "yaml", "yml",
            "ini", "cfg", "conf", "srt", "smi", "html", "htm", "css", "js", "ts", "py", "java", "kt", "c", "cpp", "h", "sh"
        )
    }
}

/** 올리기 전에 ContentResolver 로 알아낸 파일 정보. [size] 를 모르면 -1. */
data class PickedFile(
    val uri: Uri,
    val name: String,
    val type: String,
    val size: Long
)

/**
 * 사진·파일 공유에 필요한 기기 쪽 일들을 모아 둡니다.
 *
 * - 고른 파일의 이름·크기·종류 읽기, 이름 다듬기, 미리보기(thumb) 만들기
 * - 받은 파일을 cacheDir/received/{noteId}/{i}/{name} 에 받아 두기
 * - FileProvider 주소로 바꿔 클립보드·공유에 넘기기
 *
 * 서버에 쓰는 순서는 [Repo.addFileNote] 에 있습니다.
 */
object NoteFiles {

    const val TAG = "PostIt"

    /** 글 하나에 붙일 수 있는 파일 수 (규칙 언어로는 셀 수 없어 클라이언트가 지킵니다) */
    const val MAX_FILES = 10

    /** 미리보기 긴 변 / JPEG 품질 / data URL 최대 길이 */
    private const val THUMB_SIDE = 320
    private const val THUMB_QUALITY = 70
    private const val THUMB_MAX_CHARS = 60_000
    private const val THUMB_PREFIX = "data:image/jpeg;base64,"

    private const val NAME_MAX = 200
    private const val RECEIVED_DIR = "received"

    /** 글자 파일을 내용으로 복사할 최대 크기. 클립보드는 바인더로 오가므로 넉넉히 작게 잡습니다. */
    private const val TEXT_COPY_MAX = 512L * 1024

    /**
     * 올리기 전에 사진을 줄이는 기준(docs/FILES.md "사진 줄이기").
     * 긴 변 2560px · JPEG 85%. 1MB 보다 작은 사진과 PNG·GIF(스크린샷·움짤)는 그대로 둡니다.
     */
    private const val SHRINK_SIDE = 2560
    private const val SHRINK_QUALITY = 85
    private const val SHRINK_MIN_BYTES = 1024L * 1024
    private val SHRINK_TYPES = setOf("image/jpeg", "image/heic", "image/heif")

    /** 한꺼번에 주고받는 파일 수. 하나씩 차례로 하면 파일 수만큼 느려집니다. */
    const val PARALLEL = 3

    /** 위젯에 고정된 글의 파일을 미리 받아 둘 최대 크기(전체 합). 데이터 요금이 드는 망에서는 작게. */
    private const val PREFETCH_MAX = 50L * 1024 * 1024
    private const val PREFETCH_MAX_METERED = 8L * 1024 * 1024

    /** 올린 파일을 받은 파일 자리에도 둘 최대 크기 */
    private const val SEED_MAX = 50L * 1024 * 1024

    /** 받아 둔 글 폴더를 몇 개까지 남길지. 오래된 것부터 지웁니다. */
    private const val KEEP_RECEIVED = 20

    /** 오프라인일 때 Storage 가 기본 2분까지 재시도하므로 짧게 줄입니다. */
    private const val OPERATION_RETRY_MS = 20_000L

    /** 버킷 이름과 파일 지우기에만 씁니다. 올리고 받는 일은 [StorageApi] 가 합니다. */
    val storage: FirebaseStorage by lazy {
        FirebaseStorage.getInstance().apply { maxOperationRetryTimeMillis = OPERATION_RETRY_MS }
    }

    fun authority(context: Context): String = context.packageName + ".files"

    /* ---------- 이름 다듬기 (모든 클라이언트 공통 규칙) ---------- */

    private val BAD_CHARS = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]")

    /**
     * docs/FILES.md 의 "파일 이름 다듬기" 1~4번.
     * 금지 문자 → `_`, 앞뒤 공백·마침표 제거, 200자 넘으면 확장자를 살려 앞부분만, 비면 `file`.
     */
    fun sanitizeName(raw: String): String {
        var name = raw.replace(BAD_CHARS, "_")
            .trim { it.isWhitespace() || it == '.' }

        if (name.length > NAME_MAX) {
            val dot = name.lastIndexOf('.')
            val ext = if (dot > 0 && name.length - dot <= 16) name.substring(dot) else ""
            name = cutChars(name.substring(0, name.length - ext.length), NAME_MAX - ext.length) + ext
            name = name.trim { it.isWhitespace() || it == '.' }
        }
        return name.ifEmpty { "file" }
    }

    /** 서로게이트 쌍(이모지 등)을 반으로 자르지 않도록 [max] 글자까지 남깁니다. */
    private fun cutChars(s: String, max: Int): String {
        if (s.length <= max) return s
        var end = max
        if (end > 0 && Character.isHighSurrogate(s[end - 1])) end--
        return s.substring(0, end)
    }

    /** 5번 규칙 — 이름 없는 이미지(붙여넣은 스크린샷 등): `이미지-YYYYMMDD-HHMMSS.png` (로컬 시각) */
    private fun unnamedImageName(type: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(type)
            ?.takeIf { type != "image/png" }
            ?: "png"
        return "이미지-$stamp.$ext"
    }

    /** 위젯 등 좁은 곳에 쓰는 한 줄 요약. "🖼 스크린샷.png" 또는 "파일 3개 · 보고서.pdf 외 2개" */
    fun summary(context: Context, files: List<NoteFile>): String {
        val first = files.firstOrNull() ?: return ""
        return when {
            files.size > 1 -> context.getString(R.string.files_many, files.size, first.name, files.size - 1)
            first.isImage -> context.getString(R.string.files_image_one, first.name)
            else -> context.getString(R.string.files_file_one, first.name)
        }
    }

    /* ---------- 고른 파일 읽기 ---------- */

    /**
     * 파일 이름·크기·종류를 읽습니다. 이름을 못 얻으면 [fallbackName] → 이미지면 `이미지-…` → `file`.
     * 크기를 모르면 -1 을 돌려주고, 올릴 때 실제로 읽으며 확인합니다.
     */
    fun describe(context: Context, uri: Uri, fallbackName: String?): PickedFile {
        val resolver = context.contentResolver
        var name: String? = null
        var size = -1L

        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val s = c.getColumnIndex(OpenableColumns.SIZE)
                        if (n >= 0 && !c.isNull(n)) name = c.getString(n)
                        if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                    }
                }
        }
        if (size < 0) {
            size = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
            }.getOrNull() ?: -1L
        }

        val type = resolver.getType(uri)
            ?: name?.substringAfterLast('.', "")?.lowercase()
                ?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
            ?: "application/octet-stream"

        val chosen = name?.takeIf { it.isNotBlank() }
            ?: fallbackName?.takeIf { it.isNotBlank() }
            ?: if (type.startsWith("image/")) unnamedImageName(type) else "file"

        return PickedFile(uri, sanitizeName(chosen), type, size)
    }

    /* ---------- 올리기 전에 사진 줄이기 ---------- */

    private const val PREFS = "postit.settings"
    private const val KEY_ORIGINAL = "uploadOriginal"

    /** "사진 원본으로 올리기" 설정. 기본은 꺼짐(줄여서 빠르게). */
    fun keepOriginal(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ORIGINAL, false)

    fun setKeepOriginal(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ORIGINAL, value).apply()
    }

    /** 올릴 파일을 잠시 두는 폴더(줄인 사진, 크기를 모르는 파일의 사본). */
    fun uploadDir(context: Context): File = File(context.cacheDir, "upload").apply { mkdirs() }

    /**
     * 사진을 긴 변 [SHRINK_SIDE]px JPEG 로 줄여 임시 파일에 씁니다. 사진의 회전(EXIF)은 반영됩니다.
     * 줄일 대상이 아니거나 줄여도 득이 없으면 null — 그때는 원본을 그대로 올립니다.
     */
    suspend fun shrinkPhoto(context: Context, file: PickedFile): File? = withContext(Dispatchers.IO) {
        // 회전을 맞춰 주는 ImageDecoder 가 Android 9 부터 있습니다. 그 아래는 원본 그대로.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return@withContext null
        if (file.type !in SHRINK_TYPES || file.size in 0 until SHRINK_MIN_BYTES) return@withContext null

        var out: File? = null
        runCatching {
            val source = ImageDecoder.createSource(context.contentResolver, file.uri)
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = max(info.size.width, info.size.height)
                if (longest > SHRINK_SIDE) {
                    val scale = SHRINK_SIDE.toFloat() / longest
                    decoder.setTargetSize(
                        max(1, (info.size.width * scale).roundToInt()),
                        max(1, (info.size.height * scale).roundToInt())
                    )
                }
            }
            val target = File.createTempFile("shrink", ".jpg", uploadDir(context)).also { out = it }
            target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, SHRINK_QUALITY, it) }
            bitmap.recycle()
            // 이미 충분히 작은 사진이면 다시 압축해 봐야 화질만 잃습니다.
            if (target.length() == 0L || (file.size >= 0 && target.length() >= file.size * 9 / 10)) null else target
        }.getOrNull().also { kept -> if (kept == null) out?.delete() }
    }

    /** 줄인 사진의 이름. JPEG 로 바뀌므로 확장자가 다르면(heic 등) `.jpg` 로 바꿉니다. */
    fun shrunkName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext == "jpg" || ext == "jpeg") return name
        val stem = if (ext.isEmpty()) name else name.substringBeforeLast('.')
        return sanitizeName("$stem.jpg")
    }

    /* ---------- 미리보기 ---------- */

    /**
     * 첫 번째 이미지로 미리보기 data URL 을 만듭니다.
     * 긴 변 320px, JPEG 70%. 60,000자를 넘으면 품질을 낮춰 보고, 그래도 넘거나 못 읽으면 null.
     */
    suspend fun makeThumb(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            val decoded = decodeSmall(context, uri) ?: return@runCatching null
            val scaled = fitOnWhite(decoded, THUMB_SIDE)
            if (scaled !== decoded) decoded.recycle()

            var result: String? = null
            for (quality in intArrayOf(THUMB_QUALITY, 50, 30)) {
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val url = THUMB_PREFIX + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                if (url.length <= THUMB_MAX_CHARS) {
                    result = url
                    break
                }
            }
            scaled.recycle()
            result
        }.getOrNull()
    }

    /**
     * 긴 변이 320px 이상 남는 선에서 크게 줄여 읽습니다.
     * Android 9 이상은 ImageDecoder 가 사진의 회전(EXIF)까지 맞춰 주고, 그 아래는 inSampleSize 로 읽습니다.
     */
    private fun decodeSmall(context: Context, uri: Uri): Bitmap? {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(resolver, uri)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(sampleSize(info.size.width, info.size.height))
            }
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
        }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    }

    /** 긴 변이 [THUMB_SIDE] 아래로 내려가지 않는 가장 큰 2의 거듭제곱 */
    private fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        val longest = max(width, height)
        while (longest / (sample * 2) >= THUMB_SIDE) sample *= 2
        return sample
    }

    /** 긴 변을 [side] 에 맞추고 흰 바탕에 그립니다. (투명한 PNG 가 JPEG 에서 검게 나오지 않게) */
    private fun fitOnWhite(src: Bitmap, side: Int): Bitmap {
        val longest = max(src.width, src.height)
        val scale = if (longest > side) side.toFloat() / longest else 1f
        val w = max(1, (src.width * scale).roundToInt())
        val h = max(1, (src.height * scale).roundToInt())

        val out = createBitmap(w, h)
        out.eraseColor(Color.WHITE)
        Canvas(out).drawBitmap(src, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /**
     * 미리보기 data URL 을 화면용 비트맵으로 풉니다.
     * [maxSide] 보다 크면 inSampleSize 로 줄여 읽습니다. (위젯 RemoteViews 는 작게 보내야 합니다)
     */
    fun decodeThumb(thumb: String?, maxSide: Int): Bitmap? {
        if (thumb.isNullOrEmpty() || !thumb.startsWith("data:image/")) return null
        return runCatching {
            val bytes = Base64.decode(thumb.substringAfter(','), Base64.DEFAULT)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                inSampleSize = sample
            })
        }.getOrNull()
    }

    /* ---------- 받은 파일 (기기 캐시) ---------- */

    private fun receivedRoot(context: Context) = File(context.cacheDir, RECEIVED_DIR)

    private fun noteDir(context: Context, noteId: String) =
        File(receivedRoot(context), sanitizeName(noteId))

    private fun localFile(context: Context, noteId: String, index: Int, file: NoteFile) =
        File(File(noteDir(context, noteId), index.toString()), sanitizeName(file.name))

    /** 이미 같은 크기로 받아 둔 파일이면 다시 받지 않습니다. */
    private fun isCached(local: File, file: NoteFile) =
        local.isFile && local.length() == file.size

    /** 모두 받아 둔 상태면 그 파일들을, 하나라도 없으면 null. (오프라인일 때 씁니다) */
    fun cached(context: Context, noteId: String, files: List<NoteFile>): List<File>? {
        val locals = files.mapIndexed { i, f -> localFile(context, noteId, i, f) }
        return if (files.isNotEmpty() && locals.zip(files).all { (l, f) -> isCached(l, f) }) locals else null
    }

    /**
     * 글의 파일들을 cacheDir/received/{noteId}/{i}/{name} 에 받아 두고 그 파일들을 돌려줍니다.
     * 같은 크기로 이미 있으면 건너뛰고, 여러 개면 [PARALLEL] 개씩 한꺼번에 받습니다.
     * [onProgress] 는 받은 비율(0~100)로, 메인 스레드에서 불립니다. 끝나면 오래된 글 폴더를 정리합니다.
     */
    suspend fun download(
        context: Context,
        noteId: String,
        files: List<NoteFile>,
        onProgress: (Int) -> Unit = {}
    ): List<File> {
        val locals = files.mapIndexed { i, f -> localFile(context, noteId, i, f) }
        val missing = files.indices.filter { !isCached(locals[it], files[it]) }

        if (missing.isNotEmpty()) {
            val started = System.currentTimeMillis()
            val total = missing.sumOf { files[it].size }.coerceAtLeast(1)
            val got = LongArray(files.size)
            val main = Handler(Looper.getMainLooper())
            val lock = Any()
            var shown = -1
            // 여러 파일을 받는 스레드에서 한꺼번에 불립니다. 바뀐 때만 메인 스레드로 알립니다.
            fun received(index: Int, bytes: Long) = synchronized(lock) {
                got[index] = bytes
                val percent = (got.sum() * 100 / total).toInt().coerceIn(0, 100)
                if (percent != shown) {
                    shown = percent
                    main.post { onProgress(percent) }
                }
            }

            val gate = Semaphore(PARALLEL)
            coroutineScope {
                missing.map { i ->
                    async {
                        gate.withPermit {
                            try {
                                StorageApi.download(context, files[i].path, locals[i]) { received(i, it) }
                            } catch (e: StorageApi.Refused) {
                                throw e
                            } catch (e: IOException) {
                                // 잠깐 끊긴 것일 수 있으니 한 번만 더 해 봅니다.
                                StorageApi.download(context, files[i].path, locals[i]) { received(i, it) }
                            }
                        }
                    }
                }.awaitAll()
            }
            Log.i(TAG, "download ${missing.size} files, ${total / 1024}KB in ${System.currentTimeMillis() - started}ms")
        }

        withContext(Dispatchers.IO) {
            noteDir(context, noteId).setLastModified(System.currentTimeMillis())
            prune(context)
        }
        return locals
    }

    /**
     * 방금 올린 파일을 받은 파일 자리에도 둡니다. 올린 기기에서 같은 파일을 다시 내려받지 않게 하려는 것입니다.
     * 임시 파일([temp])이 있으면 옮기고, 없으면 [open] 으로 다시 읽어 복사합니다.
     * 실패해도 그냥 넘어갑니다 — 필요할 때 받으면 됩니다.
     */
    fun seed(context: Context, noteId: String, index: Int, file: NoteFile, temp: File?, open: () -> InputStream?) {
        if (file.size > SEED_MAX) return
        val local = localFile(context, noteId, index, file)
        runCatching {
            local.parentFile?.mkdirs()
            if (temp == null || !temp.renameTo(local)) {
                (temp?.inputStream() ?: open())?.use { src -> local.outputStream().use { src.copyTo(it) } }
            }
            noteDir(context, noteId).setLastModified(System.currentTimeMillis())
        }
        // 크기가 맞지 않는 사본은 "받아 둔 파일" 로 쓰이지 않지만, 자리만 차지하므로 치웁니다.
        if (!isCached(local, file)) local.delete()
    }

    /**
     * 위젯에 고정된 글의 파일을 미리 받아 둡니다. 그러면 위젯을 눌렀을 때 기다리지 않고 바로 복사됩니다.
     * 너무 크면(데이터 요금이 드는 망에서는 더 작게) 받지 않고, 실패해도 조용히 넘어갑니다.
     */
    suspend fun prefetch(context: Context, state: WidgetState) {
        if (state.kind != WidgetState.Kind.OK || state.files.isEmpty() || state.stale) return
        if (cached(context, state.noteId, state.files) != null) return
        val metered = runCatching {
            (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered
        }.getOrDefault(true)
        if (state.files.sumOf { it.size } > (if (metered) PREFETCH_MAX_METERED else PREFETCH_MAX)) return
        runCatching { download(context, state.noteId, state.files) }
            .onFailure { if (it is CancellationException) throw it }
    }

    /** 최근에 쓴 [KEEP_RECEIVED] 개 글 폴더만 남깁니다. */
    private fun prune(context: Context) {
        val dirs = receivedRoot(context).listFiles()?.filter { it.isDirectory } ?: return
        dirs.sortedByDescending { it.lastModified() }
            .drop(KEEP_RECEIVED)
            .forEach { it.deleteRecursively() }
    }

    /** 지운 글의 받아 둔 파일도 함께 치웁니다. */
    fun forget(context: Context, noteId: String) {
        runCatching { noteDir(context, noteId).deleteRecursively() }
    }

    /* ---------- 클립보드 · 공유 ---------- */

    fun contentUris(context: Context, locals: List<File>): List<Uri> =
        locals.map { FileProvider.getUriForFile(context, authority(context), it) }

    /**
     * content:// 주소들로 클립을 만듭니다. 첫 항목은 newUri, 나머지는 addItem 으로 붙여
     * 설명(ClipDescription)에 모든 파일의 MIME 종류가 들어가게 합니다.
     * 클립보드가 붙여넣는 앱에 읽기 권한을 넘겨 줍니다(provider 의 grantUriPermissions).
     */
    fun clipOf(context: Context, label: String, uris: List<Uri>): ClipData {
        val resolver = context.contentResolver
        val clip = ClipData.newUri(resolver, label, uris.first())
        for (uri in uris.drop(1)) clip.addItem(resolver, ClipData.Item(uri))
        return clip
    }

    /**
     * 복사할 클립. 글자 파일 하나면 그 내용을 글자로 넣고(대부분의 앱은 content:// 주소를 붙여넣지 못함),
     * 그 밖에는 [clipOf] 처럼 파일 주소를 넣습니다.
     */
    suspend fun copyClip(context: Context, label: String, files: List<NoteFile>, locals: List<File>): ClipData {
        val text = if (files.size == 1 && files[0].isText) readText(locals[0]) else null
        return text?.let { ClipData.newPlainText(label, it) }
            ?: clipOf(context, label, contentUris(context, locals))
    }

    /**
     * 글자 파일을 읽어 문자열로. 너무 크거나 글자가 아니면(NUL 이 섞임) null.
     * BOM 을 보고, 없으면 UTF-8 로 읽어 보고 깨지면 Windows 메모장의 ANSI(CP949)로 읽습니다.
     */
    private suspend fun readText(local: File): String? = withContext(Dispatchers.IO) {
        if (!local.isFile || local.length() > TEXT_COPY_MAX) return@withContext null
        val bytes = runCatching { local.readBytes() }.getOrNull() ?: return@withContext null
        fun startsWith(vararg b: Int) = bytes.size >= b.size && b.indices.all { bytes[it] == b[it].toByte() }
        val text = when {
            startsWith(0xEF, 0xBB, 0xBF) -> String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            startsWith(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            startsWith(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> decodeStrict(bytes, Charsets.UTF_8)
                ?: legacyKorean()?.let { decodeStrict(bytes, it) }
                ?: return@withContext null
        }
        text.takeUnless { it.isEmpty() || '\u0000' in it }
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String? = runCatching {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    private fun legacyKorean(): Charset? =
        listOf("x-windows-949", "MS949", "EUC-KR").firstNotNullOfOrNull { runCatching { Charset.forName(it) }.getOrNull() }

    /** 공유 시트에 넘길 인텐트. 하나면 SEND, 여럿이면 SEND_MULTIPLE. */
    fun shareIntent(context: Context, label: String, files: List<NoteFile>, uris: List<Uri>): Intent {
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = files.first().type
                putExtra(Intent.EXTRA_STREAM, uris.first())
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = commonType(files)
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
        }
        // 받는 앱이 읽을 수 있도록 ClipData 에도 넣고 읽기 권한을 붙입니다.
        intent.clipData = clipOf(context, label, uris)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return intent
    }

    /** 모두 같은 종류면 그 종류, 같은 계열(image/…)이면 `image/*`, 아니면 `*/*`. */
    private fun commonType(files: List<NoteFile>): String {
        val types = files.map { it.type }.distinct()
        if (types.size == 1) return types.first()
        val families = types.map { it.substringBefore('/') }.distinct()
        return if (families.size == 1) families.first() + "/*" else "*/*"
    }
}
