package kr.ai.shy.postit

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 위젯 탭과 "공유 → Post-it" 을 처리하는 투명 화면의 공통 부분.
 *
 * 이 화면이 떠 있는 동안에는 아래 화면을 누를 수 없으므로, 일이 조금이라도 걸리면
 * 무엇을 하는 중인지 화면 아래에 보여 줍니다([status]). 금방 끝나면 아무것도 보이지 않습니다.
 */
abstract class OverlayActivity : ComponentActivity() {

    private companion object {
        /** 이보다 빨리 끝나는 일에는 진행 표시를 띄우지 않습니다(깜빡임 방지). */
        const val SHOW_AFTER_MS = 300L
    }

    private var showJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.overlay_status)
    }

    /** 진행 표시의 글을 바꿉니다. 처음 부른 뒤 [SHOW_AFTER_MS] 가 지나도록 안 끝났으면 그때 나타납니다. */
    protected fun status(text: CharSequence) {
        findViewById<TextView>(R.id.overlay_text).text = text
        val chip = findViewById<View>(R.id.overlay_chip)
        if (chip.visibility == View.VISIBLE || showJob != null) return
        showJob = lifecycleScope.launch {
            delay(SHOW_AFTER_MS)
            chip.visibility = View.VISIBLE
        }
    }

    /** 바깥(빈 곳)을 누르면 하던 일을 그만두고 닫습니다. 기다리다 마음이 바뀐 경우를 위한 것입니다. */
    protected fun cancelOnTouchOutside() {
        findViewById<View>(R.id.overlay_root).setOnClickListener { finish() }
    }
}
