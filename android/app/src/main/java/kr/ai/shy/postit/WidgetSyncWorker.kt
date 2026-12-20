package kr.ai.shy.postit

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.WorkManager

/** 서버에서 고정된 글을 받아 캐시에 넣고 위젯을 다시 그립니다. */
class WidgetSyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return try {
            val state = Repo.syncWidgetState(applicationContext)
            PostItWidget.renderAll(applicationContext)
            // 사진·파일 글이면 미리 받아 둡니다. 위젯을 눌렀을 때 기다리지 않게 하려는 것입니다.
            NoteFiles.prefetch(applicationContext, state)
            // 새 버전이 나와 있고 조용히 설치할 수 있는 상태면 여기서 올립니다(하루 한 번).
            Update.installSilently(applicationContext)
            Result.success()
        } catch (t: Throwable) {
            PostItWidget.renderAll(applicationContext)
            Result.retry()
        }
    }

    companion object {
        private const val ONCE = "postit.widget.sync.once"

        /** 한 번 맞춥니다. 위젯 종류마다 따로 불려도 겹쳐 돌지 않게 이름 하나로 묶습니다. */
        fun runOnce(context: Context) {
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                ONCE, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<WidgetSyncWorker>().build()
            )
        }
    }
}
