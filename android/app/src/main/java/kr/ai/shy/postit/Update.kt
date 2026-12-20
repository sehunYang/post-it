package kr.ai.shy.postit

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * GitHub Releases 에 올라온 최신 APK 버전을 확인하고, 새 버전이면 받아서 설치합니다.
 *
 * 앱스토어를 거치지 않고 APK 를 직접 받아 설치하는 방식이라, 업데이트도 앱이 스스로 챙깁니다.
 * - 앱을 열었을 때 새 버전이 있으면 받아서 설치 화면을 띄웁니다([download] → [install]).
 * - Android 12 이상에서는 한 번 이렇게 설치한 뒤로는 시스템이 묻지 않고 설치해 주므로,
 *   위젯 동기화 때 백그라운드에서도 조용히 올립니다([installSilently]).
 * 네트워크가 없으면 마지막으로 확인해 둔 값을 그대로 씁니다. 실패해도 절대 앱을 멈추지 않습니다.
 */
object Update {

    /** 새 APK 를 내려받는 주소. 릴리스마다 같은 파일 이름을 씁니다. */
    const val DOWNLOAD_URL = "https://github.com/sehunYang/post-it/releases/latest/download/post-it.apk"

    private const val API = "https://api.github.com/repos/sehunYang/post-it/releases/latest"
    private const val PREFS = "postit.update"
    private const val KEY_CHECKED_AT = "checkedAt"
    private const val KEY_LATEST = "latest"

    /** 같은 하루에 몇 번씩 물어보지 않도록 12시간에 한 번만 확인합니다. */
    private const val INTERVAL_MS = 12L * 60L * 60L * 1000L

    private const val TIMEOUT_MS = 8_000
    private const val DOWNLOAD_TIMEOUT_MS = 30_000

    /** 설치 결과를 [UpdateReceiver] 로 돌려받을 때 쓰는 액션 */
    const val ACTION_INSTALL_STATUS = "kr.ai.shy.postit.INSTALL_STATUS"

    /**
     * 지금 버전보다 새 버전이 있으면 그 버전 이름을, 없으면 null 을 돌려줍니다.
     * 확인한 지 12시간이 지나지 않았으면 저장해 둔 값으로만 판단합니다.
     */
    suspend fun newerVersion(context: Context): String? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val due = now - prefs.getLong(KEY_CHECKED_AT, 0L) >= INTERVAL_MS

        if (due) {
            val fetched = fetchLatest()
            if (fetched != null) {
                prefs.edit()
                    .putString(KEY_LATEST, fetched)
                    .putLong(KEY_CHECKED_AT, now)
                    .apply()
            }
        }

        val latest = prefs.getString(KEY_LATEST, null) ?: return null
        return if (isNewer(latest, BuildConfig.VERSION_NAME)) latest else null
    }

    /** tag_name 을 읽어 앞의 v 를 떼고 돌려줍니다. 실패하면 null. */
    private suspend fun fetchLatest(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val connection = (URL(API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
            }
            val body = try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
                connection.inputStream.bufferedReader().use { it.readText() }
            } finally {
                connection.disconnect()
            }
            JSONObject(body).optString("tag_name")
                .removePrefix("v")
                .trim()
                .takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /** "1.10" 이 "1.9" 보다 새 버전이 되도록 점으로 나눠 숫자로 견줍니다. */
    private fun isNewer(latest: String, current: String): Boolean {
        val a = parts(latest)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val left = a.getOrElse(i) { 0 }
            val right = b.getOrElse(i) { 0 }
            if (left != right) return left > right
        }
        return false
    }

    private fun parts(version: String): List<Int> =
        version.split(".").map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }

    /* ---------- 받아서 설치하기 ---------- */

    /**
     * 최신 APK 를 cacheDir/update/post-it.apk 로 받습니다. [onProgress] 는 받은 비율(0~100, 모르면 -1)로
     * 받는 스레드에서 불립니다.
     */
    suspend fun download(context: Context, onProgress: (Int) -> Unit = {}): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        val target = File(dir, "post-it.apk")
        val partial = File(dir, "post-it.apk.part")
        // GitHub 은 내려받기 주소를 다른 호스트로 넘깁니다. 같은 https 라 HttpURLConnection 이 따라갑니다.
        val connection = (URL(DOWNLOAD_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = DOWNLOAD_TIMEOUT_MS
            readTimeout = DOWNLOAD_TIMEOUT_MS
            instanceFollowRedirects = true
        }
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("업데이트를 받지 못했습니다. (오류 ${connection.responseCode})")
            }
            val length = connection.contentLengthLong
            connection.inputStream.use { src ->
                partial.outputStream().use { dst ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    var shown = -2
                    while (true) {
                        ensureActive()
                        val n = src.read(buffer)
                        if (n < 0) break
                        dst.write(buffer, 0, n)
                        total += n
                        val percent = if (length > 0) (total * 100 / length).toInt() else -1
                        if (percent != shown) {
                            shown = percent
                            onProgress(percent)
                        }
                    }
                }
            }
            target.delete()
            if (!partial.renameTo(target)) throw IOException("업데이트 파일을 저장하지 못했습니다.")
            target
        } finally {
            connection.disconnect()
            partial.delete()
        }
    }

    /**
     * 받은 APK 를 시스템 설치 프로그램에 넘깁니다. 결과는 [UpdateReceiver] 로 옵니다.
     * 사용자 확인이 필요하면 거기서 확인 화면을 띄웁니다. 서명이 다른 APK 는 시스템이 거절합니다.
     *
     * [silentOnly] 면 "묻지 않고 설치" 를 요청하고, 시스템이 그래도 묻겠다고 하면 그만둡니다(백그라운드용).
     */
    suspend fun install(context: Context, apk: File, silentOnly: Boolean = false) = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // 스스로를 업데이트하는 경우, 한 번 설치를 허락받은 뒤로는 시스템이 다시 묻지 않습니다.
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("post-it.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(context, UpdateReceiver::class.java)
                    .setAction(ACTION_INSTALL_STATUS)
                    .putExtra(UpdateReceiver.EXTRA_SILENT_ONLY, silentOnly)
                // 시스템이 결과(extra)를 채워 넣어야 하므로 MUTABLE 이어야 합니다.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                session.commit(PendingIntent.getBroadcast(context, sessionId, intent, flags).intentSender)
            }
        } catch (t: Throwable) {
            runCatching { installer.abandonSession(sessionId) }
            throw t
        }
    }

    /** 이 앱이 전에 스스로 설치(업데이트)한 적이 있어, 시스템이 묻지 않고 설치해 줄 수 있는 상태인지. */
    private fun canInstallSilently(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val pm = context.packageManager
        if (!pm.canRequestPackageInstalls()) return false
        return runCatching {
            pm.getInstallSourceInfo(context.packageName).installingPackageName == context.packageName
        }.getOrDefault(false)
    }

    /**
     * 백그라운드에서 조용히 업데이트합니다(위젯 동기화 때 불림). 조건이 안 되면 아무것도 하지 않고,
     * 그때는 앱을 열었을 때 화면에서 진행합니다. 하루에 한 번만 시도합니다.
     */
    suspend fun installSilently(context: Context) {
        if (!canInstallSilently(context)) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_SILENT_AT, 0L) < SILENT_INTERVAL_MS) return
        val latest = runCatching { newerVersion(context) }.getOrNull() ?: return
        prefs.edit().putLong(KEY_SILENT_AT, now).apply()
        Log.i(NoteFiles.TAG, "updating silently to $latest")
        runCatching { install(context, download(context), silentOnly = true) }
            .onFailure { Log.w(NoteFiles.TAG, "silent update failed: $it") }
    }

    private const val KEY_SILENT_AT = "silentAt"
    private const val SILENT_INTERVAL_MS = 24L * 60L * 60L * 1000L
}
