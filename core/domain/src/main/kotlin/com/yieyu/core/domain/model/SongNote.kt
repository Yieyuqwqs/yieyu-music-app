package com.yieyu.core.domain.model

/**
 * 时间戳音乐笔记：用户在某首歌的某个时间点亲手记下的一句话
 * （「这句转音绝了」「副歌进来这里」）。每首歌独立存，点按跳播到该点。
 *
 * 身份是 (sourceName, songId) 与歌曲同一口径；歌名/歌手存快照，
 * 平台下架或换封面后笔记列表仍能认出是哪首。只存本机，进备份。
 */
data class SongNote(
    /** 笔记自身 id（创建时间戳 + 序号生成，见 [SongNoteLogic.newId]） */
    val id: String,
    /** 歌曲来源平台枚举名（MusicPlatform.name）；存字符串免 domain 模型反向依赖枚举演进 */
    val sourceName: String,
    val songId: String,
    val songTitle: String = "",
    val songArtist: String = "",
    /** 笔记锚定的播放位置（毫秒） */
    val positionMs: Long,
    val text: String,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
) {
    val songKey: String get() = "$sourceName|$songId"
}

object SongNoteLogic {

    /** 全量上限：笔记是亲手写的，量级不会大；超限淘汰最久没编辑的 */
    const val MAX_NOTES = 2_000

    /** 单首上限：防一首歌刷屏把别的歌的笔记挤掉 */
    const val MAX_PER_SONG = 200

    const val MAX_TEXT_LENGTH = 500

    /** 位置钳制上限（2 小时）：防脏数据把跳播 seek 到天外 */
    const val MAX_POSITION_MS = 2L * 60 * 60 * 1000

    fun newId(nowMs: Long, existing: List<SongNote>): String {
        var candidate = "n$nowMs"
        var suffix = 1
        val taken = existing.mapTo(HashSet()) { it.id }
        while (candidate in taken) {
            candidate = "n$nowMs-${suffix++}"
        }
        return candidate
    }

    /** 某首歌的笔记，按时间点升序（列表即播放顺序，点按跳播） */
    fun forSong(notes: List<SongNote>, sourceName: String, songId: String): List<SongNote> =
        notes.filter { it.sourceName == sourceName && it.songId == songId }
            .sortedWith(compareBy({ it.positionMs }, { it.createdAtMs }))

    /** 新增或更新一条（同 id 覆盖）；空文本不落盘（编辑清空 = 不保存，由 UI 引导删除） */
    fun upsert(notes: List<SongNote>, note: SongNote): List<SongNote> {
        val clean = sanitizeOne(note) ?: return notes
        val merged = listOf(clean) + notes.filterNot { it.id == clean.id }
        return trim(merged)
    }

    fun remove(notes: List<SongNote>, id: String): List<SongNote> =
        notes.filterNot { it.id == id }

    /** 清洗磁盘/备份数据：丢坏条目、去重、钳制、截断 */
    fun sanitize(notes: List<SongNote>): List<SongNote> =
        trim(notes.mapNotNull(::sanitizeOne).distinctBy { it.id })

    private fun sanitizeOne(note: SongNote): SongNote? {
        val text = note.text.trim().take(MAX_TEXT_LENGTH)
        if (text.isEmpty() || note.id.isBlank() || note.songId.isBlank()) return null
        return note.copy(
            sourceName = note.sourceName.trim().ifBlank { "NETEASE" },
            songTitle = note.songTitle.trim().take(200),
            songArtist = note.songArtist.trim().take(200),
            positionMs = note.positionMs.coerceIn(0L, MAX_POSITION_MS),
            text = text,
            createdAtMs = note.createdAtMs.coerceAtLeast(0L),
            updatedAtMs = note.updatedAtMs.coerceAtLeast(0L),
        )
    }

    private fun trim(notes: List<SongNote>): List<SongNote> {
        // 先按单首上限裁（每首保留最近编辑的），再按全量上限裁
        val perSong = notes.groupBy { it.songKey }.values.flatMap { group ->
            if (group.size <= MAX_PER_SONG) {
                group
            } else {
                group.sortedByDescending { maxOf(it.updatedAtMs, it.createdAtMs) }
                    .take(MAX_PER_SONG)
            }
        }
        return perSong
            .sortedByDescending { maxOf(it.updatedAtMs, it.createdAtMs) }
            .take(MAX_NOTES)
    }

    /** 时间点文案 m:ss（笔记列表与跳播提示共用） */
    fun formatPosition(positionMs: Long): String {
        val totalSec = (positionMs.coerceAtLeast(0L) / 1000L).toInt()
        return "%d:%02d".format(totalSec / 60, totalSec % 60)
    }
}

/**
 * 笔记落盘编解码（纯文本，一行一条，字段制表符分隔并转义），
 * 与听歌日记同一风格：domain 零依赖可单测，备份直接带这一份文本。
 */
object SongNoteCodec {

    private const val FIELD = '\t'

    fun encode(notes: List<SongNote>): String =
        SongNoteLogic.sanitize(notes).joinToString("\n") { n ->
            listOf(
                escape(n.id),
                escape(n.sourceName),
                escape(n.songId),
                n.positionMs.toString(),
                n.createdAtMs.toString(),
                n.updatedAtMs.toString(),
                escape(n.songTitle),
                escape(n.songArtist),
                escape(n.text),
            ).joinToString(FIELD.toString())
        }

    fun decode(raw: String?): List<SongNote> {
        if (raw.isNullOrBlank()) return emptyList()
        return SongNoteLogic.sanitize(
            raw.lineSequence().mapNotNull { line ->
                val f = line.split(FIELD)
                if (f.size < 9) return@mapNotNull null
                SongNote(
                    id = unescape(f[0]),
                    sourceName = unescape(f[1]),
                    songId = unescape(f[2]),
                    positionMs = f[3].toLongOrNull() ?: return@mapNotNull null,
                    createdAtMs = f[4].toLongOrNull() ?: 0L,
                    updatedAtMs = f[5].toLongOrNull() ?: 0L,
                    songTitle = unescape(f[6]),
                    songArtist = unescape(f[7]),
                    text = unescape(f[8]),
                )
            }.toList(),
        )
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    '\\' -> { out.append('\\'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    'n' -> { out.append('\n'); i += 2 }
                    'r' -> { out.append('\r'); i += 2 }
                    else -> { out.append(c); i++ }
                }
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}
