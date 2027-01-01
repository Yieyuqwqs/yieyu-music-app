package com.yieyu.core.network.config

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteConfigSignatureTest {
    private val pair = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()
    private val publicBase64 = Base64.getEncoder().encodeToString(pair.public.encoded)

    private fun signed(config: RemoteConfig): RemoteConfig {
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private)
            update(RemoteConfigSignature.canonical(config).toByteArray(Charsets.UTF_8))
            Base64.getEncoder().encodeToString(sign())
        }
        return config.copy(signature = sig)
    }

    @Test
    fun signedConfigVerifiesAndTamperingFails() {
        val config = signed(RemoteConfig(version = 3, note = "公告"))
        assertTrue(RemoteConfigSignature.verify(config, publicBase64))
        assertFalse(
            RemoteConfigSignature.verify(config.copy(baseUrl = "https://evil.invalid"), publicBase64),
        )
    }

    @Test
    fun unsignedConfigIsRejected() {
        assertFalse(RemoteConfigSignature.verify(RemoteConfig(version = 3), publicBase64))
    }
}
