package com.yieyu.feature.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongNote
import com.yieyu.core.domain.model.SongNoteLogic
import com.yieyu.core.domain.repository.SongNoteRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

/** 时间戳音乐笔记：播放中在当前时间点记一句话，每首歌独立存，列表点按跳播到该点，
 * 可编辑/删除。进备份（见 ExtraAppSettings）。 */
@HiltViewModel
class SongNotesViewModel @Inject constructor(
    private val repository: SongNoteRepository,
) : ViewModel() {

    val notes: StateFlow<List<SongNote>> = repository.notes

    fun add(song: Song, positionMs: Long, text: String) {
        repository.add(song, positionMs, text)
    }

    fun edit(id: String, text: String) {
        repository.edit(id, text)
    }

    fun remove(id: String) {
        repository.remove(id)
    }
}

@Composable
fun SongNotesSheet(
    song: Song,
    positionFlow: StateFlow<Long>,
    onSeek: (Long) -> Unit,
    onDismiss: () -> Unit,
    viewModel: SongNotesViewModel = hiltViewModel(),
) {
    val allNotes by viewModel.notes.collectAsStateWithLifecycle()
    val notes = remember(allNotes, song.source, song.id) {
        SongNoteLogic.forSong(allNotes, song.source.name, song.id)
    }
    var draft by remember(song.id) { mutableStateOf("") }
    var editing by remember { mutableStateOf<SongNote?>(null) }
    var deleting by remember { mutableStateOf<SongNote?>(null) }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("时间戳笔记", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "《${song.title}》· 点笔记跳播到那一刻，笔记只存本机并进备份",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        label = { Text("在当前时间点记一句") },
                        singleLine = false,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        enabled = draft.isNotBlank(),
                        onClick = {
                            viewModel.add(song, positionFlow.value, draft)
                            draft = ""
                        },
                    ) { Text("记下") }
                }

                notes.isEmpty().takeIf { it }?.let { _ ->
                    Text(
                        text = "这首歌还没有笔记。听到想留住的那一刻，在上面写一句就好。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } ?: run {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(notes, key = { it.id }) { note ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSeek(note.positionMs) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = SongNoteLogic.formatPosition(note.positionMs),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.padding(horizontal = 6.dp))
                                Text(
                                    text = note.text,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { editing = note }) {
                                    Text("编辑")
                                }
                                TextButton(onClick = { deleting = note }) {
                                    Text("删除")
                                }
                            }
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
            }
        }
    }

    editing?.let { note ->
        var text by remember(note.id) { mutableStateOf(note.text) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("编辑笔记 · ${SongNoteLogic.formatPosition(note.positionMs)}") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = text.isNotBlank(),
                    onClick = {
                        viewModel.edit(note.id, text)
                        editing = null
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editing = null }) { Text("算了") }
            },
        )
    }

    deleting?.let { note ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除这条笔记？") },
            text = {
                Text("${SongNoteLogic.formatPosition(note.positionMs)} · ${note.text}")
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.remove(note.id)
                    deleting = null
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text("算了") }
            },
        )
    }
}
