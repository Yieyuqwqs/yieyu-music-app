package com.yieyu.music

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 崩溃全屏页：把堆栈显示出来，方便截图反馈；渲染失败则退化为原生视图 */
class CrashActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val trace = intent.getStringExtra(EXTRA_TRACE) ?: "无堆栈"

        val rendered = runCatching {
            setContent {
                MaterialTheme {
                    Surface(Modifier.fillMaxSize()) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(16.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text("应用崩溃了", style = MaterialTheme.typography.headlineSmall)
                            Text(
                                text = "截图发我，或去 Android/data/com.yieyu.musicplayer/files/crash/ 取 txt",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                text = trace,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(onClick = { finish() }) { Text("关闭") }
                        }
                    }
                }
            }
        }

        if (rendered.isFailure) {
            showFallback(trace, rendered.exceptionOrNull())
        }
    }

    /** Compose 都渲染不出来时的最终兜底 */
    private fun showFallback(trace: String, error: Throwable?) {
        runCatching {
            val tv = android.widget.TextView(this).apply {
                text = "应用崩溃（兜底视图）\n\n$trace\n\n渲染失败：${error?.message}"
                textSize = 10f
                setPadding(32, 96, 32, 32)
            }
            setContentView(android.widget.ScrollView(this).apply { addView(tv) })
        }
    }

    companion object {
        const val EXTRA_TRACE = "trace"
    }
}
