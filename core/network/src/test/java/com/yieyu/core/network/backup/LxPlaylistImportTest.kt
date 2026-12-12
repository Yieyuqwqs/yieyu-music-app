package com.yieyu.core.network.backup

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.MusicPlatform
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LxPlaylistImportTest {

    /** 新版单歌单 playListPart_v2：歌曲带 meta，五平台 + 咪咕/本地混排 */
    private val playListPartV2 = """
        {"type":"playListPart_v2","data":{
          "id":"userlist_1700000000000","name":"夜跑","source":"wy","sourceListId":"123",
          "list":[
            {"id":"wy_34720827","name":"晴天","singer":"周杰伦","source":"wy","interval":"04:29",
             "meta":{"songId":34720827,"albumName":"叶惠美","albumId":34209,
                     "picUrl":"https://example.com/qingtian.jpg",
                     "qualitys":[{"type":"128k"},{"type":"flac"}]}},
            {"id":"tx_0039MnYb0qxYhV","name":"稻香","singer":"周杰伦","source":"tx","interval":"03:43",
             "meta":{"songId":"0039MnYb0qxYhV","id":"107192078","albumName":"魔杰座","albumMid":"000MkMni19ClKG",
                     "strMediaMid":"0010qPTU3QteHx","picUrl":"https://example.com/daoxiang.jpg"}},
            {"id":"kg_ABCDEF0123456789ABCDEF0123456789","name":"海阔天空","singer":"Beyond",
             "source":"kg","interval":"05:26",
             "meta":{"hash":"ABCDEF0123456789ABCDEF0123456789","songId":"98765",
                     "albumName":"乐与怒"}},
            {"id":"kw_228908","name":"夜曲","singer":"周杰伦","source":"kw","interval":"03:46",
             "meta":{"songId":"228908","albumName":"十一月的萧邦"}},
            {"id":"mg_60054701984","name":"咪咕的歌","singer":"某人","source":"mg","interval":"03:00",
             "meta":{"copyrightId":"60054701984"}},
            {"id":"local_/music/a.mp3","name":"本地文件","singer":"","source":"local",
             "interval":"","meta":{"filePath":"/music/a.mp3"}}
          ]}}
    """.trimIndent()

    @Test
    fun `playListPart_v2 按平台取 id 形态，咪咕与本地跳过计数`() {
        val data = LxPlaylistImport.parse(playListPartV2)
        assertEquals("LX 单歌单导出（playListPart_v2）", data.formatLabel)
        assertEquals(1, data.playlists.size)
        assertEquals("夜跑", data.playlists[0].name)
        assertEquals(2, data.unsupportedCount)
        assertEquals(0, data.skippedCount)

        val songs = data.playlists[0].songs
        assertEquals(4, songs.size)
        assertEquals(
            listOf("34720827", "0039MnYb0qxYhV", "abcdef0123456789abcdef0123456789", "228908"),
            songs.map { it.id },
        )
        assertEquals(
            listOf(
                MusicPlatform.NETEASE, MusicPlatform.QQ,
                MusicPlatform.KUGOU, MusicPlatform.KUWO,
            ),
            songs.map { it.source },
        )
        assertEquals("叶惠美", songs[0].album)
        assertEquals("34209", songs[0].albumId)
        assertEquals(269_000L, songs[0].durationMs)
        assertEquals("https://example.com/qingtian.jpg", songs[0].coverUrl)
        // QQ 专辑 id 是 albumMid 形态、数字 songid 在 meta.id 进 altId；
        // 酷狗 album_audio_id 在 meta.songId 进 altId
        assertEquals("000MkMni19ClKG", songs[1].albumId)
        assertEquals("107192078", songs[1].platformAltId)
        assertEquals("98765", songs[2].platformAltId)
        // strMediaMid 与 songmid 不同：计数标注，引用仍按 songmid 建
        assertEquals(1, data.qqStrMediaMidCount)
        assertEquals(1, data.qqStrMediaMidDiffCount)
    }

    /** 旧版 playListPart：歌曲扁平字段（songmid/hash/img），无 meta */
    @Test
    fun `旧版扁平字段兼容`() {
        val data = LxPlaylistImport.parse(
            """
            {"type":"playListPart","data":{"name":"老歌单","list":[
              {"songmid":"004Z8Ihr0JIu5s","name":"告白气球","singer":"周杰伦","source":"tx",
               "albumName":"周杰伦的床边故事","albumMid":"003RMaRI1iFoYd",
               "img":"https://example.com/gbqq.jpg","interval":"03:35","types":[]},
              {"hash":"0123456789ABCDEF0123456789ABCDEF","name":"光辉岁月","singer":"Beyond",
               "source":"kg","albumName":"命运派对","interval":"04:58"},
              {"id":186016,"name":"七里香","singer":"周杰伦","source":"wy","interval":"04:59"}
            ]}}
            """.trimIndent(),
        )
        val songs = data.playlists.single().songs
        assertEquals("老歌单", data.playlists.single().name)
        assertEquals(
            listOf("004Z8Ihr0JIu5s", "0123456789abcdef0123456789abcdef", "186016"),
            songs.map { it.id },
        )
        assertEquals("https://example.com/gbqq.jpg", songs[0].coverUrl)
    }

    /**
     * 全部列表 playList_v2（真实 .lxmc 样本同形：data 是列表数组，
     * id=default/love/userlist_*）：love 进收藏，default 进歌单。
     */
    @Test
    fun `playList_v2 全部列表数组`() {
        val data = LxPlaylistImport.parse(
            """
            {"type":"playList_v2","data":[
              {"id":"default","name":"试听列表","list":[
                {"id":"kw_1","name":"试听歌","singer":"甲","source":"kw","interval":"01:00",
                 "meta":{"songId":"1"}}]},
              {"id":"love","name":"我的收藏","list":[
                {"id":"local_/music/a.mp3","name":"本地收藏","singer":"","source":"local",
                 "interval":"02:02","meta":{"songId":"/music/a.mp3","filePath":"/music/a.mp3"}}]},
              {"id":"userlist_1700000000000","name":"我的歌单","list":[
                {"id":"wy_2","name":"网易歌","singer":"乙","source":"wy","interval":"03:00",
                 "meta":{"songId":"2"}},
                {"id":"mg_3","name":"咪咕歌","singer":"丙","source":"mg","interval":"03:00",
                 "meta":{"songId":"3","copyrightId":"6000000ABCD"}}]},
              {"id":"tx__1234567890","name":"QQ音乐","source":"tx","sourceListId":"1234567890",
               "list":[
                {"id":"tx_0039MnYb0qxYhV","name":"QQ歌","singer":"丁","source":"tx",
                 "interval":"03:43",
                 "meta":{"songId":"0039MnYb0qxYhV","id":"107192078",
                         "strMediaMid":"0010qPTU3QteHx"}}]}
            ]}
            """.trimIndent(),
        )
        assertEquals("LX 全部列表导出（playList_v2）", data.formatLabel)
        // love 只有本地歌：进收藏路径但被跳过，不建「我的收藏」歌单
        assertEquals(listOf("试听列表", "我的歌单", "QQ音乐"), data.playlists.map { it.name })
        assertEquals(0, data.favorites.size)
        assertEquals(3, data.playlistSongCount)
        assertEquals(2, data.unsupportedCount)
        assertEquals(1, data.qqStrMediaMidDiffCount)
    }

    /** 全部数据备份 allData_v3：loveList 进收藏，userList/defaultList 进歌单，设置不读 */
    @Test
    fun `allData_v3 收藏与歌单分流`() {
        val data = LxPlaylistImport.parse(
            """
            {"type":"allData_v3","data":{
              "setting":{"themeId":"green","common":{"apiSource":"user_api"}},
              "list":{
                "defaultList":{"id":"default","name":"试听列表","list":[
                  {"id":"wy_1","name":"试听歌","singer":"甲","source":"wy","interval":"01:00",
                   "meta":{"songId":1}}]},
                "loveList":{"id":"love","name":"我的收藏","list":[
                  {"id":"wy_2","name":"收藏歌","singer":"乙","source":"wy","interval":"02:00",
                   "meta":{"songId":2}}]},
                "tempList":{"id":"temp","name":"临时列表","list":[]},
                "userList":[
                  {"id":"userlist_1","name":"通勤","list":[
                    {"id":"kw_3","name":"通勤歌","singer":"丙","source":"kw","interval":"03:00",
                     "meta":{"songId":3}}]},
                  {"id":"userlist_2","name":"空单","list":[]}
                ]
              },
              "dislikeList":[{"name":"不喜欢","singer":"丁"}]
            }}
            """.trimIndent(),
        )
        assertEquals("LX 全部数据备份（allData_v3）", data.formatLabel)
        assertEquals(listOf("收藏歌"), data.favorites.map { it.title })
        // 空的 tempList 不建歌单；用户建的空歌单保留结构
        assertEquals(listOf("试听列表", "通勤", "空单"), data.playlists.map { it.name })
        assertEquals(3, data.totalSongCount)
    }

    /** 裸列表容器（老 playList.json）与根歌曲数组 */
    @Test
    fun `裸容器与根数组容错`() {
        val bare = LxPlaylistImport.parse(
            """
            {"defaultList":{"name":"试听列表","list":[]},
             "loveList":{"name":"我的收藏","list":[
               {"id":"wy_9","name":"歌","singer":"甲","source":"wy","meta":{"songId":9}}]},
             "userList":[]}
            """.trimIndent(),
        )
        assertEquals(1, bare.favorites.size)

        val array = LxPlaylistImport.parse(
            """
            [{"id":"wy_10","name":"甲歌","singer":"甲","source":"wy","meta":{"songId":10}},
             {"id":"tx_0039MnYb0qxYhV","name":"乙歌","singer":"乙","source":"tx",
              "meta":{"songId":"0039MnYb0qxYhV"}}]
            """.trimIndent(),
            fallbackName = "文件名的单",
        )
        assertEquals("文件名的单", array.playlists.single().name)
        assertEquals(2, array.playlistSongCount)
    }

    /** .lxmc 是 gzip 压缩的同一 JSON；BOM 与二次编码 data 也认 */
    @Test
    fun `lxmc gzip 与 BOM 与二次编码`() {
        val gzipped = ByteArrayOutputStream().also { buffer ->
            GZIPOutputStream(buffer).use { it.write(playListPartV2.toByteArray()) }
        }.toByteArray()
        assertEquals(4, LxPlaylistImport.parse(gzipped).playlistSongCount)
        assertEquals(
            4,
            LxPlaylistImport.parse("\uFEFF$playListPartV2".toByteArray()).playlistSongCount,
        )

        val doubleEncoded = """{"type":"playListPart_v2","data":"${
            playListPartV2.replace("\\", "\\\\").replace("\"", "\\\"")
        }"}"""
        // data 里再套一层完整导出对象也能认（递归收集）
        assertEquals(4, LxPlaylistImport.parse(doubleEncoded).playlistSongCount)
    }

    /** 残缺条目逐首跳过不整份失败；source 缺失从 id 前缀认；QQ 纯数字 id 不造假引用 */
    @Test
    fun `残缺条目容错不崩`() {
        val data = LxPlaylistImport.parse(
            """
            {"type":"playListPart_v2","data":{"name":"混杂","list":[
              {"id":"wy_111","name":"无 source 靠前缀","singer":"甲","meta":{}},
              {"name":"没 id","singer":"乙","source":"wy","meta":{}},
              {"id":"wy_222","singer":"没歌名","source":"wy","meta":{"songId":222}},
              {"id":"tx_123456","name":"QQ 只有数字 id","singer":"丙","source":"tx",
               "meta":{"songId":123456}},
              "不是对象",
              null,
              {"id":"wy_333","name":"正常","singer":"丁","source":"wy","interval":"1:02:03",
               "meta":{"songId":333}}
            ]}}
            """.trimIndent(),
        )
        val songs = data.playlists.single().songs
        assertEquals(listOf("111", "333"), songs.map { it.id })
        assertEquals(3_723_000L, songs[1].durationMs)
        assertEquals(5, data.skippedCount)
    }

    @Test
    fun `认不出与全不支持时给人话错误`() {
        assertThrows(LxPlaylistImportException::class.java) {
            LxPlaylistImport.parse("这不是 JSON")
        }
        assertThrows(LxPlaylistImportException::class.java) {
            LxPlaylistImport.parse("")
        }
        val onlyMigu = assertThrows(LxPlaylistImportException::class.java) {
            LxPlaylistImport.parse(
                """{"type":"playListPart_v2","data":{"name":"咪咕单","list":[
                  {"id":"mg_1","name":"歌","singer":"甲","source":"mg",
                   "meta":{"copyrightId":"1"}}]}}""",
            )
        }
        assertTrue(onlyMigu.message!!.contains("咪咕"))
        assertThrows(LxPlaylistImportException::class.java) {
            LxPlaylistImport.parse(byteArrayOf(0x1F, 0x8B.toByte(), 1, 2, 3))
        }
    }

    @Test
    fun `粘贴分流识别`() {
        assertTrue(LxPlaylistImport.looksLikeLxJson(playListPartV2))
        assertTrue(!LxPlaylistImport.looksLikeLxJson("https://music.163.com/playlist?id=1"))
        assertTrue(!LxPlaylistImport.looksLikeLxJson("""{"name":"普通 JSON"}"""))
    }

    /** 同步合并：同名歌单合并曲目、收藏并集，重复导入不产生副本也不重复加歌 */
    @Test
    fun `同步合并幂等`() {
        val existingSong = Song(id = "1", title = "已有", artist = "甲")
        val current = LibrarySnapshot(
            favorites = listOf(existingSong),
            playlists = listOf(
                UserPlaylist(
                    id = "p1", name = "夜跑", createdAt = 1L, updatedAt = 1L,
                    songs = listOf(existingSong),
                ),
            ),
        )
        val data = LxImportData(
            formatLabel = "LX 单歌单导出（playListPart_v2）",
            playlists = listOf(
                LxImportedPlaylist(
                    name = "夜跑",
                    songs = listOf(
                        existingSong,
                        Song(id = "2", title = "新歌", artist = "乙"),
                    ),
                ),
                LxImportedPlaylist(
                    name = "新单",
                    songs = listOf(Song(id = "3", title = "丙歌", artist = "丙")),
                ),
            ),
            favorites = listOf(
                existingSong,
                Song(id = "4", title = "新收藏", artist = "丁"),
            ),
            skippedCount = 0,
            unsupportedCount = 0,
        )
        var nextId = 0
        val outcome = LxPlaylistImport.mergeInto(current, data, nowMs = 99L) {
            "new-${nextId++}"
        }
        assertEquals(1, outcome.addedFavorites)
        assertEquals(1, outcome.createdPlaylists)
        assertEquals(1, outcome.mergedPlaylists)
        assertEquals(2, outcome.addedSongs)
        assertEquals(listOf("夜跑", "新单"), outcome.snapshot.playlists.map { it.name })
        assertEquals(listOf("1", "2"), outcome.snapshot.playlists[0].songs.map { it.id })
        assertEquals(99L, outcome.snapshot.playlists[0].updatedAt)

        // 同一份再同步一次：零新增、零新歌单
        val again = LxPlaylistImport.mergeInto(outcome.snapshot, data, nowMs = 100L) {
            "dup-${nextId++}"
        }
        assertEquals(0, again.addedFavorites)
        assertEquals(0, again.createdPlaylists)
        assertEquals(0, again.addedSongs)
        assertEquals(2, again.snapshot.playlists.size)
        assertNull(again.snapshot.playlists.firstOrNull { it.id.startsWith("dup") })
    }
}
