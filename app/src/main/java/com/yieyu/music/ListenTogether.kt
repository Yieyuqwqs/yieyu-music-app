package com.yieyu.music

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.network.source.SourceProtocol
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 一起听歌同步的纯计算：进度按服务器时钟推，偏差够大才对齐。 */
object ListenSync {
    fun positionAt(positionMs: Long, playing: Boolean, serverMs: Long, nowMs: Long, offsetMs: Long): Long =
        positionMs + listOf(0L, nowMs + offsetMs - serverMs).max() * playing.compareTo(false)

    fun shouldSeek(localMs: Long, targetMs: Long): Boolean =
        kotlin.math.abs(localMs - targetMs) > 1500L

    fun baseUrl(gatewayBase: String): String =
        gatewayBase.removeSuffix(":18083").removeSuffix(":8080") + ":18081"
}

data class ListenTrack(
    val source: String,
    val id: String,
    val title: String,
    val artist: String,
    val durationSec: Long,
) {
    fun toSong(): Song = Song(
        id = id,
        title = title,
        artist = artist,
        durationMs = durationSec * 1000L,
        source = MusicPlatform.entries.firstOrNull {
            SourceProtocol.ownPlatformOf(it) == source
        } ?: MusicPlatform.NETEASE,
    )
}

data class ListenRoomState(
    val roomCode: String = "",
    val peerId: String = "",
    val token: String = "",
    val queue: List<ListenTrack> = emptyList(),
    val index: Int = -1,
    val playing: Boolean = false,
    val peers: List<String> = emptyList(),
    val message: String = "建个房间，把房间码发给朋友",
    val busy: Boolean = false,
)

@HiltViewModel
class ListenTogetherViewModel @Inject constructor(
    private val player: MusicPlayer,
) : ViewModel() {
    private val _state = MutableStateFlow(ListenRoomState())
    val state: StateFlow<ListenRoomState> = _state.asStateFlow()
    private val base: String get() = ListenSync.baseUrl(SensitiveStrings.publicGatewayBase)
    private var streamJob: Job? = null
    private var clockOffsetMs: Long = 0L
    private var lastSeq: Long = -1L
    private var appliedKey: String = ""

    fun createRoom(name: String) = enterRoom("/api/v1/rooms", name)

    fun joinRoom(code: String, name: String) {
        code.trim().takeUnless(String::isBlank)
            ?: return message("先填房间码再加入")
        enterRoom("/api/v1/rooms/${code.trim().uppercase()}/join", name)
    }

    private fun enterRoom(path: String, name: String) {
        _state.update { it.copy(busy = true, message = "连接中") }
        viewModelScope.launch {
            runCatching {
                runCatching { syncClock() }
                val body = JSONObject().put("name", name.trim().takeUnless(String::isBlank) ?: "夜雨")
                val json = post(path, body, auth = false)
                val room = ListenRoomState(
                    roomCode = json.optString("roomCode"),
                    peerId = json.optString("peerId"),
                    token = json.optString("token"),
                    message = "房间已连上，两个人都能控制",
                )
                _state.value = room
                applyState(json.optJSONObject("state") ?: JSONObject())
                startStream()
            }.onFailure { error ->
                _state.update { it.copy(busy = false, message = humanError(error)) }
            }
        }
    }

    fun addCurrent() {
        val song = player.state.value.currentSong ?: return message("先播一首歌再加进房间")
        val track = JSONObject()
            .put("source", SourceProtocol.ownPlatformOf(song.source))
            .put("id", song.id)
            .put("title", song.title)
            .put("artist", song.artist)
            .put("duration", song.durationMs / 1000L)
        send(JSONObject().put("type", "add").put("track", track))
    }

    fun toggle() {
        val playing = player.state.value.playWhenReady
        send(
            JSONObject()
                .put("type", listOf("play", "pause")[playing.compareTo(false)])
                .put("positionMs", player.positionMs.value),
        )
    }

    fun next() = send(JSONObject().put("type", "next"))
    fun previous() = send(JSONObject().put("type", "prev"))
    fun select(index: Int) = send(JSONObject().put("type", "select").put("index", index))
    fun remove(index: Int) = send(JSONObject().put("type", "remove").put("index", index))
    fun seekBy(deltaMs: Long) = send(
        JSONObject().put("type", "seek")
            .put("positionMs", (player.positionMs.value + deltaMs).coerceAtLeast(0L)),
    )

    fun leave() {
        // 先通知服务端再断流，对方名单立刻更新不靠超时
        send(JSONObject().put("type", "leave"))
        streamJob?.cancel()
        player.pause()
        _state.value = ListenRoomState(message = "已离开房间")
        lastSeq = -1L
        appliedKey = ""
    }

    private fun message(text: String) = _state.update { it.copy(message = text) }

    private fun send(event: JSONObject) {
        val room = _state.value
        room.roomCode.takeUnless(String::isBlank) ?: return message("先建房或加入房间")
        viewModelScope.launch {
            runCatching {
                applyState(post("/api/v1/rooms/${room.roomCode}/events", event, auth = true))
            }.onFailure { error -> message(humanError(error)) }
        }
    }

    private fun startStream() {
        streamJob?.cancel()
        val room = _state.value
        streamJob = viewModelScope.launch(Dispatchers.IO) {
            var attempt = 0
            while (currentCoroutineContext().isActive) {
                runCatching {
                    val query = "?peerId=${encode(room.peerId)}&token=${encode(room.token)}"
                    val conn = open("$base/api/v1/rooms/${room.roomCode}/stream$query")
                    conn.readTimeout = 0
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).useLines { lines ->
                        lines.filter { it.startsWith("data:") }
                            .map { it.removePrefix("data:").trim() }
                            .filter(String::isNotBlank)
                            .forEach { line ->
                                attempt = 0
                                val frame = JSONObject(line)
                                applyState(frame.optJSONObject("state") ?: frame)
                            }
                    }
                }.onFailure { error ->
                    (error as? CancellationException)?.let { throw it }
                }
                currentCoroutineContext().isActive.takeIf { it }?.let {
                    message("连接断了，正在重连")
                    delay(minOf(30_000L, 1_000L shl minOf(attempt, 5)))
                    attempt += 1
                }
            }
        }
    }

    private fun applyState(json: JSONObject) {
        val seq = json.optLong("seq", -1L)
        seq.takeUnless { it in 0..lastSeq } ?: return
        lastSeq = seq
        val queueJson = json.optJSONArray("queue")
        val queue = List(queueJson?.length() ?: 0) { i ->
            val item = queueJson!!.optJSONObject(i) ?: JSONObject()
            ListenTrack(
                source = item.optString("source"),
                id = item.optString("id"),
                title = item.optString("title"),
                artist = item.optString("artist"),
                durationSec = item.optLong("duration"),
            )
        }
        val playback = json.optJSONObject("playback") ?: JSONObject()
        val peersJson = json.optJSONArray("peers")
        val peers = List(peersJson?.length() ?: 0) { i ->
            peersJson!!.optJSONObject(i)?.optString("name").orEmpty()
        }.filter(String::isNotBlank)
        val index = playback.optInt("index", -1)
        val playing = playback.optBoolean("playing")
        _state.update {
            it.copy(
                queue = queue,
                index = index,
                playing = playing,
                peers = peers,
                busy = false,
                message = "房间已连上，两个人都能控制",
            )
        }
        follow(queue, index, playing, playback)
    }

    private fun follow(
        queue: List<ListenTrack>,
        index: Int,
        playing: Boolean,
        playback: JSONObject,
    ) {
        val track = queue.getOrNull(index) ?: return player.pause()
        val target = ListenSync.positionAt(
            positionMs = playback.optLong("positionMs"),
            playing = playing,
            serverMs = playback.optLong("serverMs", jsonServerMs(playback)),
            nowMs = System.currentTimeMillis(),
            offsetMs = clockOffsetMs,
        )
        val key = "${track.source}:${track.id}:$index"
        when {
            key != appliedKey -> {
                appliedKey = key
                player.playAtPosition(track.toSong(), queue.map(ListenTrack::toSong), target)
                playing.takeUnless { it }?.let { player.pause() }
            }
            ListenSync.shouldSeek(player.positionMs.value, target) -> player.seekTo(target)
            else -> Unit
        }
        when (playing) {
            true -> player.resume()
            false -> player.pause()
        }
    }

    private fun jsonServerMs(playback: JSONObject): Long =
        playback.optLong("serverMs", System.currentTimeMillis() + clockOffsetMs)

    private suspend fun syncClock() {
        val t0 = System.currentTimeMillis()
        val json = withContext(Dispatchers.IO) { JSONObject(readText(open("$base/api/v1/time"))) }
        val t2 = System.currentTimeMillis()
        clockOffsetMs = json.optLong("serverMs") - (t0 + t2) / 2L
    }

    private suspend fun post(path: String, body: JSONObject, auth: Boolean): JSONObject =
        withContext(Dispatchers.IO) {
            val conn = open(base + path)
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            auth.takeIf { it }?.let {
                conn.setRequestProperty("X-Peer-Id", _state.value.peerId)
                conn.setRequestProperty("X-Peer-Token", _state.value.token)
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            JSONObject(readText(conn))
        }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 15000
        }

    private fun readText(conn: HttpURLConnection): String {
        val stream = listOf({ conn.inputStream }, { conn.errorStream })[
            (conn.responseCode >= 400).compareTo(false)
        ]()
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        return text.takeUnless { conn.responseCode >= 400 }
            ?: error("HTTP ${conn.responseCode}")
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun humanError(error: Throwable): String =
        "连不上一起听歌服务，稍后再试"
}

@Composable
fun ListenTogetherRoute(onBack: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("一起听歌", style = MaterialTheme.typography.headlineMedium)
            OutlinedButton(onClick = onBack) { Text("返回") }
        }
        ListenTogetherBody()
    }
}

@Composable
internal fun ListenTogetherBody(
    viewModel: ListenTogetherViewModel = androidx.hilt.navigation.compose.hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var name by remember { mutableStateOf("夜雨") }
    var code by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(state.message)
        state.roomCode.takeUnless(String::isBlank)?.let { roomCode ->
            Text("房间码 $roomCode", style = MaterialTheme.typography.headlineSmall)
            Text("在房间里 ${state.peers.joinToString("、")}")
        }
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("你的名字") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = { viewModel.createRoom(name) }, enabled = !state.busy) {
                Text("建房间")
            }
            OutlinedButton(onClick = viewModel::addCurrent) { Text("加当前歌曲") }
            OutlinedButton(onClick = viewModel::leave) { Text("离开") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.uppercase() },
                label = { Text("房间码") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = { viewModel.joinRoom(code, name) }, enabled = !state.busy) {
                Text("加入")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = viewModel::previous) { Text("上一首") }
            Button(onClick = viewModel::toggle) {
                Text(listOf("播放", "暂停")[state.playing.compareTo(false)])
            }
            OutlinedButton(onClick = viewModel::next) { Text("下一首") }
            OutlinedButton(onClick = { viewModel.seekBy(-10000L) }) { Text("-10秒") }
            OutlinedButton(onClick = { viewModel.seekBy(10000L) }) { Text("+10秒") }
        }
        Text("共享队列", style = MaterialTheme.typography.titleMedium)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(state.queue) { index, track ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        listOf("", "▶ ")[(index == state.index).compareTo(false)] +
                            "${track.title} · ${track.artist}",
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = { viewModel.select(index) }) { Text("播") }
                    OutlinedButton(onClick = { viewModel.remove(index) }) { Text("删") }
                }
            }
        }
    }
}
