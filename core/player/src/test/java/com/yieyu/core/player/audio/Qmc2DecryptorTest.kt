package com.yieyu.core.player.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Qmc2DecryptorTest {

    // 向量来自真实本体交叉验证：RC4 首段与 lib_um_crypto_rust 的 test_qmc2_header
    // 同钥同密文（解密后全零），ekey 派生与 Map/RC4 流与 qmdec 本体同输入同输出。
    @Test
    fun rc4FirstSegment_matchesRustVector() {
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val key = ByteArray(512) { alphabet[it % alphabet.length].code.toByte() }
        val data = (
            "9ZOu8q7k6QSmzfSKfPi4gl3zUb5Z2uOhDRmeun9R0zhbsY9HUWs2ZpdPNRjcM97vrGdMbm" +
                "XhuG7VikJyfcp9Y4CkE2Z18wpCQyjb23eXJM3NpbbgLTxddwnr7AT9BRG2"
            ).toByteArray(Charsets.US_ASCII)
        Qmc2Decryptor.fromKey(key).decrypt(data, 0, data.size, 0L)
        assertTrue(data.all { it == 0.toByte() })
    }

    @Test
    fun ekey704_derivesRc4KeyAndStream() {
        val ekey = "CzBVep/E6Q4zWH2ix+wRNluApcrvFDleg6jN8hc8YYar0PUaP2SJrtP4HUJnjLHW+yBFao+02f4jSG2S" +
            "t9wBJktwlbrfBClOc5i94gcsUXabwOUKL1R5nsPoDTJXfKHG6xA1Wn+kye4TOF2Cp8zxFjtgharP9Bk+Y4it0vccQWaLsNX6H0RpjrPY/SJHbJG22wAlSm+Uud4DKE1yl7zhBitQdZq/5AkuU3idwucMMVZ7oMXqDzRZfqPI7RI3XIGmy/AVOl+Eqc7zGD1ih6zR9htAZYqv1PkeQ2iNstf8IUZrkLXa/yRJbpO43QInTHGWu+AFKk90mb7jCC1Sd5zB5gswVXqfxOkOM1h9osfsETZbgKXK7xQ5XoOozfIXPGGGq9D1Gj9kia7T+B1CZ4yx1vsgRWqPtNn+I0htkrfcASZLcJW63wQpTnOYveIHLFF2m8DlCi9UeZ7D6A0yV3yhxusQNVp/pMnuEzhdgqfM8RY7YIWqz/QZPmOIrdL3HEFmi7DV+h9EaY6z2P0iR2yRttsAJUpvlLneAyhNcpe84QYrUHWav+QJLlN4ncLnDDFWe6DF6g80WX6jyO0SN1yBpsvwFTpfhKnO8xg9Yoes0fYbQGWKr9T5HkNojbLX/CFGa5C12v8kSW6TuN0CJ0xxlrvgBSpPdJm+4wgtUnecweYLMFV6n8TpDjNYfaLH7BE2"
        val decryptor = Qmc2Decryptor.fromEkey(ekey)!!
        val head = ByteArray(32)
        decryptor.decrypt(head, 0, head.size, 0L)
        assertArrayEquals(
            intArrayOf(
                112, 188, 175, 128, 10, 187, 159, 7, 155, 59, 22, 220, 147, 213, 119, 90,
                202, 211, 172, 199, 43, 85, 11, 185, 229, 200, 144, 94, 152, 73, 124, 97,
            ).map { it.toByte() }.toByteArray(),
            head,
        )
        // seek 到分段边界单独解，与整段解的同位置切片一致
        val atSegment = ByteArray(32)
        decryptor.decrypt(atSegment, 0, atSegment.size, 5_120L)
        assertArrayEquals(
            intArrayOf(
                45, 214, 62, 180, 54, 69, 239, 154, 167, 30, 66, 38, 189, 127, 213, 50,
                5, 181, 20, 5, 22, 254, 153, 19, 185, 122, 181, 19, 36, 15, 8, 170,
            ).map { it.toByte() }.toByteArray(),
            atSegment,
        )
    }

    @Test
    fun ekeyShort_derivesMapKeyAndStream() {
        val ekey = "BzxxptsQRXqv5BlOg7jtIleMwfYrYJXK/zRpntMIPXKn3BFGe7DlGk+Eue4jWI3C9yxhlssANWqf1Ak+" +
            "c6jdEkd8seYbUIW67yRZjsP4LWKXzAE2a6DVCj90qd4TSH2y5xxRhrvwJVqPxPkuY5jNAjdsodYLQHWq3xRJfrPoHVKHvPEmW5DF+g=="
        val data = ByteArray(32)
        Qmc2Decryptor.fromEkey(ekey)!!.decrypt(data, 0, data.size, 0L)
        assertArrayEquals(
            intArrayOf(
                131, 0, 55, 1, 2, 129, 50, 0, 130, 193, 255, 131, 227, 130, 164, 224,
                86, 194, 0, 44, 121, 48, 131, 24, 254, 191, 124, 255, 1, 133, 255, 1,
            ).map { it.toByte() }.toByteArray(),
            data,
        )
    }

    @Test
    fun badEkey_returnsNullNotFakeDecryptor() {
        assertNull(Qmc2Decryptor.fromEkey(""))
        assertNull(Qmc2Decryptor.fromEkey("not base64!!"))
        assertNull(Qmc2Decryptor.fromEkey("aGVsbG8="))
    }
}
