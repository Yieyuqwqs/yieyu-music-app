package com.yieyu.core.network.source

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.normalizeMusicId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯函数解析的回归测试：字段名、音质词汇、地址归一、占位音频。
 * 这些是「换一版后端就默默错」的地方，所以宁可多写几条。
 */
class SourceMapperTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun obj(text: String) = json.parseToJsonElement(text).jsonObject

    @Test
    fun parseSearch_mapsNeteaseSong() {
        val body = obj(
            """
            {"result":{"songCount":301,"songs":[
              {"id":1431292823,"name":"夜航星 (Night Voyager)","duration":303701,
               "artists":[{"name":"蔡明希（不才）"},{"name":"三体宇宙"}],
               "album":{"name":"我的三体之章北海传 原声音乐集","picUrl":"https://p1.music.126.net/a.jpg"}}
            ]}}
            """.trimIndent(),
        )

        val page = parseSearch(body)

        assertEquals(301, page.total)
        assertEquals(1, page.songs.size)
        val song = page.songs[0]
        assertEquals("1431292823", song.id)
        assertEquals("夜航星 (Night Voyager)", song.name)
        assertEquals("蔡明希（不才）/三体宇宙", song.artist)
        assertEquals("我的三体之章北海传 原声音乐集", song.album)
        assertEquals("https://p1.music.126.net/a.jpg", song.cover)
        assertEquals(303_701L, song.durationMs)
    }

    @Test
    fun parseSearch_toleratesEmptyOrBrokenPayload() {
        assertEquals(0, parseSearch(obj("""{"code":200}""")).songs.size)
        assertEquals(0, parseSearch(obj("""{"result":{}}""")).songs.size)
    }

    @Test
    fun parseCovers_readsAlbumPicUrl() {
        val body = obj(
            """{"songs":[{"id":1,"album":{"picUrl":"https://p/a.jpg"}},{"id":2,"album":{}}]}""",
        )

        val covers = parseCovers(body)

        assertEquals(1, covers.size)
        assertEquals("https://p/a.jpg", covers["1"])
    }

    @Test
    fun parseSuggest_dedupesAndLimitsToEight() {
        val body = obj(
            """
            {"result":{"songs":[{"name":"夜航星"},{"name":"夜航船"}],
                       "artists":[{"name":"夜航星"}],
                       "albums":[{"name":"专辑A"}]}}
            """.trimIndent(),
        )

        val list = parseSuggest(body)

        assertEquals(listOf("夜航星", "夜航船", "专辑A"), list)
    }

    @Test
    fun qualityWords_roundTrip() {
        assertEquals("128k", AudioQuality.STANDARD.qualityWord)
        assertEquals("320k", AudioQuality.HIGH.qualityWord)
        assertEquals("flac", AudioQuality.FLAC.qualityWord)
        assertEquals("flac24bit", AudioQuality.FLAC_24BIT.qualityWord)
        assertEquals("master", AudioQuality.MASTER.qualityWord)

        // 解析服务会把 flac24bit 说成 hires（实测），必须认出来
        assertEquals(AudioQuality.FLAC_24BIT, SourceProtocol.qualityOf("hires", AudioQuality.FLAC))
        assertEquals(AudioQuality.FLAC, SourceProtocol.qualityOf("flac", AudioQuality.HIGH))
        assertEquals(AudioQuality.MASTER, SourceProtocol.qualityOf("master", AudioQuality.FLAC))
        assertEquals(AudioQuality.HIGH, SourceProtocol.qualityOf("unknown", AudioQuality.HIGH))
    }

    @Test
    fun downgradeLadder_endsAt128k() {
        assertTrue(AudioQuality.MASTER.downgradeLadder.last() == "128k")
        assertEquals(listOf("320k", "128k"), AudioQuality.HIGH.downgradeLadder)
    }

    @Test
    fun normalizeBase_acceptsAllTheFormsUserMayPaste() {
        assertEquals("https://c.wwwweb.top", SourceProtocol.normalizeBase("c.wwwweb.top"))
        assertEquals("https://c.wwwweb.top", SourceProtocol.normalizeBase("https://c.wwwweb.top/"))
        assertEquals("http://127.0.0.1:1101", SourceProtocol.normalizeBase("127.0.0.1:1101"))
        assertEquals("http://127.0.0.1:1101", SourceProtocol.normalizeBase("http://127.0.0.1:1101/api/v0/"))
        assertEquals("", SourceProtocol.normalizeBase("   "))
    }

    @Test
    fun errorPlaceholder_isRejected_asBugInOldProject() {
        // 解析服务出错时 data/url 里仍可能是这个「错误提示音」，绝不能当歌播
        assertTrue(SourceProtocol.isErrorPlaceholder("http://127.0.0.1:1101/api/v1/file/er/error.mp3?x=1"))
        assertTrue(SourceProtocol.isErrorPlaceholder(null))
        assertFalse(SourceProtocol.isErrorPlaceholder("http://m8.music.126.net/a.mp3"))
    }

    @Test
    fun platformMapping_coversBothBackends() {
        assertEquals("wyy", SourceProtocol.ikunPlatformOf(com.yieyu.core.domain.repository.MusicPlatform.NETEASE))
        assertEquals("wy", SourceProtocol.lxPlatformOf(com.yieyu.core.domain.repository.MusicPlatform.NETEASE))
        assertEquals("kugou", SourceProtocol.ikunPlatformOf(com.yieyu.core.domain.repository.MusicPlatform.KUGOU))
        assertEquals(null, SourceProtocol.ikunPlatformOf(com.yieyu.core.domain.repository.MusicPlatform.JOOX))
    }

    /**
     * ekey 判定：服务端「没加密」时也会把字段回出来，形态是空串或字符串 "null"。
     * 只判断非 null 会把正常的网易云也当成加密曲 —— 这是以前"放不了歌"的一个来源。
     */
    @Test
    fun hasEkey_treatsBlankAndLiteralNullAsNoEncryption() {
        assertFalse(SourceProtocol.hasEkey(null))
        assertFalse(SourceProtocol.hasEkey(""))
        assertFalse(SourceProtocol.hasEkey("   "))
        assertFalse(SourceProtocol.hasEkey("null"))
        assertFalse(SourceProtocol.hasEkey("NULL"))
        assertTrue(SourceProtocol.hasEkey("8a1b2c3d4e5f=="))
    }

    /** 每个平台认的 id 形态不同：酷狗要小写 hash，QQ 的 songmid 大小写敏感不能动 */
    @Test
    fun normalizeMusicId_matchesWhatEachPlatformExpects() {
        assertEquals("abcdef123456", MusicPlatform.KUGOU.normalizeMusicId("ABCDEF123456"))
        // songmid 大小写敏感：不许被转成小写
        assertEquals("0039MnYb0qxYhV", MusicPlatform.QQ.normalizeMusicId("0039MnYb0qxYhV"))
        assertEquals("1431292823", MusicPlatform.NETEASE.normalizeMusicId("1431292823"))
        assertEquals("1431292823", MusicPlatform.NETEASE.normalizeMusicId(" 1431292823 "))
    }

    /** 能力标记与 2026-12-11 匿名实测对齐：能搜/能解析如实标，未接入不假装 */
    @Test
    fun platformCapability_matchesMeasuredReality() {
        assertTrue(MusicPlatform.NETEASE.searchable)
        assertTrue(MusicPlatform.NETEASE.resolvable)
        assertTrue(MusicPlatform.KUWO.searchable)
        assertTrue(MusicPlatform.KUGOU.searchable)
        // QQ 正式搜索要登录，只有 smartbox 降级搜索
        assertEquals(
            com.yieyu.core.domain.repository.PlatformSearchLevel.DEGRADED,
            MusicPlatform.QQ.searchLevel,
        )
        // 哔哩无网关映射但 dash 音频流匿名直连可播；汽水 search/all 直搜，
        // 版权曲目匿名只有试听、被时长校验拦截不冒充全曲；
        // JOOX 已接入降级搜索+直连（大陆出口 code=-2 地区受限，
        // 需服务区网络+账号）；番茄（无 Web 面、滑块验证）未接入
        assertTrue(MusicPlatform.BILIBILI.searchable)
        assertFalse(MusicPlatform.BILIBILI.resolvable)
        assertTrue(MusicPlatform.BILIBILI.directPlay)
        assertTrue(MusicPlatform.JOOX.searchable)
        assertTrue(MusicPlatform.JOOX.directPlay)
        assertFalse(MusicPlatform.FANQIE.searchable)
        assertTrue(MusicPlatform.QISHUI.searchable)
        assertTrue(MusicPlatform.QISHUI.resolvable)
        assertTrue(MusicPlatform.QISHUI.directPlay)
        // QQ/酷狗网关实测 403，但直连通道已接通，文案如实标直连条件
        assertTrue(MusicPlatform.QQ.resolveBlocked)
        assertTrue(MusicPlatform.KUGOU.resolveBlocked)
        assertTrue(MusicPlatform.QQ.directPlay)
        assertTrue(MusicPlatform.KUGOU.directPlay)
        // 文案与实测逐字对齐：酷狗/哔哩匿名可播、QQ 需登录、
        // 汽水匿名试听被拦截、JOOX 需服务区网络+账号、番茄无 Web 面
        assertEquals("可搜索 · 免费曲目可直连播放（付费需 VIP 登录）", MusicPlatform.KUGOU.capabilityNote)
        assertEquals("降级搜索（信息不全）· 登录后可直连播放", MusicPlatform.QQ.capabilityNote)
        assertEquals("可搜索 · 部分曲目匿名仅试听，登录后直连完整版", MusicPlatform.QISHUI.capabilityNote)
        assertEquals("需服务区网络+账号：可搜索 · 可直连播放（大陆地区受限）", MusicPlatform.JOOX.capabilityNote)
        assertEquals("未接入（无 Web 面，滑块验证无匿名路径）", MusicPlatform.FANQIE.capabilityNote)
        assertEquals(
            "可搜索 · 可播放（视频音频流，支持多P；Hi-Res 需大会员登录）",
            MusicPlatform.BILIBILI.capabilityNote,
        )
    }

    /** 秒播梯子首批：有低档成功历史才对冲并行，否则与纯串行一致不加请求 */
    @Test
    fun ladderFirstBatch_hedgesOnlyWithLowerHistory() {
        val ladder = SourceProtocol.ladder(AudioQuality.MASTER, null)
        // 无历史：只发请求档
        assertEquals(listOf(AudioQuality.MASTER), SourceProtocol.ladderFirstBatch(ladder, null))
        // 历史低于请求档：请求档 + 历史档并行（请求档成功仍拿高音质）
        assertEquals(
            listOf(AudioQuality.MASTER, AudioQuality.HIGH),
            SourceProtocol.ladderFirstBatch(ladder, AudioQuality.HIGH.ordinal),
        )
        // 历史就是请求档：不重复发
        assertEquals(
            listOf(AudioQuality.MASTER),
            SourceProtocol.ladderFirstBatch(ladder, AudioQuality.MASTER.ordinal),
        )
        // 历史不在本梯子内（minQuality 抬高了下限）：只发请求档
        val floored = SourceProtocol.ladder(AudioQuality.FLAC, AudioQuality.HIGH)
        assertEquals(
            listOf(AudioQuality.FLAC),
            SourceProtocol.ladderFirstBatch(floored, AudioQuality.STANDARD.ordinal),
        )
        assertEquals(
            listOf(AudioQuality.FLAC, AudioQuality.HIGH),
            SourceProtocol.ladderFirstBatch(floored, AudioQuality.HIGH.ordinal),
        )
    }

    /** 信封形态判定：乐观复用缓存类型时，认错后端要能立刻发现 */
    @Test
    fun envelopeShapes_distinguishBackends() {
        val ikunOk = obj("""{"code":200,"url":"https://x/a.mp3","quality":"flac","message":"成功"}""")
        val ikunErr = obj("""{"code":500,"message":"WyServerError"}""")
        val lxOk = obj("""{"code":0,"data":"https://x/a.mp3","ext":{"qual":"flac"}}""")
        val lxList = obj("""{"code":0,"source":{"wy":{}}}""")
        val lxErr = obj("""{"code":500,"msg":"fail"}""")
        assertTrue(SourceProtocol.looksLikeIkunEnvelope(ikunOk))
        assertTrue(SourceProtocol.looksLikeIkunEnvelope(ikunErr))
        assertFalse(SourceProtocol.looksLikeLxEnvelope(ikunOk))
        assertFalse(SourceProtocol.looksLikeLxEnvelope(ikunErr))
        assertTrue(SourceProtocol.looksLikeLxEnvelope(lxOk))
        assertTrue(SourceProtocol.looksLikeLxEnvelope(lxList))
        assertTrue(SourceProtocol.looksLikeLxEnvelope(lxErr))
        assertFalse(SourceProtocol.looksLikeIkunEnvelope(lxOk))
        assertFalse(SourceProtocol.looksLikeIkunEnvelope(lxErr))
        // 两边都不像的极简响应：不误判成认错后端，走正常错误路径
        val bare = obj("""{"code":500}""")
        assertFalse(SourceProtocol.looksLikeIkunEnvelope(bare))
        assertFalse(SourceProtocol.looksLikeLxEnvelope(bare))
    }

    /** 远程配置只替没改过地址的人换默认服务，不许盖掉用户自建网关 */
    @Test
    fun effectiveBaseUrl_userCustomizedWinsOverRemote() {
        // 用户自建 + 远程下发：用用户的
        assertEquals(
            "https://my-gateway.example",
            SourceProtocol.effectiveBaseUrl(
                userBaseUrl = "https://my-gateway.example",
                userCustomized = true,
                remoteOverride = "https://remote.example",
            ),
        )
        // 没自定义 + 远程下发：跟远程热更新
        assertEquals(
            "https://remote.example",
            SourceProtocol.effectiveBaseUrl(
                userBaseUrl = "https://c.wwwweb.top",
                userCustomized = false,
                remoteOverride = "https://remote.example",
            ),
        )
        // 没自定义 + 远程没给/给空白：用默认
        assertEquals(
            "https://c.wwwweb.top",
            SourceProtocol.effectiveBaseUrl("https://c.wwwweb.top", false, null),
        )
        assertEquals(
            "https://c.wwwweb.top",
            SourceProtocol.effectiveBaseUrl("https://c.wwwweb.top", false, "  "),
        )
        // 自建 + 远程没给：用用户的
        assertEquals(
            "http://192.168.1.10:1101",
            SourceProtocol.effectiveBaseUrl("http://192.168.1.10:1101", true, null),
        )
    }

    /** 密钥与地址同优先级：远程密钥不发给用户自建网关 */
    @Test
    fun effectiveApiKey_userCustomizedWinsOverRemote() {
        assertEquals(
            "user-key",
            SourceProtocol.effectiveApiKey("user-key", userCustomized = true, remoteOverride = "remote-key"),
        )
        assertEquals(
            "remote-key",
            SourceProtocol.effectiveApiKey("default-key", userCustomized = false, remoteOverride = "remote-key"),
        )
        assertEquals(
            "default-key",
            SourceProtocol.effectiveApiKey("default-key", userCustomized = false, remoteOverride = null),
        )
        assertEquals(
            "default-key",
            SourceProtocol.effectiveApiKey("default-key", userCustomized = false, remoteOverride = ""),
        )
    }

    /** authst：用户自填卡密优先，空/空白回退 API_KEY（兼容旧配置），两边都空就是空串 */
    @Test
    fun authstValue_cardKeyWinsEmptyFallsBackToApiKey() {
        assertEquals(
            "test-card-123",
            SourceProtocol.authstValue(gatewayCardKey = "test-card-123", apiKey = "user-key"),
        )
        assertEquals(
            "user-key",
            SourceProtocol.authstValue(gatewayCardKey = "", apiKey = "user-key"),
        )
        assertEquals(
            "user-key",
            SourceProtocol.authstValue(gatewayCardKey = "  ", apiKey = " user-key "),
        )
        assertEquals("", SourceProtocol.authstValue(gatewayCardKey = "", apiKey = ""))
        // 卡密首尾空白清洗（粘贴带空格不该让鉴权莫名失败）
        assertEquals(
            "test-card-123",
            SourceProtocol.authstValue(gatewayCardKey = " test-card-123 ", apiKey = "user-key"),
        )
    }

    /**
     * detect 瞬时失败判定：连接重置等 IO 要重试，不能误判网关类型；
     * 鉴权/参数/非 JSON/证书错误是确定性答复，重试也没用。
     */
    @Test
    fun isTransientGatewayError_onlyForTransientIo() {
        // execute() 把 IOException 包成 503 并保留 cause
        assertTrue(
            SourceProtocol.isTransientGatewayError(
                SourceError(503, "连不上", java.net.SocketException("Connection reset")),
            ),
        )
        assertTrue(
            SourceProtocol.isTransientGatewayError(
                SourceError(503, "连不上", java.io.EOFException()),
            ),
        )
        assertTrue(
            SourceProtocol.isTransientGatewayError(
                SourceError(503, "连不上", java.net.SocketTimeoutException()),
            ),
        )
        // 服务端/反代回的 HTTP 503（无 cause）同样值得重试
        assertTrue(SourceProtocol.isTransientGatewayError(SourceError(503, "HTTP 503")))
        // 裸 IO 异常（未包装时）也认
        assertTrue(SourceProtocol.isTransientGatewayError(java.net.UnknownHostException("x")))
        // 确定性失败不重试
        assertFalse(SourceProtocol.isTransientGatewayError(SourceError(403, "卡密无效")))
        assertFalse(SourceProtocol.isTransientGatewayError(SourceError(400, "地址不合法")))
        assertFalse(SourceProtocol.isTransientGatewayError(SourceError(502, "不是 JSON")))
        assertFalse(
            SourceProtocol.isTransientGatewayError(
                SourceError(503, "连不上", javax.net.ssl.SSLHandshakeException("bad cert")),
            ),
        )
        assertFalse(SourceProtocol.isTransientGatewayError(null))
        assertFalse(SourceProtocol.isTransientGatewayError(IllegalArgumentException("x")))
    }

    /** detect 定型：命中才定型，没命中返回 null 交给重试/报错，不猜类型 */
    @Test
    fun detectKind_nullWhenNeitherProbeMatches() {
        val ikunErr = obj("""{"code":500,"message":"WyServerError"}""")
        val lxList = obj("""{"code":0,"source":{"wy":{}}}""")
        val lxErr = obj("""{"code":500,"msg":"fail"}""")
        assertEquals(ResolveKind.IKUN, SourceProtocol.detectKind(ikunErr, lxErr))
        assertEquals(ResolveKind.LX_SOURCE, SourceProtocol.detectKind(lxErr, lxList))
        // 两边都命中仍优先 IKUN（与串行探测时一致）
        assertEquals(ResolveKind.IKUN, SourceProtocol.detectKind(ikunErr, lxList))
        // 探针瞬时失败（body 为 null）不误判成某种类型
        assertEquals(null, SourceProtocol.detectKind(null, lxErr))
        assertEquals(null, SourceProtocol.detectKind(null, null))
        // 一边已命中时另一边失败不影响定型
        assertEquals(ResolveKind.IKUN, SourceProtocol.detectKind(ikunErr, null))
        assertEquals(ResolveKind.LX_SOURCE, SourceProtocol.detectKind(null, lxList))
    }

    /**
     * QQ/酷狗网关 403（卡密提示）必须给可操作出路：先引导去设置填
     * 网关卡密，再给登录直连/自定义源/换源三条路；其他平台保留服务端原话。
     */
    @Test
    fun gatewayForbiddenMessage_actionableForQqAndKugou() {
        for (platform in listOf(MusicPlatform.QQ, MusicPlatform.KUGOU)) {
            val message = SourceProtocol.gatewayForbiddenMessage(platform, "卡密无效或已过期")
            assertTrue(message, message.contains("设置 → 解析服务 → 网关卡密"))
            assertFalse(message, message.contains("没有卡密入口"))
            assertTrue(message, message.contains("登录直连"))
            assertTrue(message, message.contains("平台账号登录"))
            assertTrue(message, message.contains("自定义源"))
            assertTrue(message, message.contains("换源"))
            // 服务端原话保留，用户能对照
            assertTrue(message, message.contains("卡密无效或已过期"))
            assertTrue(message, message.contains(platform.label))
        }
        // 服务端没给提示时卡密入口与三条路照样给全
        val bare = SourceProtocol.gatewayForbiddenMessage(MusicPlatform.QQ, null)
        assertTrue(bare, bare.contains("设置 → 解析服务 → 网关卡密"))
        assertTrue(bare, bare.contains("登录直连") && bare.contains("自定义源") && bare.contains("换源"))
        assertFalse(bare, bare.contains("服务端提示"))
        // 其他平台 403 多半是自建网关密钥问题：原话直达，不套卡密文案
        assertEquals(
            "密钥不正确",
            SourceProtocol.gatewayForbiddenMessage(MusicPlatform.NETEASE, "密钥不正确"),
        )
        assertEquals(
            "解析服务拒绝了请求（鉴权失败）",
            SourceProtocol.gatewayForbiddenMessage(MusicPlatform.NETEASE, null),
        )
    }
}
