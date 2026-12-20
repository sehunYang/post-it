package kr.ai.shy.postit

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.text.format.DateUtils
import android.view.View
import android.widget.RemoteViews
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 가로로 넓은 기본 위젯(4x2).
 *
 * 2x2 정사각 위젯은 [PostItWidgetSmall] 이며, 동작은 이 클래스를 그대로 물려받고
 * 레이아웃만 다릅니다. 위젯 선택 화면에는 두 가지가 따로 보입니다.
 */
open class PostItWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_REFRESH = "kr.ai.shy.postit.ACTION_REFRESH"
        private const val SYNC_WORK = "postit.widget.sync"

        /** 위젯 미리보기 긴 변(px). RemoteViews 는 비트맵을 통째로 넘기므로 작게 보냅니다. */
        private const val THUMB_PX = 160

        /** 같은 미리보기를 그릴 때마다 base64 를 다시 풀지 않도록 마지막 하나만 들고 있습니다. */
        private var thumbCache: Pair<String, Bitmap>? = null

        private fun thumbBitmap(thumb: String?): Bitmap? {
            if (thumb.isNullOrEmpty()) return null
            thumbCache?.let { (key, bitmap) -> if (key == thumb) return bitmap }
            val bitmap = NoteFiles.decodeThumb(thumb, THUMB_PX) ?: return null
            thumbCache = thumb to bitmap
            return bitmap
        }

        /** 화면에 올라올 수 있는 모든 위젯 종류와 각자의 레이아웃. */
        private val PROVIDERS: List<Pair<Class<out PostItWidget>, Int>> = listOf(
            PostItWidget::class.java to R.layout.widget_postit,
            PostItWidgetSmall::class.java to R.layout.widget_postit_small
        )

        /**
         * 캐시에 있는 값으로 모든 크기의 위젯을 다시 그립니다.
         * [syncing] 이면 새로 고침을 눌렀다는 것을 바로 알 수 있게 아랫줄에 "동기화 중…" 을 보여 줍니다.
         */
        fun renderAll(context: Context, syncing: Boolean = false) {
            val manager = AppWidgetManager.getInstance(context)
            val state = Repo.readCache(context)

            for ((provider, layout) in PROVIDERS) {
                val ids = manager.getAppWidgetIds(ComponentName(context, provider))
                if (ids.isEmpty()) continue
                val views = buildViews(context, layout, state, syncing)
                for (id in ids) manager.updateAppWidget(id, views)
            }
        }

        private fun buildViews(context: Context, layout: Int, state: WidgetState, syncing: Boolean): RemoteViews {
            val views = RemoteViews(context.packageName, layout)
            views.setViewVisibility(R.id.widget_thumb, View.GONE)

            when (state.kind) {
                WidgetState.Kind.SIGNED_OUT -> {
                    views.setTextViewText(R.id.widget_text, context.getString(R.string.widget_signin))
                    views.setTextViewText(R.id.widget_footer, "")
                }
                WidgetState.Kind.NOTHING_PINNED -> {
                    views.setTextViewText(R.id.widget_text, context.getString(R.string.widget_empty))
                    views.setTextViewText(R.id.widget_footer, "")
                }
                WidgetState.Kind.OK -> {
                    // 사진·파일 글은 이름 요약을, 첫 이미지가 있으면 미리보기도 함께 보여 줍니다.
                    val text = if (state.files.isNotEmpty()) NoteFiles.summary(context, state.files) else state.text
                    views.setTextViewText(R.id.widget_text, text)
                    // 좁은 위젯은 동기화 시각만, 넓은 위젯은 "눌러서 복사" 안내까지 보여 줍니다.
                    val time = syncedLabel(state.syncedAt)
                    val footer = if (layout == R.layout.widget_postit && time.isNotEmpty()) {
                        context.getString(R.string.widget_footer, time)
                    } else time
                    views.setTextViewText(R.id.widget_footer, footer)
                    thumbBitmap(state.thumb)?.let {
                        views.setImageViewBitmap(R.id.widget_thumb, it)
                        views.setViewVisibility(R.id.widget_thumb, View.VISIBLE)
                    }
                }
            }

            if (syncing) views.setTextViewText(R.id.widget_footer, context.getString(R.string.widget_syncing))

            // 본문을 누르면 → 최신 내용을 받아 클립보드로 복사. 로그인 전이면 복사할 것이 없으니 앱을 엽니다.
            val body = if (state.kind == WidgetState.Kind.SIGNED_OUT) openAppIntent(context)
            else activityIntent(context, ClipActivity.ACTION_COPY, 1)
            views.setOnClickPendingIntent(R.id.widget_body, body)
            // 클립보드 아이콘을 누르면 → 지금 클립보드 내용을 새 글로 저장 (폰 → 데스크톱)
            views.setOnClickPendingIntent(
                R.id.widget_save_clip,
                activityIntent(context, ClipActivity.ACTION_SAVE_CLIPBOARD, 2)
            )
            views.setOnClickPendingIntent(R.id.widget_refresh, refreshIntent(context))
            // 열기 → Post-it 앱
            views.setOnClickPendingIntent(R.id.widget_open, openAppIntent(context))

            return views
        }

        private fun activityIntent(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, ClipActivity::class.java).apply {
                this.action = action
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            return PendingIntent.getActivity(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun openAppIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return PendingIntent.getActivity(
                context, 4, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun refreshIntent(context: Context): PendingIntent {
            val intent = Intent(context, PostItWidget::class.java).setAction(ACTION_REFRESH)
            return PendingIntent.getBroadcast(
                context, 3, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        /**
         * 마지막으로 서버와 맞춘 시각. 위젯은 매분 다시 그려지지 않으므로 "3분 전" 같은 말은
         * 금세 틀린 말이 됩니다. 그래서 시각 그대로 적습니다. (오늘이 아니면 날짜도 함께)
         */
        private fun syncedLabel(syncedAt: Long): String {
            if (syncedAt <= 0L) return ""
            val sameDay = DateUtils.isToday(syncedAt)
            val pattern = if (sameDay) "a h:mm" else "M/d a h:mm"
            return SimpleDateFormat(pattern, Locale.KOREA).format(Date(syncedAt)) + " 동기화"
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        // 먼저 캐시로 즉시 그리고, 최신 내용은 백그라운드에서 받아 옵니다.
        renderAll(context)
        WidgetSyncWorker.runOnce(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            renderAll(context, syncing = true)
            WidgetSyncWorker.runOnce(context)
        }
    }

    override fun onEnabled(context: Context) {
        // 화면을 보고 있지 않아도 주기적으로 내용을 맞춰 둡니다. (WorkManager 최소 주기 15분)
        val request = PeriodicWorkRequestBuilder<WidgetSyncWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            SYNC_WORK, ExistingPeriodicWorkPolicy.KEEP, request
        )
    }

    override fun onDisabled(context: Context) {
        // 두 종류 모두 사라졌을 때만 주기 작업을 멈춥니다.
        val manager = AppWidgetManager.getInstance(context)
        val stillPlaced = PROVIDERS.any { (provider, _) ->
            manager.getAppWidgetIds(ComponentName(context, provider)).isNotEmpty()
        }
        if (!stillPlaced) WorkManager.getInstance(context).cancelUniqueWork(SYNC_WORK)
    }
}
