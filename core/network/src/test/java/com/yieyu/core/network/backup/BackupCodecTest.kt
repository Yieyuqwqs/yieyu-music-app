package com.yieyu.core.network.backup

import com.yieyu.core.domain.model.EqCurve
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.AccentMode
import com.yieyu.core.domain.model.AppFont
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.AudioEffectOptions
import com.yieyu.core.domain.repository.BackupException
import com.yieyu.core.domain.repository.ExtraAppSettings
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlaybackOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCodecTest {

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) = Song(
        id = id,
        title = "歌$id",
        artist = "歌手$id",
        album = "专辑$id",
        coverUrl = "https://example.com/$id.jpg",
        durationMs = 123_000L,
        source = source,
    )

    private fun sampleLibrary() = LibrarySnapshot(
        favorites = listOf(song("1"), song("2", MusicPlatform.QQ)),
        recents = listOf(PlayRecord(song("3"), 9_000L)),
        playlists = listOf(
            UserPlaylist(
                id = "p1", name = "我的单", createdAt = 1_000L, updatedAt = 2_000L,
                songs = listOf(song("4")),
            ),
        ),
    )

    private fun export(
        theme: ThemeSettings = ThemeSettings(
            backgroundImagePath = "/data/user/0/com.yieyu.musicplayer/files/bg.jpg",
            accentArgb = 0xFF112233.toInt(),
        ),
        greetingEnabled: Boolean? = null,
        nickname: String? = null,
        signatureAnimation: Boolean? = null,
        extra: ExtraAppSettings? = null,
        downloadQuality: AudioQuality? = null,
        hasVideoWallpaper: Boolean? = null,
    ): String = BackupCodec.encode(
        library = sampleLibrary(),
        playback = PlaybackOptions(speed = 1.5f, crossfadeMs = 3_000),
        audioEffects = AudioEffectOptions(eqEnabled = true, reverbPreset = 3, masterGain = 1.2f),
        platform = MusicPlatform.KUWO,
        searchHistory = listOf("周杰伦", "林俊杰"),
        theme = theme,
        eqPresets = listOf(EqCurve("我的曲线", List(31) { 1f })),
        nowMs = 123_456L,
        greetingEnabled = greetingEnabled,
        nickname = nickname,
        signatureAnimation = signatureAnimation,
        extra = extra,
        downloadQuality = downloadQuality,
        hasVideoWallpaper = hasVideoWallpaper,
    )

    @Test
    fun roundTrip_preservesWhitelistedData() {
        val data = BackupCodec.decode(export())
        assertEquals(123_456L, data.exportedAtMs)
        assertEquals(2, data.library.favorites.size)
        assertEquals(MusicPlatform.QQ, data.library.favorites[1].source)
        assertEquals(1, data.library.playlists.size)
        assertEquals("我的单", data.library.playlists[0].name)
        assertEquals(1, data.library.recents.size)
        assertEquals(1.5f, data.playback?.speed)
        assertEquals(3_000, data.playback?.crossfadeMs)
        assertEquals(MusicPlatform.KUWO, data.platform)
        assertEquals(true, data.audioEffects?.eqEnabled)
        assertEquals(3, data.audioEffects?.reverbPreset)
        assertEquals(listOf("周杰伦", "林俊杰"), data.searchHistory)
        assertEquals(0xFF112233.toInt(), data.theme?.accentArgb)
        assertEquals(1, data.eqPresets.size)
        assertEquals(31, data.eqPresets[0].gainsDb.size)
    }

    @Test
    fun export_neverContainsSecretsOrLocalPaths() {
        val text = export().lowercase()
        // 白名单之外：密钥/登录态/背景图路径在结构上就不该出现
        for (forbidden in listOf(
            "apikey", "api_key", "x-request-key", "cookie", "token",
            "backgroundimagepath", "/data/user", "baseurl", "allowcleartext",
        )) {
            assertFalse("备份不应包含 $forbidden", text.contains(forbidden))
        }
        // 背景图路径恢复时为 null（由调用方保留本机现值）
        assertEquals(null, BackupCodec.decode(export()).theme?.backgroundImagePath)
    }

    @Test
    fun decode_rejectsTamperedChecksum() {
        val tampered = export().replace("我的单", "被改过的单")
        val error = assertThrows(BackupException::class.java) { BackupCodec.decode(tampered) }
        assertTrue(error.message!!.contains("校验"))
    }

    @Test
    fun decode_rejectsWrongFormatAndNewerVersion() {
        assertThrows(BackupException::class.java) { BackupCodec.decode("{}") }
        assertThrows(BackupException::class.java) { BackupCodec.decode("不是 json") }
        val newer = export().replace("\"version\": 1", "\"version\": 99")
        val error = assertThrows(BackupException::class.java) { BackupCodec.decode(newer) }
        assertTrue(error.message!!.contains("版本"))
    }

    @Test
    fun decode_ignoresInjectedUnknownFields() {
        // 有人往备份里塞 apiKey：未知字段被忽略，绝不读进来（校验和也不覆盖它，
        // 因为校验和只算白名单 payload——塞的东西根本不参与恢复）
        val injected = export().replace(
            "\"payload\": {",
            "\"payload\": { \"apiKey\": \"should-not-be-read\",",
        )
        val data = BackupCodec.decode(injected)
        assertEquals(2, data.library.favorites.size)
    }

    @Test
    fun miniPlayerLyricEnabled_roundTripsAndOldBackupFieldAbsent() {
        // 新备份：开关关能往返
        val off = export(theme = ThemeSettings(miniPlayerLyricEnabled = false))
        assertTrue(off.contains("\"miniPlayerLyricEnabled\": false"))
        assertEquals(false, BackupCodec.decode(off).theme?.miniPlayerLyricEnabled)
        // 旧备份兼容的根基：字段为 null 时规范编码整行缺席，
        // 旧文件按无此字段算的校验和解码后重编码仍对得上（非空默认值会挂校验）
        val canonical = kotlinx.serialization.json.Json {
            encodeDefaults = true
            explicitNulls = false
        }
        val oldThemeJson = canonical.encodeToString(
            ThemeDto.serializer(),
            ThemeDto(),
        )
        assertFalse(oldThemeJson.contains("miniPlayerLyricEnabled"))
        assertEquals(null, ThemeDto().miniPlayerLyricEnabled)
    }

    @Test
    fun greetingNickname_roundTripsAndOldBackupFieldAbsent() {
        // 新备份：开关 + 昵称往返（昵称落盘前清洗限长）
        val exported = export(greetingEnabled = false, nickname = "  夜雨  ")
        assertTrue(exported.contains("\"greetingEnabled\": false"))
        assertTrue(exported.contains("\"nickname\": \"夜雨\""))
        val data = BackupCodec.decode(exported)
        assertEquals(false, data.greetingEnabled)
        assertEquals("夜雨", data.nickname)
        // 空昵称不写字段；旧备份（无此二字段）解码为 null、校验和照常通过，
        // 导入层据此不覆盖本机现值
        val oldStyle = export()
        assertFalse(oldStyle.contains("greetingEnabled"))
        assertFalse(oldStyle.contains("\"nickname\""))
        val oldData = BackupCodec.decode(oldStyle)
        assertEquals(null, oldData.greetingEnabled)
        assertEquals(null, oldData.nickname)
        // 篡改昵称会被校验和拦下
        val tampered = exported.replace("夜雨", "别人")
        assertThrows(BackupException::class.java) { BackupCodec.decode(tampered) }
    }

    @Test
    fun extraSettingsAndNewThemeFields_roundTrip() {
        val exported = export(
            theme = ThemeSettings(
                accentArgb = 0xFF445566.toInt(),
                accentMode = AccentMode.COVER,
                manualAccentArgb = 0xFF112233.toInt(),
                appFont = AppFont.LXGW_WENKAI,
                backgroundVideoPath = "/data/user/0/x/files/theme/v.mp4",
            ),
            signatureAnimation = false,
            extra = ExtraAppSettings(
                language = "EN",
                bottomBarLabels = false,
                cacheLimitMb = 300,
                resolveOrder = listOf("CUSTOM", "DIRECT", "GATEWAY"),
                desktopLyricFontSizeSp = 22f,
                downloadedFonts = listOf("LXGW_WENKAI", "NOT_A_FONT"),
                favoriteSortMode = "PLAY_COUNT",
                noiseMixText = "1;RAIN;0.55",
            ),
            downloadQuality = AudioQuality.FLAC,
            hasVideoWallpaper = true,
        )
        // 视频/字体文件路径绝不进备份
        assertFalse(exported.contains("v.mp4"))
        assertFalse(exported.contains("/data/user"))
        val data = BackupCodec.decode(exported)
        assertEquals(AccentMode.COVER, data.theme?.accentMode)
        assertEquals(0xFF112233.toInt(), data.theme?.manualAccentArgb)
        assertEquals(AppFont.LXGW_WENKAI, data.theme?.appFont)
        assertEquals(false, data.signatureAnimation)
        assertEquals("EN", data.extra?.language)
        assertEquals(false, data.extra?.bottomBarLabels)
        assertEquals(300, data.extra?.cacheLimitMb)
        assertEquals(
            listOf("CUSTOM", "DIRECT", "GATEWAY"),
            data.extra?.resolveOrder,
        )
        // 未知字体名被清洗掉，只留真实可下载款
        assertEquals(listOf("LXGW_WENKAI"), data.extra?.downloadedFonts)
        assertEquals("PLAY_COUNT", data.extra?.favoriteSortMode)
        assertEquals("1;RAIN;0.55", data.extra?.noiseMixText)
        assertEquals(AudioQuality.FLAC, data.downloadQuality)
        assertEquals(true, data.hasVideoWallpaper)
    }

    @Test
    fun oldBackup_newFieldsAbsent_checksumStillValid() {
        // 旧备份形态：新字段全缺席 -> 解码为 null/默认，校验和照常通过，
        // 导入层据此保留本机现值（可空末尾字段 + explicitNulls=false 的根基）
        val oldStyle = export()
        assertFalse(oldStyle.contains("\"extra\""))
        assertFalse(oldStyle.contains("downloadQuality"))
        assertFalse(oldStyle.contains("hasVideoWallpaper"))
        assertFalse(oldStyle.contains("accentMode"))
        val data = BackupCodec.decode(oldStyle)
        assertEquals(null, data.extra)
        assertEquals(null, data.downloadQuality)
        assertEquals(null, data.hasVideoWallpaper)
        assertEquals(null, data.signatureAnimation)
        assertEquals(AccentMode.MANUAL, data.theme?.accentMode)
        // 手动色回填为旧备份的生效强调色，切回手动不丢色
        assertEquals(0xFF112233.toInt(), data.theme?.manualAccentArgb)
    }

    @Test
    fun mergeLibrary_unionsFavoritesAndPlaylistSongs() {
        val current = LibrarySnapshot(
            favorites = listOf(song("1")),
            playlists = listOf(
                UserPlaylist(
                    id = "p1", name = "本机名", createdAt = 0L,
                    songs = listOf(song("4")),
                ),
            ),
            recents = listOf(PlayRecord(song("3"), 5_000L)),
        )
        val imported = sampleLibrary()
        val merged = BackupCodec.mergeLibrary(current, imported)
        // 收藏并集：1（本机）+ 2（备份），不重复
        assertEquals(listOf("1", "2"), merged.favorites.map { it.id })
        // 同 id 歌单：保留本机名，曲目并集（4 已有，不重复）
        assertEquals(1, merged.playlists.size)
        assertEquals("本机名", merged.playlists[0].name)
        assertEquals(listOf("4"), merged.playlists[0].songs.map { it.id })
        // 最近播放同歌取最新时间
        assertEquals(9_000L, merged.recents.first { it.song.id == "3" }.playedAt)
    }

    @Test
    fun lyricDisplayTogglesAndSongNotes_roundTripAndOldBackupAbsent() {
        // 四开关非默认值 + 笔记文本往返
        val exported = export(
            theme = ThemeSettings(
                lyricTranslationEnabled = false,
                lyricRomaEnabled = false,
                lyricPinyinEnabled = true,
                lyricDuetEnabled = true,
            ),
            extra = ExtraAppSettings(songNotesText = "n1\tNETEASE\ts1\t65000\t1\t1\t歌\t歌手\t副歌"),
        )
        val data = BackupCodec.decode(exported)
        assertEquals(false, data.theme?.lyricTranslationEnabled)
        assertEquals(false, data.theme?.lyricRomaEnabled)
        assertEquals(true, data.theme?.lyricPinyinEnabled)
        assertEquals(true, data.theme?.lyricDuetEnabled)
        assertTrue(data.extra?.songNotesText!!.contains("副歌"))
        // 默认值不写字段（旧备份同形、校验和不受影响），解码回填默认值
        val oldStyle = export(extra = ExtraAppSettings())
        assertFalse(oldStyle.contains("lyricPinyinEnabled"))
        assertFalse(oldStyle.contains("songNotesText"))
        val oldData = BackupCodec.decode(oldStyle)
        assertEquals(true, oldData.theme?.lyricTranslationEnabled)
        assertEquals(true, oldData.theme?.lyricRomaEnabled)
        assertEquals(false, oldData.theme?.lyricPinyinEnabled)
        assertEquals(false, oldData.theme?.lyricDuetEnabled)
        assertEquals(null, oldData.extra?.songNotesText)
    }

    @Test
    fun desktopLyricLayout_roundTripsAndOldBackupAbsent() {
        // 四版式/对齐/第二行（译文/罗马音优先）往返
        val exported = export(
            extra = ExtraAppSettings(
                desktopLyricStyle = "CARD",
                desktopLyricAlign = "LEFT",
                desktopLyricSecondLine = "ROMA",
            ),
        )
        val data = BackupCodec.decode(exported)
        assertEquals("CARD", data.extra?.desktopLyricStyle)
        assertEquals("LEFT", data.extra?.desktopLyricAlign)
        assertEquals("ROMA", data.extra?.desktopLyricSecondLine)
        // 旧备份（extra 里没有这三行）：解码为 null、校验和照常通过，
        // 导入层据此保留本机版式
        val oldStyle = export(extra = ExtraAppSettings(language = "ZH"))
        assertFalse(oldStyle.contains("desktopLyricStyle"))
        assertFalse(oldStyle.contains("desktopLyricSecondLine"))
        val oldData = BackupCodec.decode(oldStyle)
        assertEquals(null, oldData.extra?.desktopLyricStyle)
        assertEquals(null, oldData.extra?.desktopLyricAlign)
        assertEquals(null, oldData.extra?.desktopLyricSecondLine)
    }

    @Test
    fun focusDataTapSpatial_roundTripAndOldBackupAbsent() {
        val exported = export(
            extra = ExtraAppSettings(
                focusMinutes = 45,
                focusSoundMode = "PINK_NOISE",
                focusRecordsText = "1700000000000,45,2700000,1,1700002700000",
                dataUsageText = "1700000000000,netease,PLAYBACK,2000,500,300",
                tapSkipEnabled = true,
                tapSkipSensitivity = "HIGH",
                spatialEnabled = true,
                spatialX = -0.5f,
                spatialY = 0.75f,
            ),
        )
        val data = BackupCodec.decode(exported)
        assertEquals(45, data.extra?.focusMinutes)
        assertEquals("PINK_NOISE", data.extra?.focusSoundMode)
        assertTrue(data.extra?.focusRecordsText!!.contains("2700000"))
        assertTrue(data.extra?.dataUsageText!!.contains("netease"))
        assertEquals(true, data.extra?.tapSkipEnabled)
        assertEquals("HIGH", data.extra?.tapSkipSensitivity)
        assertEquals(true, data.extra?.spatialEnabled)
        assertEquals(-0.5f, data.extra?.spatialX)
        assertEquals(0.75f, data.extra?.spatialY)

        // 旧备份：新字段全缺席 -> 全 null、校验和通过，导入不覆盖本机
        val oldStyle = export(extra = ExtraAppSettings(language = "ZH"))
        for (field in listOf(
            "focusMinutes", "focusRecordsText", "dataUsageText",
            "tapSkipEnabled", "spatialEnabled", "spatialX",
        )) {
            assertFalse("旧形态不应含 $field", oldStyle.contains(field))
        }
        val oldData = BackupCodec.decode(oldStyle)
        assertEquals(null, oldData.extra?.focusMinutes)
        assertEquals(null, oldData.extra?.focusRecordsText)
        assertEquals(null, oldData.extra?.dataUsageText)
        assertEquals(null, oldData.extra?.tapSkipEnabled)
        assertEquals(null, oldData.extra?.spatialX)
    }

    @Test
    fun focusDataTapSpatial_dirtyValuesSanitized() {
        // 脏备份：非法档位/未知枚举整项丢弃，声场位置钳到 -1..1
        // ——不把脏值喂给控制器
        val exported = export(
            extra = ExtraAppSettings(
                focusMinutes = 999,
                focusSoundMode = "LOUD_NOISE",
                tapSkipSensitivity = "ULTRA",
                spatialX = 5f,
                spatialY = -5f,
            ),
        )
        val data = BackupCodec.decode(exported)
        assertEquals(null, data.extra?.focusMinutes)
        assertEquals(null, data.extra?.focusSoundMode)
        assertEquals(null, data.extra?.tapSkipSensitivity)
        assertEquals(1f, data.extra?.spatialX)
        assertEquals(-1f, data.extra?.spatialY)
    }
}
