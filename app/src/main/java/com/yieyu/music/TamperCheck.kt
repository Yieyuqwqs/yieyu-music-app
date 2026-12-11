package com.yieyu.music

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import android.util.Log
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.domain.util.SecurityState
import com.yieyu.core.nativebridge.NativeSecurity
import java.security.MessageDigest

/**
 * 启动防篡改自检：签名证书指纹 / 调试器 / ptrace / 注入框架。
 *
 * 处置口径（与 [SecurityState] 一致，宁可放过不可误杀）：
 * - **确凿信号才降级**：只有签名与预期指纹不符（重打包）一条。
 *   降级 = 网络层摘凭据头，App 照常可用，不崩不锁。
 * - **软信号只记日志**：注入框架特征（Frida/Xposed/LSPosed）、
 *   调试器附着、TracerPid、debuggable 构建。尤其 LSPosed：
 *   Lyricon 歌词推送要求用户装它，进程里有其特征是正常状态；
 *   拿它摘头会让玩机用户解析全灭（「放不了歌」真机报告）。
 * - **debug 构建永不降级**：本地签名与正式指纹必然不同，强制校验
 *   只会让开发版自废武功。判定同时认 FLAG_DEBUGGABLE 与
 *   BuildConfig.DEBUG，任一为真即按 debug 处理。
 * - **预期指纹未注入时签名项不判**：正式 keystore 就绪前
 *   BuildConfig.EXPECTED_CERT_SHA256 为空，此时只记录实际指纹
 *   前缀供配置时抄录，绝不凭空判篡改。
 *
 * 诚实边界：自检代码本身在包里，Frida hook 掉返回值就能绕过；
 * 它的价值是让「重打包塞广告/偷 cookie」的低成本分发失效，
 * 不是防住定向攻击。真正的防线仍是客户端不放秘密。
 */
object TamperCheck {

    private const val TAG = "yieyu-security"

    data class Report(
        val debuggable: Boolean,
        val debuggerAttached: Boolean,
        val tracerPid: Int,
        val injectionMask: Int,
        /** null = 未注入预期指纹，未判定 */
        val signatureMatches: Boolean?,
        val compromised: Boolean,
    )

    /** 启动时跑一次（主进程）；任何异常都吞掉按未检出处理，绝不拖垮启动 */
    fun run(context: Context): Report {
        val report = runCatching { check(context) }.getOrElse {
            Report(
                debuggable = false, debuggerAttached = false, tracerPid = 0,
                injectionMask = 0, signatureMatches = null, compromised = false,
            )
        }
        SecurityState.update(
            compromised = report.compromised,
            // 只有签名不符进降级原因；注入掩码是软信号，只出现在下面日志里
            reason = if (report.compromised) "signature-mismatch" else "",
        )
        // 只记布尔/掩码，不记指纹全文与任何凭据；再过一遍脱敏兜底
        Log.w(
            TAG,
            LogRedactor.redact(
                "tamper-check debuggable=${report.debuggable} " +
                    "debugger=${report.debuggerAttached} tracerPid=${report.tracerPid} " +
                    "injectionMask=${report.injectionMask} " +
                    "signatureMatches=${report.signatureMatches} " +
                    "compromised=${report.compromised}",
            ),
        )
        return report
    }

    private fun check(context: Context): Report {
        // 双保险：manifest 的 debuggable 标志与构建类型任一为真都算 debug，
        // debug 永不降级（见 SecurityState.decideCompromised）
        val debuggable = BuildConfig.DEBUG ||
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val debuggerAttached = Debug.isDebuggerConnected() || Debug.waitingForDebugger()
        val tracerPid = NativeSecurity.tracerPid()
        val injectionMask = NativeSecurity.injectionMask()
        val signatureMatches = signatureMatches(context)
        // 注入掩码/调试器/TracerPid 只记录不降级：LSPosed 是本 App
        // Lyricon 功能的正常前置，拿它摘凭据头 = 玩机用户放不了歌
        val compromised = SecurityState.decideCompromised(debuggable, signatureMatches)
        return Report(
            debuggable = debuggable,
            debuggerAttached = debuggerAttached,
            tracerPid = tracerPid,
            injectionMask = injectionMask,
            signatureMatches = signatureMatches,
            compromised = compromised,
        )
    }

    /**
     * 实际签名证书 SHA-256 是否在预期集合内。
     * 预期集合构建期注入（EXPECTED_CERT_SHA256，逗号分隔，冒号/大小写
     * 不敏感）；为空返回 null（未判定）。多证书（轮换期）任一命中即过。
     */
    private fun signatureMatches(context: Context): Boolean? {
        val expected = BuildConfig.EXPECTED_CERT_SHA256.split(',')
            .map { it.replace(":", "").trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        if (expected.isEmpty()) return null
        val actual = runCatching { signingCertSha256(context) }.getOrDefault(emptyList())
        // 读不到证书（PackageManager 异常/signingInfo 为空）= 未判定，
        // 不能当「不符」处理：空集合 any{} 恒 false 会把正常包误判重打包
        if (actual.isEmpty()) return null
        return actual.any { it in expected }
    }

    private fun signingCertSha256(context: Context): List<String> {
        val pm = context.packageManager
        val certs: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
            val signing = info.signingInfo ?: return emptyList()
            val signers = if (signing.hasMultipleSigners()) {
                signing.apkContentsSigners
            } else {
                signing.signingCertificateHistory
            }
            signers.map { it.toByteArray() }
        } else {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNATURES,
            )
            @Suppress("DEPRECATION")
            info.signatures?.map { it.toByteArray() } ?: emptyList()
        }
        return certs.map { bytes ->
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
        }
    }
}
