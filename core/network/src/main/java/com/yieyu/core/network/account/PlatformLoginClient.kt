package com.yieyu.core.network.account

import com.yieyu.core.domain.model.OnlinePlaylist
import com.yieyu.core.domain.repository.CredentialPurpose
import com.yieyu.core.domain.repository.CredentialUse
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlatformAccount
import com.yieyu.core.domain.repository.PlatformAccountRepository
import com.yieyu.core.domain.repository.PlatformLoginException
import com.yieyu.core.domain.repository.QrLoginSession
import com.yieyu.core.domain.repository.QrPollResult
import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.TextScan
import com.yieyu.core.network.source.PlatformHttp
import com.yieyu.core.network.source.SourceProtocol
import com.yieyu.core.network.source.bool
import com.yieyu.core.network.source.int
import com.yieyu.core.network.source.long
import com.yieyu.core.network.source.str
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 平台账号登录实现。 */
@Singleton
class PlatformLoginClient @Inject constructor(
    client: OkHttpClient,
    private val json: Json,
    private val store: PlatformAccountStore,
) : PlatformAccountRepository {

    /** 登录请求不自动跟重定向：Set-Cookie 与 Location 都要逐跳自己拿 */
    private val client: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    override val accounts: StateFlow<Map<MusicPlatform, PlatformAccount>> = store.accounts

    override val credentialUses: StateFlow<Map<MusicPlatform, CredentialUse>> =
        store.credentialUses

    override fun credentialUse(platform: MusicPlatform): CredentialUse =
        store.credentialUse(platform)

    override fun setCredentialUse(platform: MusicPlatform, use: CredentialUse) =
        store.setCredentialUse(platform, use)

    // ---------------------------------------------------------------- 跳转登录

    override fun webLoginUrl(platform: MusicPlatform): String? = when (platform) {
        MusicPlatform.NETEASE -> SensitiveStrings.neteaseLoginHash
        MusicPlatform.QQ -> SensitiveStrings.yQqNRyqqProfileLike
        MusicPlatform.KUGOU -> SensitiveStrings.kugouOrigin
        MusicPlatform.KUWO -> SensitiveStrings.kuwoOrigin
        MusicPlatform.JOOX -> SensitiveStrings.jooxOriginSlash
        MusicPlatform.BILIBILI -> SensitiveStrings.passportBilibiliLogin
        MusicPlatform.QISHUI, MusicPlatform.FANQIE -> null
    }

    override fun webLoginDomains(platform: MusicPlatform): List<String> = when (platform) {
        MusicPlatform.NETEASE -> listOf(
            SensitiveStrings.neteaseHost, SensitiveStrings.neteaseRegHost,
            SensitiveStrings.neteaseIdHost, SensitiveStrings.netease126HostSuffix,
        )
        MusicPlatform.QQ -> listOf(
            SensitiveStrings.qqHostSuffix, SensitiveStrings.weixinOpenHost,
            SensitiveStrings.weixinWxHost,
        )
        MusicPlatform.KUGOU -> listOf("kugou.com")
        MusicPlatform.KUWO -> listOf(SensitiveStrings.kuwoHostSuffix)
        MusicPlatform.JOOX -> listOf(SensitiveStrings.jooxHostSuffix)
        MusicPlatform.BILIBILI -> listOf(SensitiveStrings.bilibiliHostSuffix, SensitiveStrings.bilibiliHdslbHostSuffix)
        MusicPlatform.QISHUI, MusicPlatform.FANQIE -> emptyList()
    }

    override fun hasLoginCookie(platform: MusicPlatform, cookieHeader: String): Boolean =
        PlatformAccountStore.hasLoginCookie(platform, cookieHeader)

    override suspend fun completeWebLogin(
        platform: MusicPlatform,
        cookieHeader: String,
    ): PlatformAccount {
        cookieHeader.takeIf { hasLoginCookie(platform, it) }
            ?: throw PlatformLoginException(
                "还没检测到${platform.label}登录状态，请在官方页面完成登录后再点完成",
            )
        var cookie = CookieHeaders.format(CookieHeaders.parse(cookieHeader))
        val extras = mutableMapOf<String, String>()
        when (platform) {
            MusicPlatform.NETEASE -> cookie = withNeteaseFingerprint(cookie)
            MusicPlatform.QQ -> CookieHeaders.value(cookie, "uin")
                ?.removePrefix("o")?.takeIf { it.isNotEmpty() }
                ?.let { extras["uin"] = it }
            else -> Unit
        }
        store.save(platform, cookie, nickname = null, extras = extras)
        // 探一次昵称/uid，探不到不影响登录成功（状态以关键 cookie 为准）
        runCatching { refreshAccount(platform) }
        return store.account(platform)
    }

    // ---------------------------------------------------------------- 扫码登录

    override suspend fun startQrLogin(platform: MusicPlatform): QrLoginSession = when (platform) {
        MusicPlatform.BILIBILI -> startBilibiliQr()
        MusicPlatform.NETEASE -> startNeteaseQr()
        MusicPlatform.KUGOU -> startKugouQr()
        MusicPlatform.QISHUI -> startQishuiQr()
        MusicPlatform.QQ -> startQqQr()
        else -> throw PlatformLoginException("${platform.label}不支持扫码登录")
    }

    override suspend fun pollQrLogin(session: QrLoginSession): QrPollResult = try {
        when (session.platform) {
            MusicPlatform.BILIBILI -> pollBilibiliQr(session)
            MusicPlatform.NETEASE -> pollNeteaseQr(session)
            MusicPlatform.KUGOU -> pollKugouQr(session)
            MusicPlatform.QISHUI -> pollQishuiQr(session)
            MusicPlatform.QQ -> pollQqQr(session)
            else -> QrPollResult.Failed("该平台不支持扫码登录")
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: PlatformLoginException) {
        QrPollResult.Failed(e.message ?: "扫码登录失败")
    } catch (e: Exception) {
        QrPollResult.Failed("网络错误，扫码状态没查到（可继续等待或刷新二维码）")
    }

    private suspend fun startBilibiliQr(): QrLoginSession {
        val root = getJson(
            SensitiveStrings.passportBilibiliPassportLoginWebQrcodeGenerate,
            MusicPlatform.BILIBILI,
        )
        val data = root?.get("data") as? JsonObject
        val (url, key) = listOf(data?.str("url"), data?.str("qrcode_key"))
            .nonBlankPairOrThrow("哔哩哔哩二维码生成失败，请稍后重试")
        return QrLoginSession(MusicPlatform.BILIBILI, url, null, key)
    }

    private suspend fun pollBilibiliQr(session: QrLoginSession): QrPollResult {
        val resp = raw(
            "GET",
            SensitiveStrings.passportBilibiliPassportLoginWebQrcodePoll +
                "?qrcode_key=${PlatformHttp.encode(session.token)}",
            headers = mapOf("Referer" to SensitiveStrings.bilibiliOrigin),
        )
        val data = parseJson(resp.text)?.get("data") as? JsonObject
            ?: return QrPollResult.Failed("哔哩哔哩扫码状态返回异常")
        return when (data.int("code")) {
            86101 -> QrPollResult.Waiting
            86090 -> QrPollResult.Scanned
            86038 -> QrPollResult.Expired
            0 -> {
                val cookie = CookieHeaders.merge(null, resp.setCookies)
                    .takeIf { hasLoginCookie(MusicPlatform.BILIBILI, it) }
                    ?: return QrPollResult.Failed(
                        "哔哩哔哩已确认，但没拿到登录 cookie，请重试",
                    )
                store.save(MusicPlatform.BILIBILI, cookie, nickname = null)
                runCatching { refreshAccount(MusicPlatform.BILIBILI) }
                QrPollResult.Success(store.account(MusicPlatform.BILIBILI))
            }
            else -> QrPollResult.Failed("哔哩哔哩扫码状态异常（code=${data.int("code")}）")
        }
    }

    private suspend fun startNeteaseQr(): QrLoginSession {
        // type=3 是新接口；旧 weapi type=1 会触发 -462 人机验证
        val resp = raw(
            "POST",
            "${SensitiveStrings.interfaceMusic163LoginQrcodeUnikey}?type=3",
            headers = mapOf("Referer" to SensitiveStrings.neteaseOriginSlash),
            body = "",
            contentType = "application/x-www-form-urlencoded",
        )
        val root = parseJson(resp.text)
        val unikey = root?.str("unikey").nonBlankOrThrow(
            "网易云二维码生成失败（code=${root?.int("code")}），请稍后重试",
        )
        return QrLoginSession(
            platform = MusicPlatform.NETEASE,
            qrContent = "${SensitiveStrings.neteaseLoginPage}?codekey=$unikey",
            qrPng = null,
            token = unikey,
            extra = mapOf("cookie" to CookieHeaders.merge(null, resp.setCookies)),
        )
    }

    private suspend fun pollNeteaseQr(session: QrLoginSession): QrPollResult {
        val resp = raw(
            "GET",
            SensitiveStrings.interfaceMusic163LoginQrcodeClientLogin +
                "?key=${PlatformHttp.encode(session.token)}&type=3",
            headers = buildMap {
                put("Referer", SensitiveStrings.neteaseOriginSlash)
                session.extra["cookie"]?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
            },
        )
        val root = parseJson(resp.text) ?: return QrPollResult.Failed("网易云扫码状态返回异常")
        return when (root.int("code")) {
            800 -> QrPollResult.Expired
            801 -> QrPollResult.Waiting
            802 -> QrPollResult.Scanned
            803 -> {
                val cookie = withNeteaseFingerprint(
                    CookieHeaders.merge(session.extra["cookie"], resp.setCookies),
                )
                cookie.takeIf { hasLoginCookie(MusicPlatform.NETEASE, it) }
                    ?: return QrPollResult.Failed(
                        "网易云已确认，但没拿到登录 cookie，请重试",
                    )
                store.save(
                    MusicPlatform.NETEASE,
                    cookie,
                    nickname = root.str("nickname"),
                )
                runCatching { refreshAccount(MusicPlatform.NETEASE) }
                QrPollResult.Success(store.account(MusicPlatform.NETEASE))
            }
            else -> QrPollResult.Failed("网易云扫码状态异常（code=${root.int("code")}）")
        }
    }

    private suspend fun startKugouQr(): QrLoginSession {
        val params = kugouSignedParams()
        val root = getJson(
            "${SensitiveStrings.loginUserKugouQrcode}?${queryOf(params)}",
            MusicPlatform.KUGOU,
        )
        val data = root?.get("data") as? JsonObject
        val qr = (data?.str("qrcode") ?: data?.str("url")).nonBlankOrThrow(
            "酷狗二维码生成被服务端拒绝（error_code=${root?.int("error_code")}），" +
                "可改用跳转登录",
        )
        return QrLoginSession(
            platform = MusicPlatform.KUGOU,
            qrContent = qr,
            qrPng = null,
            token = data?.str("qrcode_id") ?: qr,
            extra = params,
        )
    }

    private suspend fun pollKugouQr(session: QrLoginSession): QrPollResult {
        val params = kugouSignedParams(session.extra) + ("qrcode" to session.token)
        val root = getJson(
            "${SensitiveStrings.loginUserKugouGetUserinfoQrcode}?${queryOf(params)}",
            MusicPlatform.KUGOU,
        ) ?: return QrPollResult.Failed("酷狗扫码状态返回异常")
        val data = root["data"] as? JsonObject
        // status: 0 过期 / 1 等待 / 2 待确认 / 4 成功（顶层与 data 内都见过）
        return when (data?.int("status") ?: root.int("status")) {
            1 -> QrPollResult.Waiting
            2 -> QrPollResult.Scanned
            0 -> QrPollResult.Expired
            4 -> {
                val (token, userid) = listOf(
                    data?.str("token"),
                    data?.str("userid") ?: data?.long("userid")?.toString(),
                ).nonBlankPairOrNull()
                    ?: return QrPollResult.Failed(
                        "酷狗已确认，但没拿到 token，请改用跳转登录",
                    )
                val cookie = CookieHeaders.format(
                    mapOf("token" to token, "userid" to userid),
                )
                store.save(
                    MusicPlatform.KUGOU,
                    cookie,
                    nickname = data?.str("nickname"),
                    extras = mapOf("userid" to userid),
                )
                QrPollResult.Success(store.account(MusicPlatform.KUGOU))
            }
            else -> QrPollResult.Failed(
                "酷狗扫码状态异常（error_code=${root.int("error_code")}）",
            )
        }
    }

    /** 汽水 passport 公共参数（PC 端形态，2026-12-11 逐项二分实测）：只带 aid。 */
    private fun qishuiPassportQuery(): String = queryOf(
        linkedMapOf(
            "aid" to "386088",
            "version_code" to "3.5.2",
            "device_platform" to "PC",
            "is_from_ttaccountsdk" to "1",
            "is_new_login" to "1",
        ),
    )

    private suspend fun startQishuiQr(): QrLoginSession {
        val resp = raw(
            "GET",
            "${SensitiveStrings.qishuiPassportWebGetQrcode}?${qishuiPassportQuery()}" +
                "&next=${PlatformHttp.encode(QISHUI_PASSPORT_NEXT)}" +
                "&need_logo=false&need_short_url=false",
        )
        resp.code.takeIf { it in 200..299 }
            ?: throw PlatformLoginException(
                "汽水二维码生成失败（HTTP ${resp.code}），请稍后重试",
            )
        val data = parseJson(resp.text)?.get("data") as? JsonObject
        val errorCode = data?.int("error_code")
        // 二维码内容用服务端下发的 qrcode_index_url 原样（官方扫码地址）；
        // data.qrcode 是 base64 PNG，不当文本编码
        val qr = data?.str("qrcode_index_url")?.takeIf { it.isNotBlank() }
        val token = data?.str("token")?.takeIf { it.isNotBlank() }
        val (qrContent, qrToken) = listOf(qr, token).nonBlankPairOrNull()
            ?: throw PlatformLoginException(
                "汽水扫码被服务端拒绝" +
                    errorCode?.let { "（error_code=$it）" }.orEmpty() +
                    (data?.str("description")?.takeIf { it.isNotBlank() }
                        ?.let { "：$it" } ?: "，请稍后重试"),
            )
        return QrLoginSession(
            platform = MusicPlatform.QISHUI,
            qrContent = qrContent,
            qrPng = null,
            token = qrToken,
            extra = mapOf(
                // passport_csrf_token 等会话 cookie 必须带到轮询/确认收尾
                "cookie" to CookieHeaders.merge(null, resp.setCookies),
                "is_frontier" to (data?.bool("is_frontier") ?: false).toString(),
            ),
        )
    }

    private suspend fun pollQishuiQr(session: QrLoginSession): QrPollResult {
        val body = queryOf(
            linkedMapOf(
                "need_logo" to "false",
                "need_short_url" to "false",
                "is_frontier" to (session.extra["is_frontier"] ?: "false"),
                "token" to session.token,
                "is_new_login" to "1",
                "next" to QISHUI_PASSPORT_NEXT,
            ),
        )
        val resp = raw(
            "POST",
            "${SensitiveStrings.qishuiPassportWebCheckQrconnect}?${qishuiPassportQuery()}",
            headers = buildMap {
                session.extra["cookie"]?.takeIf { it.isNotBlank() }
                    ?.let { put("Cookie", it) }
                put(SensitiveStrings.qishuiStubHeader, md5Hex(body).uppercase())
            },
            body = body,
            contentType = "application/x-www-form-urlencoded",
        )
        val data = parseJson(resp.text)?.get("data") as? JsonObject
            ?: return QrPollResult.Failed("汽水扫码状态返回异常")
        val errorCode = data.int("error_code")
        val status = data.str("status") ?: data.int("status")?.toString()
        return when (qishuiQrState(errorCode, status, data.bool("logged_in") == true)) {
            QishuiQrState.WAITING, QishuiQrState.RATE_LIMITED -> QrPollResult.Waiting
            QishuiQrState.SCANNED -> QrPollResult.Scanned
            QishuiQrState.EXPIRED -> QrPollResult.Expired
            QishuiQrState.SECOND_VERIFY -> QrPollResult.Failed(
                "汽水要求二次验证（error_code=2046），本 App 不绕过验证；" +
                    "请先在汽水/抖音 App 内完成验证，再重新扫码",
            )
            QishuiQrState.FAILED -> QrPollResult.Failed(
                "汽水扫码被拒绝（error_code=$errorCode）" +
                    (data.str("description")?.takeIf { it.isNotBlank() }
                        ?.let { "：$it" } ?: ""),
            )
            QishuiQrState.CONFIRMED -> finishQishuiQr(session, data, resp.setCookies)
        }
    }

    /** 确认收尾：登录态可能在响应体（session_cookie/sessionid）、本次 Set-Cookie，
     * 或要跟着 redirect_url 走一跳才下发。 */
    private suspend fun finishQishuiQr(
        session: QrLoginSession,
        data: JsonObject,
        setCookies: List<String>,
    ): QrPollResult {
        var cookie = CookieHeaders.merge(session.extra["cookie"], setCookies)
        val bodyParts = listOfNotNull(
            data.str("session_cookie"),
            data.str("cookie"),
            data.str("sessionid")?.let { "sessionid=$it" },
            (data["auth"] as? JsonObject)?.str("sessionid")?.let { "sessionid=$it" },
        )
        cookie = CookieHeaders.merge(cookie, bodyParts)
        var redirect = data.str("redirect_url")?.takeIf { it.isNotBlank() }
        var hops = 0
        while (!hasLoginCookie(MusicPlatform.QISHUI, cookie) &&
            redirect != null && hops < 3
        ) {
            val target = redirect
            if (!isQishuiHttpsUrl(target)) break
            val resp = raw(
                "GET",
                target,
                headers = mapOf("Cookie" to cookie),
            )
            cookie = CookieHeaders.merge(cookie, resp.setCookies)
            redirect = resp.header("Location")?.takeIf { it.isNotBlank() }
            hops++
        }
        cookie.takeIf { hasLoginCookie(MusicPlatform.QISHUI, it) }
            ?: return QrPollResult.Failed(
                "汽水已确认，但没拿到登录 cookie，请重新扫码",
            )
        store.save(MusicPlatform.QISHUI, cookie, nickname = null)
        return QrPollResult.Success(store.account(MusicPlatform.QISHUI))
    }

    private fun isQishuiHttpsUrl(url: String): Boolean {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            (host == SensitiveStrings.qishuiHostSuffix || host.endsWith(SensitiveStrings.qishuiHostDotSuffix))
    }

    private suspend fun startQqQr(): QrLoginSession {
        val resp = raw(
            "GET",
            "${SensitiveStrings.sslPtlogin2QqPtqrshow}?appid=716027609&e=2&l=M&s=3&d=72&v=4" +
                "&t=${System.currentTimeMillis() / 1000.0}&daid=383&pt_3rd_aid=100497308",
            headers = mapOf("Referer" to SensitiveStrings.qqOrigin),
        )
        val sig = CookieHeaders.value(
            CookieHeaders.merge(null, resp.setCookies), SensitiveStrings.qqQrsigField,
        )?.takeIf { resp.code == 200 && resp.body.isNotEmpty() && it.isNotBlank() }
            ?: throw PlatformLoginException(
                "QQ 二维码生成失败（HTTP ${resp.code}），可改用跳转登录",
            )
        return QrLoginSession(MusicPlatform.QQ, null, resp.body, sig)
    }

    private suspend fun pollQqQr(session: QrLoginSession): QrPollResult {
        val resp = raw(
            "GET",
            SensitiveStrings.sslPtlogin2QqPtqrlogin +
                "?u1=${PlatformHttp.encode("https://graph.qq.com/oauth2.0/login_jump")}" +
                "&ptqrtoken=${hash33(session.token)}&ptredirect=0&h=1&t=1&g=1&from_ui=1" +
                "&ptlang=2052&action=0-0-${System.currentTimeMillis()}" +
                "&js_ver=23111510&js_type=1&login_sig=&pt_uistyle=40" +
                "&aid=716027609&daid=383&pt_3rd_aid=100497308",
            headers = mapOf(
                "Referer" to SensitiveStrings.qqOrigin,
                "Cookie" to SensitiveStrings.qqQrsigField + "=" + session.token,
            ),
        )
        val parsed = parsePtuiCallback(resp.text)
            ?: return QrPollResult.Failed("QQ 扫码状态返回异常")
        return when (parsed.code) {
            "66" -> QrPollResult.Waiting
            "67" -> QrPollResult.Scanned
            "65" -> QrPollResult.Expired
            "0" -> finishQqLogin(parsed)
            else -> QrPollResult.Failed("QQ 扫码失败：${parsed.message.ifBlank { "code=${parsed.code}" }}")
        }
    }

    /** ptlogin 成功后：check_sig 拿 p_skey → OAuth 换 code → musicu 换 musickey */
    private suspend fun finishQqLogin(parsed: PtuiResult): QrPollResult {
        parsed.url.takeIf { it.isNotBlank() }
            ?: return QrPollResult.Failed("QQ 登录回调缺少跳转地址")
        val sigResp = raw("GET", parsed.url, headers = mapOf("Referer" to SensitiveStrings.qqOrigin))
        var cookie = CookieHeaders.merge(null, sigResp.setCookies)
        val authResp = raw(
            "GET",
            "${SensitiveStrings.graphQqOauth20Authorize}?response_type=code" +
                "&client_id=100497308" +
                "&redirect_uri=${PlatformHttp.encode(SensitiveStrings.qqOrigin + "portal/wx_redirect.html?login_type=1&surl=" + SensitiveStrings.qqOrigin)}" +
                "&state=state&display=pc&scope=get_user_info,get_app_friends",
            headers = mapOf("Referer" to SensitiveStrings.qqOrigin, "Cookie" to cookie),
        )
        cookie = CookieHeaders.merge(cookie, authResp.setCookies)
        val location = authResp.header("Location")
            ?: return QrPollResult.Failed("QQ OAuth 没返回授权码，可改用跳转登录")
        val code = TextScan.queryParamValue(location, "code") { it != '&' }
            ?: return QrPollResult.Failed("QQ OAuth 授权码解析失败，可改用跳转登录")
        val musicu = raw(
            "POST",
            SensitiveStrings.uYQqMusicu,
            headers = mapOf("Referer" to SensitiveStrings.qqOrigin, "Cookie" to cookie),
            body = """{"comm":{"ct":24,"cv":0},"${SensitiveStrings.qqReq0Field}":{"module":"QQConnectLogin.LoginServer",""" +
                """"method":"QQLogin","param":{"code":"$code"}}}""",
            contentType = "application/json; charset=utf-8",
        )
        val data = (parseJson(musicu.text)?.get(SensitiveStrings.qqReq0Field) as? JsonObject)
            ?.get("data") as? JsonObject
        val (musickey, uin) = listOf(
            data?.str("musickey"),
            data?.str("musicid") ?: data?.long("musicid")?.toString()
                ?: CookieHeaders.value(cookie, "uin")?.removePrefix("o"),
        ).nonBlankPairOrNull()
            ?: return QrPollResult.Failed(
                "QQ 已扫码，但换 musickey 失败，可改用跳转登录",
            )
        val loginCookie = CookieHeaders.format(
            CookieHeaders.parse(cookie) + mapOf(
                "uin" to "o$uin",
                SensitiveStrings.qqQmKeystField to musickey,
                SensitiveStrings.qqMusicKeyField to musickey,
            ),
        )
        store.save(
            MusicPlatform.QQ,
            loginCookie,
            nickname = parsed.nickname.takeIf { it.isNotBlank() },
            extras = mapOf("uin" to uin),
        )
        return QrPollResult.Success(store.account(MusicPlatform.QQ))
    }

    // ---------------------------------------------------------------- 探活 / 歌单

    override suspend fun refreshAccount(platform: MusicPlatform): PlatformAccount {
        val cookie = store.cookie(platform) ?: return store.account(platform)
        try {
            when (platform) {
                MusicPlatform.NETEASE -> {
                    val root = getJson(
                        SensitiveStrings.music163NuserAccountGet,
                        platform,
                        headers = mapOf(
                            "Referer" to SensitiveStrings.neteaseOriginSlash,
                            "Cookie" to withNeteaseFingerprint(cookie),
                        ),
                    )
                    val profile = root?.get("profile") as? JsonObject
                    val account = root?.get("account") as? JsonObject
                    when {
                        profile != null -> store.updateProfile(
                            platform,
                            nickname = profile.str("nickname"),
                            extras = mapOfNotNull(
                                "uid" to (profile.long("userId")?.toString()
                                    ?: account?.long("id")?.toString()),
                            ),
                        )
                        root?.int("code") == 200 -> store.markExpired(platform)
                        else -> Unit // 风控/异常不误判过期
                    }
                }
                MusicPlatform.BILIBILI -> {
                    val root = getJson(
                        SensitiveStrings.bilibiliWebInterfaceNav,
                        platform,
                        headers = mapOf(
                            "Referer" to SensitiveStrings.bilibiliOrigin,
                            "Cookie" to cookie,
                        ),
                    )
                    val data = root?.get("data") as? JsonObject
                    when {
                        data?.get("isLogin")?.toString() == "true" ->
                            store.updateProfile(platform, nickname = data.str("uname"))
                        data?.get("isLogin")?.toString() == "false" ->
                            store.markExpired(platform)
                        else -> Unit
                    }
                }
                MusicPlatform.QQ -> {
                    val uin = store.extra(platform, "uin")
                        ?: CookieHeaders.value(cookie, "uin")?.removePrefix("o")
                    uin?.takeIf { it.isNotBlank() }?.let { uinValue ->
                        val root = getJson(
                            SensitiveStrings.cYQqRscFcgiGetProfileHomepage +
                                "?format=json&inCharset=utf8&outCharset=utf-8&notice=0" +
                                "&platform=yqq.json&needNewCode=0&cid=205360838&ct=20" +
                                "&userid=$uinValue&reqfrom=1&reqtype=0",
                            platform,
                            headers = mapOf(
                                "Referer" to SensitiveStrings.qqOrigin,
                                "Cookie" to cookie,
                            ),
                        )
                        val nick = ((root?.get("data") as? JsonObject)
                            ?.get("creator") as? JsonObject)?.str("nick")
                        nick?.takeIf { it.isNotBlank() }?.let {
                            store.updateProfile(platform, nickname = it)
                        }
                        // QQ 探活接口语义不稳，只回填昵称，不据此判过期
                    }
                }
                else -> Unit // 酷狗/酷我/汽水/JOOX 无稳定轻量探活接口，不误判
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // 网络失败保持原状态
        }
        return store.account(platform)
    }

    override suspend fun logout(platform: MusicPlatform) {
        store.clear(platform)
    }

    override suspend fun myPlaylists(platform: MusicPlatform): List<OnlinePlaylist> =
        when (platform) {
            MusicPlatform.NETEASE -> neteaseMyPlaylists()
            MusicPlatform.QQ -> qqMyPlaylists()
            MusicPlatform.KUGOU -> kugouMyPlaylists()
            MusicPlatform.KUWO -> kuwoMyPlaylists()
            MusicPlatform.BILIBILI -> bilibiliMyPlaylists()
            else -> throw PlatformLoginException("${platform.label}暂不支持同步个人歌单")
        }

    private fun loggedInCookie(platform: MusicPlatform): String {
        store.account(platform).takeIf { it.isLoggedIn }
            ?: throw PlatformLoginException("还没登录${platform.label}")
        // 同步歌单只用被允许同步的凭据：用途关掉如实报错，不偷偷用
        return store.cookieForPurpose(platform, CredentialPurpose.SYNC_PLAYLISTS)
            ?: throw PlatformLoginException(
                "${platform.label}凭据用途「仅同步歌单」已关（设置→平台账号），打开后才能同步",
            )
    }

    /** QQ 个人歌单：fcg_user_created_diss（自建，
     * 含「我喜欢」）+ profile homepage 的 mydiss（收藏）。 */
    private suspend fun qqMyPlaylists(): List<OnlinePlaylist> {
        val cookie = loggedInCookie(MusicPlatform.QQ)
        val uin = store.extra(MusicPlatform.QQ, "uin")
            ?: CookieHeaders.value(cookie, "uin")?.removePrefix("o")
            ?: throw PlatformLoginException("没拿到 QQ 账号 id，登录可能已过期，请重新登录")
        val headers = mapOf("Referer" to SensitiveStrings.qqOrigin, "Cookie" to cookie)
        val created = getJson(
            SensitiveStrings.cYQqRscFcgiUserCreatedDiss +
                "?hostuin=$uin&sin=0&size=100&format=json&inCharset=utf8&outCharset=utf-8" +
                "&notice=0&platform=yqq.json&needNewCode=0&cid=205360838&ct=20&reqfrom=1",
            MusicPlatform.QQ,
            headers = headers,
        )
        val playlists = parseQqMyPlaylists(created).toMutableList()
        // 收藏歌单在 profile 页；拉不到不拖垮自建列表
        runCatching {
            val profile = getJson(
                SensitiveStrings.cYQqRscFcgiGetProfileHomepage +
                    "?format=json&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq.json" +
                    "&needNewCode=0&cid=205360838&ct=20&userid=$uin&reqfrom=1&reqtype=0",
                MusicPlatform.QQ,
                headers = headers,
            )
            playlists += parseQqProfilePlaylists(profile)
        }
        return playlists.distinctBy { it.id }.takeIf { it.isNotEmpty() }
            ?: throw PlatformLoginException(
                "QQ 个人歌单没拉到（code=${created?.int("code")}），登录可能已过期，请重新登录",
            )
    }

    /** 酷狗个人歌单：gateway 云歌单 get_all_list（签名协议）。匿名实测 error_code=20010；
     * 带 userid+token 待真机验证，服务端拒绝时把 error_code 如实给用户。 */
    private suspend fun kugouMyPlaylists(): List<OnlinePlaylist> {
        val cookie = loggedInCookie(MusicPlatform.KUGOU)
        val (userid, token) = listOf(
            store.extra(MusicPlatform.KUGOU, "userid")
                ?: CookieHeaders.value(cookie, "userid"),
            CookieHeaders.value(cookie, "token"),
        ).nonBlankPairOrThrow(
            "酷狗登录信息不完整（缺 userid/token），请重新登录（扫码登录信息最全）",
        )
        val root = getJson(
            com.yieyu.core.network.source.KugouGateway.signedUrl(
                SensitiveStrings.kugouGetAllList, userid, token,
            ),
            MusicPlatform.KUGOU,
            headers = com.yieyu.core.network.source.KugouGateway.HEADERS,
        )
        return parseKugouMyPlaylists(root)
            ?: throw PlatformLoginException(
                "酷狗个人歌单被服务端拒绝（error_code=${root?.int("error_code")}），" +
                    "登录可能已过期或触发风控",
            )
    }

    /** 酷我个人歌单：www.kuwo.cn api 需要 csrf 头（值=kw_token cookie）。 */
    private suspend fun kuwoMyPlaylists(): List<OnlinePlaylist> {
        val cookie = loggedInCookie(MusicPlatform.KUWO)
        val csrf = CookieHeaders.value(cookie, "kw_token")
        val root = getJson(
            "${SensitiveStrings.kuwoPlaylistMyPlayList}?pn=1&rn=100&httpsStatus=1",
            MusicPlatform.KUWO,
            headers = buildMap {
                put("Referer", SensitiveStrings.kuwoOrigin)
                put("Cookie", cookie)
                csrf?.takeIf { it.isNotBlank() }?.let { put("csrf", it) }
            },
        )
        return parseKuwoMyPlaylists(root)
            ?: throw PlatformLoginException(
                "酷我个人歌单没拉到（${root?.str("message") ?: "接口返回异常"}），" +
                    "登录可能已过期，请重新登录",
            )
    }

    /** 哔哩收藏夹：nav 拿 mid → created/list-all（自建，
     * 含默认收藏夹）+ collected/list（收藏的别人的收藏夹，分页）。 */
    private suspend fun bilibiliMyPlaylists(): List<OnlinePlaylist> {
        val cookie = loggedInCookie(MusicPlatform.BILIBILI)
        val headers = mapOf("Referer" to SensitiveStrings.spaceBilibili, "Cookie" to cookie)
        // mid 候选：存档优先，缺了走 nav 接口并回填存档
        val mid = store.extra(MusicPlatform.BILIBILI, "mid")
            ?.takeIf { it.isNotBlank() }
            ?: run {
                val nav = getJson(
                    SensitiveStrings.bilibiliWebInterfaceNav,
                    MusicPlatform.BILIBILI,
                    headers = headers,
                )
                val data = nav?.get("data") as? JsonObject
                data?.long("mid")?.toString()?.takeIf { it.isNotBlank() }
                    ?.also { midValue ->
                        store.updateProfile(
                            MusicPlatform.BILIBILI,
                            nickname = data?.str("uname"),
                            extras = mapOf("mid" to midValue),
                        )
                    }
            }
            ?: throw PlatformLoginException(
                "没拿到哔哩账号 id，登录可能已过期，请重新登录",
            )
        val root = getJson(
            "${SensitiveStrings.bilibiliFavFolderCreatedListAll}?up_mid=$mid",
            MusicPlatform.BILIBILI,
            headers = headers,
        )
        root?.int("code")?.takeIf { it != 0 }?.let { code ->
            throw PlatformLoginException(
                "哔哩收藏夹拉取被拒绝（code=$code），登录可能已过期",
            )
        }
        val playlists = parseBilibiliFavFolders(root).toMutableList()
        // 收藏的收藏夹：collected/list 分页（ps=20，has_more 推进，上限 10 页防死循环）
        runCatching {
            var pn = 1
            var morePages = true
            while (morePages && pn <= 10) {
                val collected = getJson(
                    SensitiveStrings.bilibiliFavFolderCollectedList +
                        "?pn=$pn&ps=20&up_mid=$mid&platform=web",
                    MusicPlatform.BILIBILI,
                    headers = headers,
                )
                val codeOk = (collected?.int("code") ?: 0) == 0
                // code 非 0 的页按空页处理不入列，与原 break 口径一致
                val page = parseBilibiliCollectedFolders(
                    collected?.takeIf { codeOk },
                )
                playlists += page
                val hasMore = ((collected?.get("data") as? JsonObject)
                    ?.get("has_more") as? kotlinx.serialization.json.JsonPrimitive)
                    ?.content == "true"
                morePages = codeOk && page.isNotEmpty() && hasMore
                pn++
            }
        }.onFailure { e ->
            (e as? kotlinx.coroutines.CancellationException)?.let { throw it }
        }
        return playlists.distinctBy { it.id }
    }

    private suspend fun neteaseMyPlaylists(): List<OnlinePlaylist> {
        val cookie = loggedInCookie(MusicPlatform.NETEASE)
        val uid = store.extra(MusicPlatform.NETEASE, "uid")
            ?.takeIf { it.isNotBlank() }
            ?: run {
                refreshAccount(MusicPlatform.NETEASE)
                store.extra(MusicPlatform.NETEASE, "uid")
                    ?.takeIf { it.isNotBlank() }
            }
            ?: throw PlatformLoginException(
                "没拿到网易云账号 id，登录可能已过期，请重新登录",
            )
        val root = getJson(
            "${SensitiveStrings.music163UserPlaylist}?uid=$uid&limit=100&offset=0",
            MusicPlatform.NETEASE,
            headers = mapOf(
                "Referer" to SensitiveStrings.neteaseOriginSlash,
                "Cookie" to withNeteaseFingerprint(cookie),
            ),
        ) ?: throw PlatformLoginException("网易云歌单接口返回异常")
        root.int("code")?.takeIf { it != 200 }?.let { code ->
            throw PlatformLoginException(
                "网易云歌单拉取失败（code=$code），登录可能已过期",
            )
        }
        return parseNeteaseMyPlaylists(root)
    }

    // ---------------------------------------------------------------- 内部工具

    private fun withNeteaseFingerprint(cookie: String): String {
        // 只带 MUSIC_U 时账号接口回 null（调研结论）：补客户端指纹 cookie
        val map = CookieHeaders.parse(cookie)
        map.putIfAbsent("os", "pc")
        map.putIfAbsent("appver", "2.10.12")
        map.putIfAbsent("WNMCID", UUID.randomUUID().toString().replace("-", ""))
        return CookieHeaders.format(map)
    }

    private fun kugouSignedParams(
        base: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        val mid = base["mid"] ?: md5Hex(UUID.randomUUID().toString())
        val params = linkedMapOf(
            "appid" to "1001",
            "srcappid" to "2919",
            "clientver" to "20000",
            "clienttime" to (System.currentTimeMillis() / 1000).toString(),
            "mid" to mid,
            "uuid" to (base["uuid"] ?: mid),
            "dfid" to "-",
        )
        val salt = com.yieyu.core.domain.util.ObfuscatedStrings.kugouWebSalt
        val signature = md5Hex(
            salt + params.entries.sortedBy { it.key }
                .joinToString("") { "${it.key}=${it.value}" } + salt,
        )
        return params + ("signature" to signature)
    }

    private fun queryOf(params: Map<String, String>): String =
        params.entries.joinToString("&") {
            "${it.key}=${PlatformHttp.encode(it.value)}"
        }

    private suspend fun getJson(
        url: String,
        platform: MusicPlatform,
        headers: Map<String, String> = emptyMap(),
    ): JsonObject? {
        val resp = raw("GET", url, headers = headers)
        resp.code.takeIf { it in 200..299 }
            ?: throw PlatformLoginException("${platform.label}接口 HTTP ${resp.code}")
        return parseJson(resp.text)
    }

    private fun parseJson(text: String): JsonObject? =
        PlatformHttp.parseJsonObject(text, json)

    private class RawResponse(
        val code: Int,
        private val headers: Map<String, List<String>>,
        val body: ByteArray,
    ) {
        val text: String get() = body.decodeToString()
        val setCookies: List<String> get() = headers["Set-Cookie"].orEmpty()
        fun header(name: String): String? = headers[name]?.firstOrNull()
    }

    private suspend fun raw(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        contentType: String? = null,
    ): RawResponse = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", PlatformHttp.USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
        headers.forEach { (k, v) -> builder.header(k, v) }
        when (method) {
            "POST" -> builder.post(
                (body ?: "").toRequestBody(
                    (contentType ?: "application/x-www-form-urlencoded").toMediaType(),
                ),
            )
            else -> builder.get()
        }
        try {
            client.newCall(builder.build()).execute().use { response ->
                // 限长读：只向流要上限字节数就停（gzip 解压后同样受限），
                // 不能先 bytes() 整包进内存再截断——超大响应会先把内存打爆
                val bytes = response.body?.source()?.let { source ->
                    source.request(MAX_BODY_BYTES.toLong())
                    source.buffer.readByteArray(
                        minOf(source.buffer.size, MAX_BODY_BYTES.toLong()),
                    )
                } ?: ByteArray(0)
                RawResponse(
                    code = response.code,
                    headers = response.headers.toMultimap(),
                    body = bytes,
                )
            }
        } catch (e: IOException) {
            throw PlatformLoginException("连不上平台服务器：${e.message ?: "网络错误"}")
        }
    }

    private companion object {
        const val MAX_BODY_BYTES = 4 * 1024 * 1024

        /** 汽水 passport 的 next（缺失回 error_code=3，实测） */
        val QISHUI_PASSPORT_NEXT: String get() = SensitiveStrings.qishuiOrigin
    }
}

/** 汽水 check_qrconnect 状态归一（纯函数，单测喂实测形态） */
internal enum class QishuiQrState {
    WAITING, SCANNED, EXPIRED, CONFIRMED, RATE_LIMITED, SECOND_VERIFY, FAILED,
}

/** 判定顺序有讲究：error_code=2 是过期、status="2" 却是已扫码，
 * 先认 error_code 的过期/限流/二次验证，再认确认与扫码状态。 */
internal fun qishuiQrState(
    errorCode: Int?,
    status: String?,
    loggedIn: Boolean,
): QishuiQrState {
    val normalized = status?.trim()?.lowercase()
    return when {
        errorCode == 2046 -> QishuiQrState.SECOND_VERIFY
        errorCode == 2 || normalized in setOf("expired", "expire", "timeout") ->
            QishuiQrState.EXPIRED
        normalized in setOf("confirmed", "success", "3") || loggedIn ->
            QishuiQrState.CONFIRMED
        errorCode == 7 -> QishuiQrState.RATE_LIMITED
        errorCode != null && errorCode != 0 -> QishuiQrState.FAILED
        normalized in setOf("scanned", "scanning", "2") -> QishuiQrState.SCANNED
        else -> QishuiQrState.WAITING
    }
}

private fun mapOfNotNull(vararg pairs: Pair<String, String?>): Map<String, String> =
    pairs.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()

internal fun md5Hex(text: String): String =
    MessageDigest.getInstance("MD5").digest(text.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }

/** QQ ptlogin 的 ptqrtoken 算法（hash33） */
internal fun hash33(token: String): Int =
    token.fold(0) { hash, ch -> hash + (hash shl 5) + ch.code } and 0x7fffffff

internal data class PtuiResult(
    val code: String,
    val url: String,
    val message: String,
    val nickname: String,
)

/** ptuiCB('0','0','https://...check_sig...','0','登录成功！','昵称') */
internal fun parsePtuiCallback(text: String): PtuiResult? {
    val body = ptuiCallbackBody(text) ?: return null
    val args = quotedArgs(body)
        .map { it.replace("\\'", "'") }
        .takeIf { it.isNotEmpty() } ?: return null
    return PtuiResult(
        code = args.getOrElse(0) { "" },
        url = args.getOrElse(2) { "" },
        message = args.getOrElse(4) { "" },
        nickname = args.getOrElse(5) { "" },
    )
}

internal fun parseNeteaseMyPlaylists(root: JsonObject): List<OnlinePlaylist> {
    val array = root["playlist"] as? JsonArray ?: return emptyList()
    return array.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.long("id")?.toString() ?: item.str("id") ?: return@mapNotNull null
        val name = item.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        OnlinePlaylist(
            id = id,
            name = name,
            coverUrl = item.str("coverImgUrl")?.let { SourceProtocol.toHttps(it) },
            description = item.str("description"),
            trackCount = item.int("trackCount") ?: 0,
            playCount = item.long("playCount") ?: 0L,
            creator = (item["creator"] as? JsonObject)?.str("nickname"),
            source = MusicPlatform.NETEASE,
        )
    }
}

/** QQ 自建歌单（fcg_user_created_diss）：data.disslist[]，dissid 才是导入认的 id */
internal fun parseQqMyPlaylists(root: JsonObject?): List<OnlinePlaylist> {
    val list = root?.takeIf { (it.int("code") ?: 0) == 0 }
        ?.let { ((it["data"] as? JsonObject)?.get("disslist") as? JsonArray).orEmpty() }
        ?: return emptyList()
    return list.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.str("dissid")?.takeIf { it.isNotBlank() && it != "0" }
            ?: return@mapNotNull null
        val name = item.str("dissname")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        OnlinePlaylist(
            id = id,
            name = name,
            coverUrl = (item.str("picurl") ?: item.str("logo"))
                ?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
            trackCount = item.int("songnum") ?: item.int("song_cnt") ?: 0,
            source = MusicPlatform.QQ,
        )
    }
}

/** QQ 收藏歌单（profile homepage）：data.mydiss.list[]，只收带 dissid 的 */
internal fun parseQqProfilePlaylists(root: JsonObject?): List<OnlinePlaylist> {
    val mydiss = root?.takeIf { (it.int("code") ?: 0) == 0 }
        ?.let { (it["data"] as? JsonObject)?.get("mydiss") as? JsonObject }
        ?: return emptyList()
    val list = (mydiss?.get("list") as? JsonArray).orEmpty()
    return list.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.str("dissid")?.takeIf { it.isNotBlank() && it != "0" }
            ?: return@mapNotNull null
        val name = item.str("dissname")?.takeIf { it.isNotBlank() }
            ?: item.str("title")?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        OnlinePlaylist(
            id = id,
            name = name,
            coverUrl = (item.str("picurl") ?: item.str("logo"))
                ?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
            trackCount = item.int("songnum") ?: item.int("song_cnt") ?: 0,
            creator = item.str("nickname")?.takeIf { it.isNotBlank() },
            source = MusicPlatform.QQ,
        )
    }
}

/** 酷狗个人歌单（gateway get_all_list，待真机验证）：data.info[]，
 * listid/name/count；is_def 标记默认歌单（我喜欢）。 */
internal fun parseKugouMyPlaylists(root: JsonObject?): List<OnlinePlaylist>? {
    val data = root?.takeIf { it.int("status") == 1 }
        ?.let { it["data"] as? JsonObject } ?: return null
    val info = ((data["info"] as? JsonArray) ?: (data["list"] as? JsonArray)).orEmpty()
    return info.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.str("listid")?.takeIf { it.isNotBlank() && it != "0" }
            ?: return@mapNotNull null
        val name = item.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        OnlinePlaylist(
            id = id,
            name = name,
            coverUrl = item.str("pic")?.takeIf { it.isNotBlank() }
                ?.replace("{size}", "240")?.let { SourceProtocol.toHttps(it) },
            trackCount = item.int("count") ?: item.int("songcount") ?: 0,
            source = MusicPlatform.KUGOU,
        )
    }
}

/** 酷我个人歌单（www api myPlayList，待真机验证）：
 * success=true 时 data 为数组或 data.list[]，id/name/musicNum。 */
internal fun parseKuwoMyPlaylists(root: JsonObject?): List<OnlinePlaylist>? {
    val data = root?.takeIf {
        (it["success"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
    }?.get("data") ?: return null
    val list = when (data) {
        is JsonArray -> data
        is JsonObject -> (data["list"] as? JsonArray).orEmpty()
        else -> return null
    }
    return list.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.str("id")?.takeIf { it.isNotBlank() && it != "0" }
            ?: return@mapNotNull null
        val name = item.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        OnlinePlaylist(
            id = id,
            name = name,
            coverUrl = (item.str("img") ?: item.str("pic"))
                ?.takeIf { it.isNotBlank() }?.let { SourceProtocol.toHttps(it) },
            trackCount = item.int("musicNum") ?: item.int("total") ?: 0,
            source = MusicPlatform.KUWO,
        )
    }
}

/** 哔哩收藏夹条目（自建/收藏共用形态）：data.list[]，id=media_id （导入走 fav/
 * resource/list 认这个 id）；upper 是收藏夹主人，收藏的收藏夹靠它在列表里标明来源。 */
private fun parseBilibiliFavFolderItems(root: JsonObject?): List<OnlinePlaylist> {
    val list = (((root?.get("data") as? JsonObject)?.get("list")) as? JsonArray).orEmpty()
    return list.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.str("id")?.takeIf { it.isNotBlank() && it != "0" }
            ?: return@mapNotNull null
        val name = item.str("title")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        OnlinePlaylist(
            id = id,
            name = name,
            coverUrl = item.str("cover")?.takeIf { it.isNotBlank() }
                ?.let { SourceProtocol.toHttps(it) },
            description = item.str("intro")?.takeIf { it.isNotBlank() },
            trackCount = item.int("media_count") ?: 0,
            creator = (item["upper"] as? JsonObject)?.str("name")
                ?.takeIf { it.isNotBlank() },
            source = MusicPlatform.BILIBILI,
        )
    }
}

/** 哔哩自建收藏夹（created/list-all，含默认收藏夹） */
internal fun parseBilibiliFavFolders(root: JsonObject?): List<OnlinePlaylist> =
    parseBilibiliFavFolderItems(root)

/** 哔哩收藏的收藏夹一页（collected/list）：data{count,list,has_more} */
internal fun parseBilibiliCollectedFolders(root: JsonObject?): List<OnlinePlaylist> =
    parseBilibiliFavFolderItems(root)

/**
 * ptuiCB(…) 的括号内文：第一个 ptuiCB( 到全文最后一个 ) 之间
 * （原贪婪 .* 口径，内文可含换行与嵌套括号）。
 */
private fun ptuiCallbackBody(text: String): String? =
    text.indexOf("ptuiCB(").takeIf { it >= 0 }?.let { open ->
        val start = open + "ptuiCB(".length
        text.lastIndexOf(')').takeIf { it >= start }
            ?.let { close -> text.substring(start, close) }
    }

/**
 * 单引号串逐个提取：串内 \x 转义对原样保留两字（转义字不能是行终止符），
 * 未闭合的引号跳过、从其后继续找。
 */
private fun quotedArgs(body: String): List<String> =
    TextScan.collect(body) { index ->
        val end = quotedArgEnd(body, index)
        (end + 1 to body.substring(index + 1, maxOf(end, index + 1)))
            .takeIf { body[index] == '\'' && end >= 0 }
    }.map { it.second }

/** [open] 处单引号串的闭合引号下标，未闭合返回 -1 */
private fun quotedArgEnd(body: String, open: Int): Int {
    var index = open + 1
    while (index < body.length) {
        index = when {
            body[index] == '\'' -> return index
            body[index] == '\\' && index + 1 < body.length &&
                !TextScan.isLineTerminator(body[index + 1]) -> index + 2
            body[index] == '\\' -> return -1
            else -> index + 1
        }
    }
    return -1
}

/** 非空字符串校验：登录各平台共用，缺了抛带人话的登录异常 */
private fun String?.nonBlankOrThrow(message: String): String =
    this?.takeIf { it.isNotBlank() } ?: throw PlatformLoginException(message)

/** 两个必填字段（如 url+key、token+userid）同时非空才成对返回 */
private fun List<String?>.nonBlankPairOrNull(): Pair<String, String>? =
    takeIf { size == 2 && all { !it.isNullOrBlank() } }
        ?.let { it[0]!! to it[1]!! }

private fun List<String?>.nonBlankPairOrThrow(message: String): Pair<String, String> =
    nonBlankPairOrNull() ?: throw PlatformLoginException(message)
