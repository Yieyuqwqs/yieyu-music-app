package com.yieyu.music

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.ui.tr
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val announcementChecked = AtomicBoolean(false)

private data class Announcement(val id: String, val title: String, val body: String)

/** 公告云端化：公告放北京云服务，换公告只改服务器文件不用出包。
 * 每进程查一次，新公告弹窗一次（按 id 记已读），无公告/失败安静。 */
@Composable
fun AnnouncementPrompt() {
    val context = LocalContext.current
    var announcement by remember { mutableStateOf<Announcement?>(null) }
    LaunchedEffect(Unit) {
        announcementChecked.compareAndSet(false, true).takeIf { it }
            ?: return@LaunchedEffect
        announcement = withContext(Dispatchers.IO) { fetchAnnouncement(context) }
    }
    val current = announcement ?: return
    AlertDialog(
        onDismissRequest = { announcement = null },
        title = { Text(current.title) },
        text = { Text(current.body) },
        confirmButton = {
            TextButton(onClick = { announcement = null }) {
                Text(tr("知道了", "Got it"))
            }
        },
    )
}

private fun fetchAnnouncement(context: Context): Announcement? = runCatching {
    val prefs = context.getSharedPreferences("announcement", Context.MODE_PRIVATE)
    val connection = URL(
        UpdateChecker.cloudBaseUrl(SensitiveStrings.publicGatewayBase) +
            SensitiveStrings.cloudAnnouncementPath,
    )
        .openConnection() as HttpURLConnection
    connection.connectTimeout = 5_000
    connection.readTimeout = 5_000
    val text = connection.inputStream.bufferedReader().use { it.readText() }
    val json = JSONObject(text)
    val parsed = Announcement(
        id = json.optString("id"),
        title = json.optString("title"),
        body = json.optString("body"),
    )
    parsed.takeIf { it.id.isNotBlank() && it.body.isNotBlank() }
        ?.takeIf { it.id != prefs.getString("seen_id", null) }
        ?.also { prefs.edit().putString("seen_id", it.id).apply() }
}.getOrNull()
