package com.yieyu.core.network.source

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import com.yieyu.core.domain.model.CommentWriteResult
import org.junit.Test

/** 评论解析纯函数：样本按 2026-12-11 匿名实测的字段形态截断构造（内容为虚构短句，不贴真实评论）。接口形态一变，
 * 这些测试先红。 */
class CommentProviderTest {

    private val json = Json { ignoreUnknownKeys = true }
    private fun obj(text: String) = json.parseToJsonElement(text).jsonObject

    // ------------------------------------------------------------ 网易云

    @Test
    fun netease_parsesHotLatestTotalAndHasMore() {
        val page = parseNeteaseComments(
            obj(
                """{"code":200,"total":7922,"more":true,""" +
                    """"topComments":[{"commentId":1,"content":"置顶一句","time":1741613886519,""" +
                    """"likedCount":10,"user":{"nickname":"甲","avatarUrl":"http://p.example/a.jpg"}}],""" +
                    """"hotComments":[{"commentId":1,"content":"置顶一句","time":1741613886519,""" +
                    """"likedCount":10,"user":{"nickname":"甲","avatarUrl":"http://p.example/a.jpg"}},""" +
                    """{"commentId":2,"content":"热门一句","time":1741613886519,"likedCount":19365,""" +
                    """"user":{"nickname":"乙","avatarUrl":"https://p.example/b.jpg"}}],""" +
                    """"comments":[{"commentId":3,"content":"最新一句","time":1796990681111,""" +
                    """"likedCount":0,"user":{"nickname":"丙","avatarUrl":"https://p.example/c.jpg"}},""" +
                    """{"commentId":4,"content":"  ","time":1796990681111,"likedCount":0,""" +
                    """"user":{"nickname":"丁","avatarUrl":"https://p.example/d.jpg"}}]}""",
            ),
        )
        // 置顶与热门同 id 只留一条；空内容不展示
        assertEquals(listOf("1", "2"), page.hot.map { it.id })
        assertTrue(page.hot.all { it.isHot })
        assertEquals(1, page.comments.size)
        assertFalse(page.comments[0].isHot)
        assertEquals(7922L, page.total)
        assertTrue(page.hasMore)
        // 头像 http 升级 https；网易云 time 本就是毫秒，不再放大
        assertEquals("https://p.example/a.jpg", page.hot[0].avatarUrl)
        assertEquals(1741613886519L, page.hot[0].timeMs)
        assertEquals(19365L, page.hot[1].likeCount)
    }

    @Test
    fun netease_riskControlCodeIsFailureNotEmpty() {
        try {
            parseNeteaseComments(obj("""{"code":-460,"comments":[]}"""))
            fail("风控 code 应抛 SourceError，不能伪装成没有评论")
        } catch (e: SourceError) {
            assertTrue(e.message.contains("-460"))
        }
    }

    // ------------------------------------------------------------ QQ

    @Test
    fun qq_parsesHotLatestAndConvertsSeconds() {
        val page = parseQqComments(
            obj(
                """{"code":0,"morecomment":1,""" +
                    """"hot_comment":{"commenttotal":4001,"commentlist":[""" +
                    """{"commentid":"h1","nick":"甲","avatarurl":"http://q.example/a.jpg",""" +
                    """"rootcommentcontent":"热门一句","time":1794791757,"praisenum":266},""" +
                    """{"commentid":"h2","nick":"乙","avatarurl":"","rootcommentcontent":"",""" +
                    """"time":1794791757,"praisenum":1}]},""" +
                    """"comment":{"commenttotal":230665,"commentlist":[""" +
                    """{"commentid":"c1","nick":"丙","avatarurl":"https://q.example/c.jpg",""" +
                    """"rootcommentcontent":"最新一句","time":1796994414,"praisenum":0}]}}""",
            ),
        )
        // 空内容（纯表情等）过滤
        assertEquals(listOf("h1"), page.hot.map { it.id })
        assertEquals(1, page.comments.size)
        assertEquals(230665L, page.total)
        assertTrue(page.hasMore)
        assertEquals(1794791757000L, page.hot[0].timeMs)
        assertEquals("https://q.example/a.jpg", page.hot[0].avatarUrl)
        assertEquals(266L, page.hot[0].likeCount)
    }

    @Test
    fun qq_numericIdOnlyWhenMidMatches() {
        val root = obj(
            """{"code":0,"data":[{"id":97773,"mid":"0039MnYb0qxYhV","name":"晴天"}]}""",
        )
        assertEquals("97773", parseQqNumericId(root, "0039MnYb0qxYhV"))
        assertNull(parseQqNumericId(root, "anotherMid"))
    }

    // ------------------------------------------------------------ 酷我

    @Test
    fun kuwo_parsesAndComputesHasMoreFromTotal() {
        val text = """{"code":"200","comments_counts":20,"hot_comments_counts":1,""" +
            """"hot_comments":[{"id":"h1","u_name":"甲","u_pic":"https://k.example/a.jpg",""" +
            """"msg":"热门一句","time":"1637761789","like_num":"5"}],""" +
            """"comments":[{"id":"c1","u_name":"乙","u_pic":"","msg":"最新一句",""" +
            """"time":"1626401383","like_num":"2"},""" +
            """{"id":"c2","u_name":"丙","u_pic":"","msg":"再来一句",""" +
            """"time":"1626401383","like_num":"0"}]}"""
        val first = parseKuwoComments(obj(text), page = 0, pageSize = 2)
        assertEquals(1, first.hot.size)
        assertEquals(2, first.comments.size)
        assertEquals(20L, first.total)
        assertTrue(first.hasMore)
        assertEquals(1637761789000L, first.hot[0].timeMs)
        // 最后一页：已取满 total 就不再有下一页
        val last = parseKuwoComments(obj(text), page = 9, pageSize = 2)
        assertFalse(last.hasMore)
    }

    // ------------------------------------------------------------ 哔哩

    @Test
    fun bilibili_hotOnlyWithNoteAndNoMorePages() {
        val page = parseBilibiliComments(
            obj(
                """{"code":0,"data":{"page":{"num":1,"size":20,"count":10104},""" +
                    """"top_replies":[{"rpid":11,"ctime":1560295998,"like":100,""" +
                    """"member":{"uname":"甲","avatar":"https://i.example/a.jpg"},""" +
                    """"content":{"message":"置顶一句"}}],""" +
                    """"replies":[{"rpid":11,"ctime":1560295998,"like":100,""" +
                    """"member":{"uname":"甲","avatar":"https://i.example/a.jpg"},""" +
                    """"content":{"message":"置顶一句"}},""" +
                    """{"rpid":12,"ctime":1560295998,"like":13241,""" +
                    """"member":{"uname":"乙","avatar":"http://i.example/b.jpg"},""" +
                    """"content":{"message":"热门一句"}}]}}""",
            ),
        )
        assertEquals(listOf("11", "12"), page.hot.map { it.id })
        assertTrue(page.comments.isEmpty())
        assertEquals(10104L, page.total)
        assertFalse(page.hasMore)
        assertTrue(page.note!!.contains("热门"))
        assertEquals("https://i.example/b.jpg", page.hot[1].avatarUrl)
    }

    @Test
    fun bilibili_riskControlCodeIsFailureNotEmpty() {
        try {
            parseBilibiliComments(obj("""{"code":-352,"message":"-352"}"""))
            fail("-352 应抛 SourceError，不能伪装成没有评论")
        } catch (e: SourceError) {
            assertTrue(e.message.contains("-352"))
        }
    }

    // ------------------------------------------------------------ 归一规则

    @Test
    fun httpsAvatar_onlyHttpsSurvives() {
        assertEquals("https://a.example/x.jpg", httpsAvatar("//a.example/x.jpg"))
        assertEquals("https://a.example/x.jpg", httpsAvatar("http://a.example/x.jpg"))
        assertEquals("https://a.example/x.jpg", httpsAvatar("https://a.example/x.jpg"))
        assertNull(httpsAvatar("data:image/png;base64,AAAA"))
        assertNull(httpsAvatar("javascript:alert(1)"))
        assertNull(httpsAvatar(""))
        assertNull(httpsAvatar(null))
    }

    @Test
    fun epochMs_secondsAndMillisUnified() {
        assertEquals(1796994414000L, epochMs(1796994414L))
        assertEquals(1796990681111L, epochMs(1796990681111L))
        assertEquals(0L, epochMs(null))
        assertEquals(0L, epochMs(0L))
    }

    // ------------------------------------------------------------ altId 数据流

    @Test
    fun bilibiliSearch_carriesAidAsAltId() {
        val page = parseBilibiliSearch(
            obj(
                """{"code":0,"data":{"numResults":1,"result":[""" +
                    """{"bvid":"BV1d4411N7zD","aid":55185686,"title":"晴天",""" +
                    """"author":"某UP","mid":123,"pic":"//i.example/c.jpg","duration":"4:30"}]}}""",
            ),
        )
        assertEquals("BV1d4411N7zD", page.songs[0].id)
        assertEquals("55185686", page.songs[0].altId)
    }

    @Test
    fun qqMusicuSearch_carriesNumericIdAsAltId() {
        val page = parseQqMusicuSearch(
            obj(
                """{"code":0,"req_0":{"code":0,"data":{"meta":{"sum":1},""" +
                    """"body":{"song":{"list":[{"id":97773,"mid":"0039MnYb0qxYhV",""" +
                    """"name":"晴天","interval":269,"singer":[{"mid":"s1","name":"周杰伦"}],""" +
                    """"album":{"mid":"a1","name":"叶惠美"}}]}}}}}""",
            ),
        )
        val songs = page!!.songs
        assertEquals("0039MnYb0qxYhV", songs[0].id)
        assertEquals("97773", songs[0].altId)
    }

    @Test
    fun kugouSearch_carriesAlbumAudioIdAsAltId() {
        val page = parseKugouSearch(
            obj(
                """{"data":{"total":1,"info":[{"hash":"B3A52A7A958BF0AED0EBFBA2E9A818B7",""" +
                    """"songname":"晴天","singername":"周杰伦","album_name":"叶惠美",""" +
                    """"album_id":"966846","album_audio_id":32100650,"duration":269}]}}""",
            ),
        )
        assertEquals("b3a52a7a958bf0aed0ebfba2e9a818b7", page.songs[0].id)
        assertEquals("32100650", page.songs[0].altId)
    }

    // ------------------------------------------------------------ 发评论/点赞写路径

    @Test
    fun neteaseWrite_formsAndCodeMapping() {
        assertEquals(
            "threadId=R_SO_4_347924&content=%E5%A5%BD%E5%90%AC",
            neteasePostForm("347924", "好听"),
        )
        assertEquals(
            "threadId=R_SO_4_1&commentId=9&t=1",
            neteaseLikeForm("1", "9", like = true),
        )
        assertEquals(
            "threadId=R_SO_4_1&commentId=9&t=0",
            neteaseLikeForm("1", "9", like = false),
        )
        assertEquals(
            CommentWriteResult.Success,
            parseNeteaseWrite(obj("{\"code\":200}"), "评论发送"),
        )
        // 匿名探活实证形态：code=301
        val expired = parseNeteaseWrite(obj("{\"code\":301}"), "点赞")
        assertTrue(expired is CommentWriteResult.Failure)
        assertTrue((expired as CommentWriteResult.Failure).message.contains("重新登录"))
    }

    @Test
    fun bilibiliWrite_formsPicturesAndCodeMapping() {
        assertEquals(
            "oid=170001&type=1&message=hi&csrf=tok",
            bilibiliPostForm("170001", "hi", "tok", picture = null),
        )
        val withPic = bilibiliPostForm(
            "170001", "hi", "tok",
            BilibiliPicture("https://i.example/a.png", 800, 600, 12.5),
        )
        assertTrue(withPic.contains("pictures="))
        assertTrue(withPic.contains("img_src"))
        assertEquals(
            "oid=170001&type=1&rpid=55&action=1&csrf=tok",
            bilibiliLikeForm("170001", "55", like = true, csrf = "tok"),
        )
        assertEquals(
            CommentWriteResult.Success,
            parseBilibiliWrite(obj("{\"code\":0}"), "评论发送"),
        )
        // 匿名探活实证形态：code=-101 账号未登录
        val notLogged = parseBilibiliWrite(
            obj("{\"code\":-101,\"message\":\"账号未登录\"}"), "点赞",
        )
        assertTrue(notLogged is CommentWriteResult.Failure)
        assertTrue(
            (notLogged as CommentWriteResult.Failure).message.contains("重新登录"),
        )
    }

    @Test
    fun bilibiliUpload_parsesUrlAndRejectsFailure() {
        val pic = parseBilibiliUpload(
            obj(
                "{\"code\":0,\"data\":{\"image_url\":\"https://i.example/a.png\"," +
                    "\"image_width\":800,\"image_height\":600,\"img_size\":12.5}}",
            ),
            byteSize = 12800,
        )
        assertEquals("https://i.example/a.png", pic?.url)
        assertEquals(800, pic?.width)
        assertNull(parseBilibiliUpload(obj("{\"code\":-101}"), byteSize = 1))
    }

    @Test
    fun bilibiliComments_carryLikedAndPictures() {
        val page = parseBilibiliComments(
            obj(
                "{\"code\":0,\"data\":{\"page\":{\"count\":1},\"replies\":[" +
                    "{\"rpid_str\":\"55\",\"like\":7,\"action\":1,\"ctime\":1796990681," +
                    "\"member\":{\"uname\":\"甲\",\"avatar\":\"https://i.example/u.jpg\"}," +
                    "\"content\":{\"message\":\"\",\"pictures\":[" +
                    "{\"img_src\":\"http://i.example/p.jpg\",\"img_width\":10}]}}]}}",
            ),
        )
        // 纯图片评论不被空正文过滤，图片 http 升级 https，已赞态带出
        assertEquals(1, page.hot.size)
        assertTrue(page.hot[0].liked)
        assertEquals(listOf("https://i.example/p.jpg"), page.hot[0].imageUrls)
    }

    @Test
    fun qqWrite_queriesGtkAndCodeMapping() {
        assertEquals(
            "g_tk=5381&loginUin=12345&hostUin=0&format=json&inCharset=utf8" +
                "&outCharset=utf-8&cmd=1&reqtype=2&biztype=1&topid=237773700" +
                "&content=%E5%A5%BD%E5%90%AC",
            qqPostQuery("237773700", "12345", 5381L, "好听"),
        )
        assertTrue(qqLikeQuery("99", "12345", 5381L, like = true).contains("cmd=1"))
        assertTrue(qqLikeQuery("99", "12345", 5381L, like = false).contains("cmd=2"))
        // g_tk 公开哈希：空 key 回 5381，非空按 5381 逐字滚动
        assertEquals(5381L, qqGtkHash(null))
        assertEquals(5381L, qqGtkHash(""))
        assertEquals(177670L, qqGtkHash("a"))
        assertEquals(
            CommentWriteResult.Success,
            parseQqWrite(obj("{\"code\":0}"), "评论发送"),
        )
        // 匿名探活实证形态：code=1000 login check failed
        val expired = parseQqWrite(
            obj("{\"code\":1000,\"msg\":\"login check failed\"}"), "点赞",
        )
        assertTrue(expired is CommentWriteResult.Failure)
        assertTrue((expired as CommentWriteResult.Failure).message.contains("重新登录"))
    }

    @Test
    fun kuwoLike_queryAndCodeMapping() {
        assertEquals(
            "f=web&type=click_like&digest=15&sid=80958029&uid=777&cid=55&prod=newWeb",
            kuwoLikeQuery("80958029", "55", "777", like = true),
        )
        assertTrue(
            kuwoLikeQuery("80958029", "55", "777", like = false)
                .contains("type=cancel_like"),
        )
        assertEquals(
            CommentWriteResult.Success,
            parseKuwoWrite(obj("{\"code\":\"200\"}"), "点赞"),
        )
        // 匿名探活实证形态：code=603 登陆过期（乱写 type 回 600，形态可区分）
        val expired = parseKuwoWrite(
            obj("{\"code\":\"603\",\"msg\":\"登陆过期，请重新登录后再尝试\"}"),
            "点赞",
        )
        assertTrue(expired is CommentWriteResult.Failure)
        assertTrue((expired as CommentWriteResult.Failure).message.contains("重新登录"))
    }

    @Test
    fun qqKuwoComments_carryLiked() {
        val qq = parseQqComments(
            obj(
                "{\"code\":0,\"comment\":{\"commenttotal\":1,\"commentlist\":[" +
                    "{\"commentid\":\"9\",\"nick\":\"甲\",\"rootcommentcontent\":\"好\"," +
                    "\"time\":1796990681,\"praisenum\":3,\"ispraise\":1}]}}",
            ),
        )
        assertTrue(qq.comments[0].liked)
        val kuwo = parseKuwoComments(
            obj(
                "{\"code\":\"200\",\"comments_counts\":1,\"comments\":[" +
                    "{\"id\":\"55\",\"u_name\":\"乙\",\"msg\":\"好\"," +
                    "\"time\":1796990681,\"like_num\":\"2\",\"is_like\":\"true\"}]}",
            ),
            page = 0,
            pageSize = 20,
        )
        assertTrue(kuwo.comments[0].liked)
    }
}
