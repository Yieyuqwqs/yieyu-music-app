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

/**
 * 平台账号登录实现。端点均来自 2026-12-11 调研与匿名实测：
 * - 哔哩 / 网易云扫码端点实测 200 且结构确认；
 * - 酷狗扫码需 Web 签名，本机出口实测回 error_code=20010（签名/风控），
 *   按公开协议实现、服务端拒绝时如实把错误码给用户，不假装成功；
 * - 汽水扫码 2026-12-11 实测：只带 aid 必回 4031「当前版本过低」
 *   （服务端按旧 Mac 客户端判版本，与 version 参数无关）；带齐 PC 端
 *   公共参数（关键是 is_from_ttaccountsdk=1，见 [qishuiPassportQuery]）
 *   后 get_qrcode 回 success 出码、check_qrconnect 回 status=new；
 * - QQ ptlogin 本机出口超时，按 ptlogin→OAuth→musicu 公开链路实现。
 *
 * cookie 只进 [PlatformAccountStore]（加密存储），不进日志/异常文案。
 */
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
        MusicPlatform.NETEASE -> "https://music.163.com/#/login"
        MusicPlatform.QQ -> "https://y.qq.com/n/ryqq/profile/like"
        MusicPlatform.KUGOU -> "https://www.kugou.com/"
        MusicPlatform.KUWO -> "https://www.kuwo.cn/"
        MusicPlatform.JOOX -> "https://www.joox.com/"
        MusicPlatform.BILIBILI -> "https://passport.bilibili.com/login"
        MusicPlatform.QISHUI, MusicPlatform.FANQIE -> null
    }

    override fun webLoginDomains(platform: MusicPlatform): List<String> = when (platform) {
        MusicPlatform.NETEASE -> listOf("music.163.com", "reg.163.com", "id.163.com", "126.net")
        MusicPlatform.QQ -> listOf("qq.com", "open.weixin.qq.com", "wx.qq.com")
        MusicPlatform.KUGOU -> listOf("kugou.com")
        MusicPlatform.KUWO -> listOf("kuwo.cn")
        MusicPlatform.JOOX -> listOf("joox.com")
        MusicPlatform.BILIBILI -> listOf("bilibili.com", "hdslb.com")
        MusicPlatform.QISHUI, MusicPlatform.FANQIE -> emptyList()
    }

    override fun hasLoginCookie(platform: MusicPlatform, cookieHeader: String): Boolean =
        PlatformAccountStore.hasLoginCookie(platform, cookieHeader)

    override suspend fun completeWebLogin(
        platform: MusicPlatform,
        cookieHeader: String,
    ): PlatformAccount {
        if (!hasLoginCookie(platform, cookieHeader)) {
            throw PlatformLoginException("还没检测到${platform.label}登录状态，请在官方页面完成登录后再点完成")
        }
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
            "https://passport.bilibili.com/x/passport-login/web/qrcode/generate",
            MusicPlatform.BILIBILI,
        )
        val data = root?.get("data") as? JsonObject
        val url = data?.str("url")
        val key = data?.str("qrcode_key")
        if (url.isNullOrBlank() || key.isNullOrBlank()) {
            throw PlatformLoginException("哔哩哔哩二维码生成失败，请稍后重试")
        }
        return QrLoginSession(MusicPlatform.BILIBILI, url, null, key)
    }

    private suspend fun pollBilibiliQr(session: QrLoginSession): QrPollResult {
        val resp = raw(
            "GET",
            "https://passport.bilibili.com/x/passport-login/web/qrcode/poll" +
                "?qrcode_key=${PlatformHttp.encode(session.token)}",
            headers = mapOf("Referer" to "https://www.bilibili.com/"),
        )
        val data = parseJson(resp.text)?.get("data") as? JsonObject
            ?: return QrPollResult.Failed("哔哩哔哩扫码状态返回异常")
        return when (data.int("code")) {
            86101 -> QrPollResult.Waiting
            86090 -> QrPollResult.Scanned
            86038 -> QrPollResult.Expired
            0 -> {
                val cookie = CookieHeaders.merge(null, resp.setCookies)
                if (!hasLoginCookie(MusicPlatform.BILIBILI, cookie)) {
                    return QrPollResult.Failed("哔哩哔哩已确认，但没拿到登录 cookie，请重试")
                }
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
            "https://interface.music.163.com/api/login/qrcode/unikey?type=3",
            headers = mapOf("Referer" to "https://music.163.com/"),
            body = "",
            contentType = "application/x-www-form-urlencoded",
        )
        val root = parseJson(resp.text)
        val unikey = root?.str("unikey")
        if (unikey.isNullOrBlank()) {
            throw PlatformLoginException("网易云二维码生成失败（code=${root?.int("code")}），请稍后重试")
        }
        return QrLoginSession(
            platform = MusicPlatform.NETEASE,
            qrContent = "https://music.163.com/login?codekey=$unikey",
            qrPng = null,
            token = unikey,
            extra = mapOf("cookie" to CookieHeaders.merge(null, resp.setCookies)),
        )
    }

    private suspend fun pollNeteaseQr(session: QrLoginSession): QrPollResult {
        val resp = raw(
            "GET",
            "https://interface.music.163.com/api/login/qrcode/client/login" +
                "?key=${PlatformHttp.encode(session.token)}&type=3",
            headers = buildMap {
                put("Referer", "https://music.163.com/")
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
                if (!hasLoginCookie(MusicPlatform.NETEASE, cookie)) {
                    return QrPollResult.Failed("网易云已确认，但没拿到登录 cookie，请重试")
                }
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
            "https://login-user.kugou.com/v2/qrcode?${queryOf(params)}",
            MusicPlatform.KUGOU,
        )
        val data = root?.get("data") as? JsonObject
        val qr = data?.str("qrcode") ?: data?.str("url")
        if (qr.isNullOrBlank()) {
            throw PlatformLoginException(
                "酷狗二维码生成被服务端拒绝（error_code=${root?.int("error_code")}），" +
                    "可改用跳转登录",
            )
        }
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
            "https://login-user.kugou.com/v2/get_userinfo_qrcode?${queryOf(params)}",
            MusicPlatform.KUGOU,
        ) ?: return QrPollResult.Failed("酷狗扫码状态返回异常")
        val data = root["data"] as? JsonObject
        // status: 0 过期 / 1 等待 / 2 待确认 / 4 成功（顶层与 data 内都见过）
        return when (data?.int("status") ?: root.int("status")) {
            1 -> QrPollResult.Waiting
            2 -> QrPollResult.Scanned
            0 -> QrPollResult.Expired
            4 -> {
                val token = data?.str("token")
                val userid = data?.str("userid") ?: data?.long("userid")?.toString()
                if (token.isNullOrBlank() || userid.isNullOrBlank()) {
                    return QrPollResult.Failed("酷狗已确认，但没拿到 token，请改用跳转登录")
                }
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

    /**
     * 汽水 passport 公共参数（PC 端形态，2026-12-11 逐项二分实测）：
     * - 只带 aid、或只补 version_name/version_code（数字/点分）/sdk_version/
     *   device_platform/channel 等，一律 4031「当前版本过低，需要 2.8.8+」；
     * - 决定项是 is_from_ttaccountsdk=1：缺了服务端按旧 Mac 客户端判版本，
     *   带上后 version_code 取 2.8.8 / 3.0.0 / 3.5.2 均出码（UA 无关）。
     *   这里取现行 PC 端的 3.5.2，服务端将来抬门槛只改这一处；
     * - next 缺失回 error_code=3，get_qrcode 与 check_qrconnect 都要带。
     * 设备指纹类参数（device_id/msToken/x-tt-passport-* 头）实测非出码必需，
     * 不造假指纹；真机若遇 error_code=7 限流，轮询按临时限流等待（见下）。
     */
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
            "https://api.qishui.com/passport/web/get_qrcode/?${qishuiPassportQuery()}" +
                "&next=${PlatformHttp.encode(QISHUI_PASSPORT_NEXT)}" +
                "&need_logo=false&need_short_url=false",
        )
        if (resp.code !in 200..299) {
            throw PlatformLoginException("汽水二维码生成失败（HTTP ${resp.code}），请稍后重试")
        }
        val data = parseJson(resp.text)?.get("data") as? JsonObject
        val errorCode = data?.int("error_code")
        // 二维码内容用服务端下发的 qrcode_index_url 原样（官方扫码地址）；
        // data.qrcode 是 base64 PNG，不当文本编码
        val qr = data?.str("qrcode_index_url")?.takeIf { it.isNotBlank() }
        val token = data?.str("token")?.takeIf { it.isNotBlank() }
        if (qr == null || token == null) {
            val desc = data?.str("description")?.takeIf { it.isNotBlank() }
            throw PlatformLoginException(
                "汽水扫码被服务端拒绝" +
                    (if (errorCode != null) "（error_code=$errorCode）" else "") +
                    (if (desc != null) "：$desc" else "，请稍后重试"),
            )
        }
        return QrLoginSession(
            platform = MusicPlatform.QISHUI,
            qrContent = qr,
            qrPng = null,
            token = token,
            extra = mapOf(
                // passport_csrf_token 等会话 cookie 必须带到轮询/确认收尾
                "cookie" to CookieHeaders.merge(null, resp.setCookies),
                "is_frontier" to (data.bool("is_frontier") ?: false).toString(),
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
            "https://api.qishui.com/passport/web/check_qrconnect/?${qishuiPassportQuery()}",
            headers = buildMap {
                session.extra["cookie"]?.takeIf { it.isNotBlank() }
                    ?.let { put("Cookie", it) }
                put("x-ss-stub", md5Hex(body).uppercase())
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

    /**
     * 确认收尾：登录态可能在响应体（session_cookie/sessionid）、本次
     * Set-Cookie，或要跟着 redirect_url 走一跳才下发。redirect 只跟
     * https + 汽水自有域名，cookie 绝不发去别家。
     */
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
        if (!hasLoginCookie(MusicPlatform.QISHUI, cookie)) {
            return QrPollResult.Failed("汽水已确认，但没拿到登录 cookie，请重新扫码")
        }
        store.save(MusicPlatform.QISHUI, cookie, nickname = null)
        return QrPollResult.Success(store.account(MusicPlatform.QISHUI))
    }

    private fun isQishuiHttpsUrl(url: String): Boolean {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            (host == "qishui.com" || host.endsWith(".qishui.com"))
    }

    private suspend fun startQqQr(): QrLoginSession {
        val resp = raw(
            "GET",
            "https://ssl.ptlogin2.qq.com/ptqrshow?appid=716027609&e=2&l=M&s=3&d=72&v=4" +
                "&t=${System.currentTimeMillis() / 1000.0}&daid=383&pt_3rd_aid=100497308",
            headers = mapOf("Referer" to "https://y.qq.com/"),
        )
        val qrsig = CookieHeaders.value(
            CookieHeaders.merge(null, resp.setCookies), "qrsig",
        )
        if (resp.code != 200 || resp.body.isEmpty() || qrsig.isNullOrBlank()) {
            throw PlatformLoginException("QQ 二维码生成失败（HTTP ${resp.code}），可改用跳转登录")
        }
        return QrLoginSession(MusicPlatform.QQ, null, resp.body, qrsig)
    }

    private suspend fun pollQqQr(session: QrLoginSession): QrPollResult {
        val resp = raw(
            "GET",
            "https://ssl.ptlogin2.qq.com/ptqrlogin" +
                "?u1=${PlatformHttp.encode("https://graph.qq.com/oauth2.0/login_jump")}" +
                "&ptqrtoken=${hash33(session.token)}&ptredirect=0&h=1&t=1&g=1&from_ui=1" +
                "&ptlang=2052&action=0-0-${System.currentTimeMillis()}" +
                "&js_ver=23111510&js_type=1&login_sig=&pt_uistyle=40" +
                "&aid=716027609&daid=383&pt_3rd_aid=100497308",
            headers = mapOf(
                "Referer" to "https://y.qq.com/",
                "Cookie" to "qrsig=${session.token}",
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
        if (parsed.url.isBlank()) return QrPollResult.Failed("QQ 登录回调缺少跳转地址")
        val sigResp = raw("GET", parsed.url, headers = mapOf("Referer" to "https://y.qq.com/"))
        var cookie = CookieHeaders.merge(null, sigResp.setCookies)
        val authResp = raw(
            "GET",
            "https://graph.qq.com/oauth2.0/authorize?response_type=code" +
                "&client_id=100497308" +
                "&redirect_uri=${PlatformHttp.encode("https://y.qq.com/portal/wx_redirect.html?login_type=1&surl=https://y.qq.com/")}" +
                "&state=state&display=pc&scope=get_user_info,get_app_friends",
            headers = mapOf("Referer" to "https://y.qq.com/", "Cookie" to cookie),
        )
        cookie = CookieHeaders.merge(cookie, authResp.setCookies)
        val location = authResp.header("Location")
            ?: return QrPollResult.Failed("QQ OAuth 没返回授权码，可改用跳转登录")
        val code = Regex("[?&]code=([^&]+)").find(location)?.groupValues?.get(1)
            ?: return QrPollResult.Failed("QQ OAuth 授权码解析失败，可改用跳转登录")
        val musicu = raw(
            "POST",
            "https://u.y.qq.com/cgi-bin/musicu.fcg",
            headers = mapOf("Referer" to "https://y.qq.com/", "Cookie" to cookie),
            body = """{"comm":{"ct":24,"cv":0},"req_0":{"module":"QQConnectLogin.LoginServer",""" +
                """"method":"QQLogin","param":{"code":"$code"}}}""",
            contentType = "application/json; charset=utf-8",
        )
        val data = (parseJson(musicu.text)?.get("req_0") as? JsonObject)
            ?.get("data") as? JsonObject
        val musickey = data?.str("musickey")
        val uin = data?.str("musicid") ?: data?.long("musicid")?.toString()
            ?: CookieHeaders.value(cookie, "uin")?.removePrefix("o")
        if (musickey.isNullOrBlank() || uin.isNullOrBlank()) {
            return QrPollResult.Failed("QQ 已扫码，但换 musickey 失败，可改用跳转登录")
        }
        val loginCookie = CookieHeaders.format(
            CookieHeaders.parse(cookie) + mapOf(
                "uin" to "o$uin",
                "qm_keyst" to musickey,
                "qqmusic_key" to musickey,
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
        val cookie = store.cookieForProbe(platform) ?: return store.account(platform)
        try {
            when (platform) {
                MusicPlatform.NETEASE -> {
                    val root = getJson(
                        "https://music.163.com/api/nuser/account/get",
                        platform,
                        headers = mapOf(
                            "Referer" to "https://music.163.com/",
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
                        "https://api.bilibili.com/x/web-interface/nav",
                        platform,
                        headers = mapOf(
                            "Referer" to "https://www.bilibili.com/",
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
                    val uin = store.extraForProbe(platform, "uin")
                        ?: CookieHeaders.value(cookie, "uin")?.removePrefix("o")
                    if (!uin.isNullOrBlank()) {
                        val root = getJson(
                            "https://c.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg" +
                                "?format=json&inCharset=utf8&outCharset=utf-8&notice=0" +
                                "&platform=yqq.json&needNewCode=0&cid=205360838&ct=20" +
                                "&userid=$uin&reqfrom=1&reqtype=0",
                            platform,
                            headers = mapOf(
                                "Referer" to "https://y.qq.com/",
                                "Cookie" to cookie,
                            ),
                        )
                        val nick = ((root?.get("data") as? JsonObject)
                            ?.get("creator") as? JsonObject)?.str("nick")
                        if (!nick.isNullOrBlank()) {
                            store.updateProfile(platform, nickname = nick)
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
        if (!store.account(platform).isLoggedIn) {
            throw PlatformLoginException("还没登录${platform.label}")
        }
        // 同步歌单只用被允许同步的凭据：用途关掉如实报错，不偷偷用
        return store.cookieForPurpose(platform, CredentialPurpose.SYNC_PLAYLISTS)
            ?: throw PlatformLoginException(
                "${platform.label}凭据用途「仅同步歌单」已关（设置→平台账号），打开后才能同步",
            )
    }

    /**
     * QQ 个人歌单：fcg_user_created_diss（自建，含「我喜欢」）+
     * profile homepage 的 mydiss（收藏）。匿名实测 uin=0 回 code=2000/1000，
     * 需登录 cookie；结构按公开协议解析，待真机验证。
     * 只收带 dissid 的条目——cdinfo 导入认 dissid，dirid 冒充会导入失败。
     */
    private suspend fun qqMyPlaylists(): List<OnlinePlaylist> {
        val cookie = loggedInCookie(MusicPlatform.QQ)
        val uin = store.extra(
            MusicPlatform.QQ, "uin", CredentialPurpose.SYNC_PLAYLISTS,
        )
            ?: CookieHeaders.value(cookie, "uin")?.removePrefix("o")
            ?: throw PlatformLoginException("没拿到 QQ 账号 id，登录可能已过期，请重新登录")
        val headers = mapOf("Referer" to "https://y.qq.com/", "Cookie" to cookie)
        val created = getJson(
            "https://c.y.qq.com/rsc/fcgi-bin/fcg_user_created_diss" +
                "?hostuin=$uin&sin=0&size=100&format=json&inCharset=utf8&outCharset=utf-8" +
                "&notice=0&platform=yqq.json&needNewCode=0&cid=205360838&ct=20&reqfrom=1",
            MusicPlatform.QQ,
            headers = headers,
        )
        val playlists = parseQqMyPlaylists(created).toMutableList()
        // 收藏歌单在 profile 页；拉不到不拖垮自建列表
        runCatching {
            val profile = getJson(
                "https://c.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg" +
                    "?format=json&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq.json" +
                    "&needNewCode=0&cid=205360838&ct=20&userid=$uin&reqfrom=1&reqtype=0",
                MusicPlatform.QQ,
                headers = headers,
            )
            playlists += parseQqProfilePlaylists(profile)
        }
        val distinct = playlists.distinctBy { it.id }
        if (distinct.isEmpty()) {
            throw PlatformLoginException(
                "QQ 个人歌单没拉到（code=${created?.int("code")}），登录可能已过期，请重新登录",
            )
        }
        return distinct
    }

    /**
     * 酷狗个人歌单：gateway 云歌单 get_all_list（签名协议）。
     * 匿名实测 error_code=20010；带 userid+token 待真机验证，
     * 服务端拒绝时把 error_code 如实给用户。
     */
    private suspend fun kugouMyPlaylists(): List<OnlinePlaylist> {
        val cookie = loggedInCookie(MusicPlatform.KUGOU)
        val userid = store.extra(
            MusicPlatform.KUGOU, "userid", CredentialPurpose.SYNC_PLAYLISTS,
        )
            ?: CookieHeaders.value(cookie, "userid")
        val token = CookieHeaders.value(cookie, "token")
        if (userid.isNullOrBlank() || token.isNullOrBlank()) {
            throw PlatformLoginException(
                "酷狗登录信息不完整（缺 userid/token），请重新登录（扫码登录信息最全）",
            )
        }
        val root = getJson(
            com.yieyu.core.network.source.KugouGateway.signedUrl(
                "/v7/get_all_list", userid, token,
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

    /**
     * 酷我个人歌单：www.kuwo.cn api 需要 csrf 头（值=kw_token cookie）。
     * 匿名实测回 success=false「The request is illegal!」；
     * 登录 cookie 里若带 kw_token 则可过，待真机验证。
     */
    private suspend fun kuwoMyPlaylists(): List<OnlinePlaylist> {
        val cookie = loggedInCookie(MusicPlatform.KUWO)
        val csrf = CookieHeaders.value(cookie, "kw_token")
        val root = getJson(
            "https://www.kuwo.cn/api/www/playlist/myPlayList?pn=1&rn=100&httpsStatus=1",
            MusicPlatform.KUWO,
            headers = buildMap {
                put("Referer", "https://www.kuwo.cn/")
                put("Cookie", cookie)
                if (!csrf.isNullOrBlank()) put("csrf", csrf)
            },
        )
        return parseKuwoMyPlaylists(root)
            ?: throw PlatformLoginException(
                "酷我个人歌单没拉到（${root?.str("message") ?: "接口返回异常"}），" +
                    "登录可能已过期，请重新登录",
            )
    }

    /**
     * 哔哩收藏夹：nav 拿 mid → created/list-all（自建，含默认收藏夹）+
     * collected/list（收藏的别人的收藏夹，分页）。两类 id 都是 media_id，
     * 导入都走 fav/resource/list。
     * 匿名实测：nav code=-101/isLogin=false；created/collected 对任意
     * up_mid 都回 code=0 但 data=null（隐私默认不公开），登录 cookie 后
     * 结构按官方协议解析，待真机验证。collected 拉不到不拖垮自建列表
     * （与 QQ 收藏歌单同策略）。
     */
    private suspend fun bilibiliMyPlaylists(): List<OnlinePlaylist> {
        val cookie = loggedInCookie(MusicPlatform.BILIBILI)
        val headers = mapOf("Referer" to "https://space.bilibili.com/", "Cookie" to cookie)
        var mid = store.extra(
            MusicPlatform.BILIBILI, "mid", CredentialPurpose.SYNC_PLAYLISTS,
        )
        if (mid.isNullOrBlank()) {
            val nav = getJson(
                "https://api.bilibili.com/x/web-interface/nav",
                MusicPlatform.BILIBILI,
                headers = headers,
            )
            val data = nav?.get("data") as? JsonObject
            mid = data?.long("mid")?.toString()
            if (!mid.isNullOrBlank()) {
                store.updateProfile(
                    MusicPlatform.BILIBILI,
                    nickname = data?.str("uname"),
                    extras = mapOf("mid" to mid),
                )
            }
        }
        if (mid.isNullOrBlank()) {
            throw PlatformLoginException("没拿到哔哩账号 id，登录可能已过期，请重新登录")
        }
        val root = getJson(
            "https://api.bilibili.com/x/v3/fav/folder/created/list-all?up_mid=$mid",
            MusicPlatform.BILIBILI,
            headers = headers,
        )
        val code = root?.int("code")
        if (code != null && code != 0) {
            throw PlatformLoginException(
                "哔哩收藏夹拉取被拒绝（code=$code），登录可能已过期",
            )
        }
        val playlists = parseBilibiliFavFolders(root).toMutableList()
        // 收藏的收藏夹：collected/list 分页（ps=20，has_more 推进，上限 10 页防死循环）
        runCatching {
            var pn = 1
            while (pn <= 10) {
                val collected = getJson(
                    "https://api.bilibili.com/x/v3/fav/folder/collected/list" +
                        "?pn=$pn&ps=20&up_mid=$mid&platform=web",
                    MusicPlatform.BILIBILI,
                    headers = headers,
                )
                if ((collected?.int("code") ?: 0) != 0) break
                val page = parseBilibiliCollectedFolders(collected)
                if (page.isEmpty()) break
                playlists += page
                val hasMore = ((collected?.get("data") as? JsonObject)
                    ?.get("has_more") as? kotlinx.serialization.json.JsonPrimitive)
                    ?.content == "true"
                if (!hasMore) break
                pn++
            }
        }.onFailure { e ->
            if (e is kotlinx.coroutines.CancellationException) throw e
        }
        return playlists.distinctBy { it.id }
    }

    private suspend fun neteaseMyPlaylists(): List<OnlinePlaylist> {
        val cookie = loggedInCookie(MusicPlatform.NETEASE)
        var uid = store.extra(
            MusicPlatform.NETEASE, "uid", CredentialPurpose.SYNC_PLAYLISTS,
        )
        if (uid.isNullOrBlank()) {
            refreshAccount(MusicPlatform.NETEASE)
            uid = store.extra(
                MusicPlatform.NETEASE, "uid",
                CredentialPurpose.SYNC_PLAYLISTS,
            )
        }
        if (uid.isNullOrBlank()) {
            throw PlatformLoginException("没拿到网易云账号 id，登录可能已过期，请重新登录")
        }
        val root = getJson(
            "https://music.163.com/api/user/playlist?uid=$uid&limit=100&offset=0",
            MusicPlatform.NETEASE,
            headers = mapOf(
                "Referer" to "https://music.163.com/",
                "Cookie" to withNeteaseFingerprint(cookie),
            ),
        ) ?: throw PlatformLoginException("网易云歌单接口返回异常")
        if (root.int("code") != null && root.int("code") != 200) {
            throw PlatformLoginException("网易云歌单拉取失败（code=${root.int("code")}），登录可能已过期")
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
        if (resp.code !in 200..299) {
            throw PlatformLoginException("${platform.label}接口 HTTP ${resp.code}")
        }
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
        if (method == "POST") {
            builder.post(
                (body ?: "").toRequestBody(
                    (contentType ?: "application/x-www-form-urlencoded").toMediaType(),
                ),
            )
        } else {
            builder.get()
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
        const val QISHUI_PASSPORT_NEXT = "https://api.qishui.com"
    }
}

/** 汽水 check_qrconnect 状态归一（纯函数，单测喂实测形态） */
internal enum class QishuiQrState {
    WAITING, SCANNED, EXPIRED, CONFIRMED, RATE_LIMITED, SECOND_VERIFY, FAILED,
}

/**
 * 判定顺序有讲究：error_code=2 是过期、status="2" 却是已扫码，
 * 先认 error_code 的过期/限流/二次验证，再认确认与扫码状态。
 * error_code=7 是临时限流（访问太频繁），绝不判失败，继续等。
 */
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
internal fun hash33(qrsig: String): Int {
    var hash = 0
    for (ch in qrsig) {
        hash += (hash shl 5) + ch.code
    }
    return hash and 0x7fffffff
}

internal data class PtuiResult(
    val code: String,
    val url: String,
    val message: String,
    val nickname: String,
)

/** ptuiCB('0','0','https://...check_sig...','0','登录成功！','昵称') */
internal fun parsePtuiCallback(text: String): PtuiResult? {
    val match = Regex("""ptuiCB\((.*)\)""", RegexOption.DOT_MATCHES_ALL)
        .find(text) ?: return null
    val args = Regex("""'((?:[^'\\]|\\.)*)'""").findAll(match.groupValues[1])
        .map { it.groupValues[1].replace("\\'", "'") }.toList()
    if (args.isEmpty()) return null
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
    if (root == null || (root.int("code") ?: 0) != 0) return emptyList()
    val list = ((root["data"] as? JsonObject)?.get("disslist") as? JsonArray).orEmpty()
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
    if (root == null || (root.int("code") ?: 0) != 0) return emptyList()
    val mydiss = ((root["data"] as? JsonObject)?.get("mydiss") as? JsonObject)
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

/**
 * 酷狗个人歌单（gateway get_all_list，待真机验证）：
 * data.info[]，listid/name/count；is_def 标记默认歌单（我喜欢）。
 * status!=1 返回 null，调用方把 error_code 如实给用户。
 */
internal fun parseKugouMyPlaylists(root: JsonObject?): List<OnlinePlaylist>? {
    if (root == null || root.int("status") != 1) return null
    val data = root["data"] as? JsonObject ?: return null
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

/**
 * 酷我个人歌单（www api myPlayList，待真机验证）：
 * success=true 时 data 为数组或 data.list[]，id/name/musicNum。
 * success!=true 返回 null。
 */
internal fun parseKuwoMyPlaylists(root: JsonObject?): List<OnlinePlaylist>? {
    if (root == null) return null
    val success = (root["success"] as? kotlinx.serialization.json.JsonPrimitive)?.content
    if (success != "true") return null
    val data = root["data"]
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

/**
 * 哔哩收藏夹条目（自建/收藏共用形态）：data.list[]，id=media_id
 * （导入走 fav/resource/list 认这个 id）；upper 是收藏夹主人，
 * 收藏的收藏夹靠它在列表里标明来源。匿名实测 data=null，
 * 登录后结构按官方协议，待真机验证。
 */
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
