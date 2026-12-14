package com.yieyu.core.network.source

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真样本：2026-12-14 匿名实测酷狗李宗盛《山丘》
 * hash=b57c981829669c9143bc544824c6dcbe，krcs download fmt=krc 的 content 原文。
 */
class KugouKrcTest {

    private val contentBase64 =
            "a3JjMTjb5C2VQOAgw+t+6XJRedTsyZmZSfVrunMrjLVGC5ofIlkhK1JwQkGI7rHtCLRetP43cKcYEuQZF2MUgCjHiPWMu4vY12wA" +
            "KKsZmsd1tvBVpyOfi6edi764Ka3QIf2Rly84n5jhTM57bQoKlwndkZgf2M/JpUCNu7/M8C6wHEBE/DCcWM1pjKFG2H7VIBZJdkN5" +
            "gBDBfqWA1HkoMjEqp/0yHJkrrzN/CpTRdCVfbRUXNy3QWhzXXh9Pncr3NXD5Q+ug44ggzJahlRFuPvAvge7DbieLcycvaISEOYMU" +
            "qMusBS8IxADaUWjtRXA7Yg4YnKCSpVAB+Sx3pLMe/NgeUEXCKNcXm1TVwai2aT2VFnrQIo+T3HWdU3lUb87RC0lH7vLP27GTBScM" +
            "OCe6cSgmsI3DMBeQi5lrYM4mi7lkL7yekFGoRCrZ9+ztd3v04Yih298b9dyuG04ZJU+Dpv0pK/0raP5rlocfDmmr7Jb1vBiO684u" +
            "baLHA3wCdKdvKITFEm/hM61W1vdY92CgCzcPt7i7jhrzb6YS0KQfd8Hgm9If35YleQTVKzA+1VkM4YD77X+8Y9DXG2CH8oMJSi8u" +
            "l6bSwkE+YEmLORuXEgESI5KKsRNbSHvJoL6cElFWNkB/LQDU5YCQE6VWRwdJkNslBbdj5KiyR3Tf8G48vW8iJEcfHO40LO0G2Nbs" +
            "qj0W9ow+Z+MMR+gkclT0wgJJ06srnBnSG2eOQPLmR0dqp7JApcljmINPQq/MP8Fhb1O6ipPAdHs/mJxr3OQd/b1n0VI13R7Pa65l" +
            "t697j+KFYsdBYOVnMW2kp8Y/MTujC3jboJxnkU5V/pKtsd2nCxd7B7klyYfaZoObNjXzy1GkUu0YpXBYj1LKhVSZq/jPSnCjuym7" +
            "WHY2qPrqbcly1L416+byUpRHSPZ9jSwHnuvk+GK89yOqsppweQk+HOyS3SK82k9dTWFKmV+/b8k93BO6pu5APvXmBvALq8X9CHB/" +
            "Y0NNwGQY1avnogmZ2/SCqQQgHxmA3u/1m9UDyoi9fnYVQqbu2OqsZQverPmfGA5Gznn0Ss0AHa70IVEtnNL7KUR4Feqj+v8mnvH+" +
            "N8lE/2I2QOLt0vGA3rABnnWal2OW1l66IWBt06dBIV1hOi4h+QaiaQiXXomv/GS4AltPP2rYJ49QbW3WMYmEzPkPgONSo2Vi3fAm" +
            "RdN0U+nZq7EAyMm2YKObYedj9ZL1Jat6VziLmsNFQbcxwK01rJMcHxOAo8udJru51BZ4Nt1LBDI7Opy5OhevYJevLKRIzc1HZefW" +
            "4kF2rOXy1ztzNaPoI7rOBql4B//VI1N9mEiRCLBwZTppCmxPQMRfftIsnUmFr74gZmcnSM0RhcEcYluF1/xVKv30bZwYahV/xbrP" +
            "2+CH/RNm9/4hhz4FCeZtiUXCvVmBEjPHIrWj59rQySJdGw85SpNNXdde60RMg8gJFs6RDZT97HkQ9bjjlckgvKcGNTpJipl0jONV" +
            "vaSCcXbwBcRejRTImn71YLxwxt4+9lSacER3vVpVQZstVhg6tZ6aHAQjh/PmKIOitZ53tnFxid8mXuphWBxHnwa2NfOUVGMlqdAj" +
            "rIBIEs9KGjsQ0KfTMYvYPVFuQ2PNN6/lH2xfxjWT41KtcB5vy6d2261aUT6gTq5h+HxBdms1fOTU74P7BAfTk7YoQyYT55J36rcv" +
            "rrjYPodRiP3mPsXjG9a+fgX/5LmTt96rmxZ2yrSVbsXx1Yy3ZQHQ3Fe5GWQzhtMIoEn6JCEQfhxb117ktJVhG8cVIRzWqE1FC0vI" +
            "DkArNM0cBc6Vei3La206pQ4oE/9703xBrw+IAr57mte0fW73WGBqCxfUW5f8DI84vtSrs6ynZc7ruxR+MLVS8ujGRVsSrx88AiGM" +
            "zsQp3w+fOQAGi6/PGqse/lgMfI9QhDiGXZYU/Wy0+p8741sn7BXXa6fM8hmZEQbB5cdOU1reiC/Q57ZjYhOqrkwMkLZSOcRGEqO/" +
            "90HlqGzWFeQ4Rlxe6KzIpkcIAYVGWy6rZL66uHkM7cqRkT2tplL3Y5brHI3uHf9Tv74z/73UP+z7k84XFiDJabLik3Ku5rOHrLpP" +
            "Uk9Zwi99vImYfy+5UoQyP5Nw8ASyQ0E9450znV+5SJ4flDwGI8u7CbOQxIEs4qJD0B47ARop2s1CWWJNwclNBruP9wvQUAh+MluG" +
            "eVaKRhEu3pTf9qDrPhMiVvwpKCgu7vUH56ZzWpWk9MaOQu9rXqxDdlbSJM1KP4fjNRw2szlBkg+7zoOeI32yAORN4DUP1CgzXG25" +
            "yTJ5uqbS1yXyAjZwRnewWuPRmHJnQSvvQ9WJrNcgjqakGX9LTrSVXUtV3IzOvvRK4rdN/4+AtddKsEt+Ehq/7jceE8uzSBcCaAHj" +
            "cM4zqHOvAVWLKn2rK58fQrba6+9kVJKFZrCV8vqgRiQrTH89TBYBvsSMKtwm7LeiT89OqZL08eqJpQqqnp9admQonytt+xZeW83R" +
            "+EaX3V7iR5GxP+qQqg9BfiRuTrRRafGZKKi2khD7khAqcqfH3QfLmQAXAb9HTP6XbRwioKGn+T8jpudBgEE9vc666mv1WJWVo2+x" +
            "CMCid3qVO8AT1xxtlRQhbTFTNqVv2aqcuIbQSLphNMY/+1FcNSuMrSe6COml9cyTdq8miT9l741G9E7/MlhubQyRz6rXeOkaad89" +
            "oz7hOYhM2222QGcg2zoVSRvarr8b6Dx63pNAGlLH314x6/sLLrG7g0fzb8vNAHyEIYl7BAwlGJXNEUkfISqUtNhXEXTIGxG6JI9g" +
            "d2vflfmSz/dEgBYq1ORLv9e82RVtQbp75wJRDg+i64xl38PK1UdMYcDUs9ZW9dPvyq0Ndb1aDYdrpj7kCThZyEWzQwNqi8JqRsrk" +
            "ekz5U7SFaPaSYrRNEzz312dzJsG7am4ES6e3lh78LueiUBtgdFgG6RzAf7e1nxsEIOTpmYdBb9VOvIZqW/DMrfz5a9u6gM1n2nDP" +
            "qQvIbP7WyeBy4Ch6kZw+vxnwhcb4DzIBheBSKcu0ZbLh5elvw4G56luOXSMbv0I/8dq83Val5xBle6H1GvC6rEBbzI5hlQPQmMR1" +
            "utIwic9tPJcGu25L9YvGoH31Go1eKmh/6yTepDvQH3KW+tzOusHQgWH6UDkTgsB4vGHvNM1biW/VI2Rh+o1uLCE/IcIP/sbkvrW0" +
            "V8/9cX6eQf6LNEFLP27KEQHYDoSpadWGa6Qe/oFGkQ5V2TY8bcqIYXJ0hoSimL5Ch/QCzUHMvh6Npshy5zvoiOpkwzqSpapea3cP" +
            "SIG2PWAttseR4W0GsGljSoZh+QVtt0kzATXIjGcjtsBpoQ2DTEG4wKrWF9+IC7YmrqPK1bBAzsyk4+MjFM9y/O627/W+RHsJRtYz" +
            "CVP4rIdVg7K0ZJNvHlnd7AtGumyyYXuwXoQLD5aAoqf3zQBHS2ChFLDB77+tg0YdvGuddD+fs5NQhxhlwXBlz23bsTrhhPoW+A3c" +
            "ucAcSvdehpeSA6Liv52HrXubh6ETy0CX14m8rfse2xeXCzr2zHy2W4hOFXniT0ZJL+HTw2+RjrdfbzJUbWI5lsQ31z1NPeO/HBs2" +
            "tXcy6peOAHODcfXkEQTF5TS8MiTZBQEkTXC2/X5UFGnDk29RsNOCySrka6fKHuYXk9z3ynyxpJ1icpfOw21LP3LbTUXsebk2a3fV" +
            "6CBEWMbYDBHROE/0XX3HO2RutodL7P+LrYqO93GmyqzQUeTCS/+aMD5nCD7wy4fr9UNjVjLfmOlRF45cL9uIEZ7uwlkcz1QqpQO1" +
            "pVomydWO9j0nIeDPOau6wK7nLBZWSfI8CVDKicDmAtZ/Iu2ZPWGa9EXSYq1esz6lWxphn64lRthWcW46EoL4zabb2WEMSad+73jk" +
            "z51Id2K0FegzC2tXWw/uDRriJoC4GgtH4bV+0nZycc770V3edSR+ilkDhNXVzBWzMKoicYDYBWLbKmmzn6y7QSQgqCMw0d25bm67" +
            "zDeAUlPcLxH63Cnyj7m8u5GCjZHPv/yq30WZY26cMQ5euDvdeTQbyO/jaj3R3grtXyeVzKMg40j1Y5d1s09vHq3pbJ7Y+75cwq8G" +
            "mjmt7K8kxHNtIVzCcPr7PIrHWbOEihOdvMKkPH2ySBUj+j++cBDSrSv/UsEviutbKXGutNKQW4csSQQ9fEAwuc2oJpJWgmkZHUKB" +
            "F1JtH2Hrlv6WYtUQwWv/qZ0D23bAdvXizMcNw9+EpMV4plx88YLjyjvftZWMikeXQP/etVNkaWET4xfGjKXPjHRGtqTqXoHBQx7q" +
            "z+2yNTzGr8k3xjkSSLr4+BXu1/nStU2Nmd+UxOxoSzONgPs7cvTbTVcmGWh7lNhEHq65xwCjpt2/CLD0uuTEMjdP7cybfP+PREjW" +
            "dgGpLICG3VNfUmKE8En+TAOuEeLON+AUOwVVNvi1vgTQo1fUUNW5uFsxgyydSa44BwpXSwg8EJoEAeMwN9CkBDEnKuJ9q5Qq4wJp" +
            "ooEoVYgAdeNlSAE+dSBttfJuk+oqSnQp00eoNQX+/lmbA+7ZnY2zGWDaovgR1DQY0DT8LkHQowDK9mAUSGNGfPijbwtLRQ26x8dG" +
            "0IoKKWENt2bGqmZCp0vgmGAP0yD//IfVsWmVdrp+zuM1mBu3DP7pE4MCExBWYwZ1s2RF/qisptJHObz4ujtkmjI+ErcDep0gSGyK" +
            "b864zbz0ocqs23YWINut0//TQ67WqHFU1Bj2YkIWKweAYXcRX+qzWzOLIEya75uCJlKeTvXG3iVGgZD7O47JGhr2JX42KuBcZDSN" +
            "agzYbykmgf4R1A5A61ztfxb22DqRUnyj/KB28A9G24lNZ7RvRY3q72YaREuCH7FgANY4QVA/I/6aP3GxIGmU7QJDr1W4z91S/CSe" +
            "kTpvKFFe3SqJNLdgBo5EPkFO4pPgLlFB7PdvcauZpUK77k9zAU1do+0Yb3HRFFTeAdC0SCjZ+96dcQ9VfULiJ03d+zOD2hrAJTsj" +
            "MxcTqWNjE7dZG/3JVbazkVk+eC0FGwge4fTynEb5Zdvnlj/tYvFXKTFTSI+BsBZbElpgG4BDWKqaqp+6KxF7idjwoGM37DjzDUuv" +
            "QVke4fL6b9JEJqwdrvRASKMKf2cpC0QdV3gr1R/9P6+kcpKH7Xrdz3Svh3ZpxIg2tX0k5i1QrFjLE1Uoit0H61xHYprBdzF5lCkE" +
            "1QThWWxaCMckkFEEe4lyppsKfwAhTBpDiungiL5yBOAMdT0wj7SliPZym9FwK7PnxBUT2MY+dJH+ZstSP+WUf/Liw0kZ8qO0vB3N" +
            "4q/0PPxXaq7QWJ071NRHKM1YxAcSjoaPs/ZIvUsgkDGqJsleGtJFBdGgnBuFSTiMrC8rMoSmZ1RRgX0+C9W2fnQ2uPB/CUXrdqdH" +
            "D1QqHNZW0x/NIBq4Gw7UPsNmymuGFrRqF7MuUIF8rIJzCm0RecODX1cMVRO+9OzqqDDA6qMlkiDp97SSle8kysDYgqPE1Oyt7Mtg" +
            "dhPF1W4Hus7OdIEh6hzZbA=="

    @Test
    fun decodeKugouKrc_realSample_yieldsWordTimedText() {
        val root = Json.parseToJsonElement(
            "{\"content\":\"$contentBase64\"}",
        ).jsonObject
        val text = decodeKugouKrc(root)!!
        assertTrue(text.contains("[19653,2343]<0,253,0>想"))
        assertEquals(91, text.lineSequence().count { it.startsWith("[") && it.contains("<") })
    }

    @Test
    fun decodeKugouKrc_garbage_returnsNull() {
        val root = Json.parseToJsonElement("{\"content\":\"aGVsbG8=\"}").jsonObject
        assertNull(decodeKugouKrc(root))
        assertNull(decodeKugouKrc(Json.parseToJsonElement("{}").jsonObject))
    }
}
