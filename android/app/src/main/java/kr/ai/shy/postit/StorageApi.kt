package kr.ai.shy.postit

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Cloud Storage 에 파일을 요청 한 번으로 올리고 받습니다(REST). Windows 위젯(desktop/src/storage.js)과 같은 주소입니다.
 *
 * Storage SDK 를 쓰지 않는 이유 — 직접 재 보니 SDK 는 파일 하나를 주고받을 때마다 준비에만 1~3초가 들고,
 * 올리기는 256KB 조각부터 시작하는 "이어 올리기" 라 몇 MB 짜리 사진 한 장에도 요청이 예닐곱 번 오갑니다.
 * 권한은 SDK 와 똑같이 로그인한 사람의 ID 토큰으로 storage.rules 가 판단합니다.
 */
object StorageApi {

    private const val BASE = "https://firebasestorage.googleapis.com/v0/b"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000

    /** Storage 가 요청을 거절했습니다(권한·크기 등). 다시 해 봐야 소용없는 실패입니다. */
    class Refused(val status: Int, message: String) : IOException(message)

    private suspend fun token(context: Context): String =
        Repo.auth.currentUser?.getIdToken(false)?.await()?.token
            ?: throw IOException(context.getString(R.string.need_signin))

    private fun encode(path: String) = URLEncoder.encode(path, "UTF-8").replace("+", "%20")

    private fun open(url: String, token: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Firebase $token")
        }

    private fun HttpURLConnection.refusedOrNull(context: Context, what: Int): Refused? {
        val status = responseCode
        if (status in 200..299) return null
        val detail = runCatching { errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull()
        Log.w(NoteFiles.TAG, "storage refused $status $detail")
        return Refused(status, if (status == 403) context.getString(R.string.files_denied) else context.getString(what, status))
    }

    /**
     * [length] 바이트를 [path] 에 올리고 서버가 받은 크기를 돌려줍니다.
     * [onSent] 는 지금까지 보낸 바이트 수로, 보내는 스레드에서 불립니다.
     */
    suspend fun upload(
        context: Context,
        path: String,
        type: String,
        length: Long,
        onSent: (Long) -> Unit,
        source: () -> InputStream
    ): Long {
        val token = token(context)
        val bucket = NoteFiles.storage.reference.bucket
        return withContext(Dispatchers.IO) {
            val conn = open("$BASE/$bucket/o?uploadType=media&name=${encode(path)}", token)
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", type)
                conn.setFixedLengthStreamingMode(length)

                source().use { src ->
                    conn.outputStream.use { dst ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            ensureActive()
                            val n = src.read(buffer)
                            if (n < 0) break
                            dst.write(buffer, 0, n)
                            total += n
                            onSent(total)
                        }
                    }
                }

                conn.refusedOrNull(context, R.string.files_upload_failed)?.let { throw it }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                runCatching { JSONObject(body).getString("size").toLong() }.getOrDefault(length)
            } catch (t: Throwable) {
                // 잘 끝난 연결은 끊지 않고 둡니다 — 다음 파일이 같은 연결을 다시 써서 TLS 를 새로 맺지 않습니다.
                conn.disconnect()
                throw t
            }
        }
    }

    /**
     * [path] 의 파일을 [target] 에 받습니다. 받다 끊겨도 반쪽짜리가 남지 않게 `.part` 로 받은 뒤 이름을 바꿉니다.
     * [onReceived] 는 지금까지 받은 바이트 수로, 받는 스레드에서 불립니다.
     */
    suspend fun download(context: Context, path: String, target: File, onReceived: (Long) -> Unit) {
        val token = token(context)
        val bucket = NoteFiles.storage.reference.bucket
        withContext(Dispatchers.IO) {
            target.parentFile?.mkdirs()
            val partial = File(target.parentFile, target.name + ".part")
            val conn = open("$BASE/$bucket/o/${encode(path)}?alt=media", token)
            try {
                conn.refusedOrNull(context, R.string.files_download_failed_status)?.let { throw it }
                conn.inputStream.use { src ->
                    partial.outputStream().use { dst ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            ensureActive()
                            val n = src.read(buffer)
                            if (n < 0) break
                            dst.write(buffer, 0, n)
                            total += n
                            onReceived(total)
                        }
                    }
                }
                target.delete()
                if (!partial.renameTo(target)) throw IOException("파일을 저장하지 못했습니다.")
            } catch (t: Throwable) {
                conn.disconnect()
                throw t
            } finally {
                partial.delete()
            }
        }
    }
}
