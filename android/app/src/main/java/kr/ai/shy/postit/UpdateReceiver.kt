package kr.ai.shy.postit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import android.widget.Toast
import androidx.core.content.IntentCompat

/**
 * 업데이트 설치([Update.install])의 결과를 받습니다.
 *
 * 시스템이 사용자 확인을 요구하면 그 확인 화면을 띄우고, 실패하면 이유를 알려 줍니다.
 * 성공하면 앱이 새 버전으로 바뀌면서 꺼지므로 따로 할 일이 없습니다(위젯은 시스템이 다시 그립니다).
 */
class UpdateReceiver : BroadcastReceiver() {

    companion object {
        const val EXTRA_SILENT_ONLY = "silentOnly"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Update.ACTION_INSTALL_STATUS) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val silentOnly = intent.getBooleanExtra(EXTRA_SILENT_ONLY, false)
        Log.i(NoteFiles.TAG, "install status $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")

        when (status) {
            PackageInstaller.STATUS_SUCCESS -> Unit

            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (silentOnly || confirm == null) {
                    // 백그라운드에서는 화면을 띄울 수 없습니다. 그만두고, 앱을 열었을 때 다시 진행합니다.
                    runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
                } else {
                    runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
            }

            // 사용자가 설치를 취소한 경우 — 알릴 것이 없습니다.
            PackageInstaller.STATUS_FAILURE_ABORTED -> Unit

            else -> if (!silentOnly) {
                Toast.makeText(context, R.string.update_failed, Toast.LENGTH_LONG).show()
            }
        }
    }
}
