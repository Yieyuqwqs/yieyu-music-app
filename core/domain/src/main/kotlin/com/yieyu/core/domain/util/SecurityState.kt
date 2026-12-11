package com.yieyu.core.domain.util

/**
 * 防篡改自检的结论（app 层 TamperCheck 启动时写入，网络层只读）。
 *
 * 降级口径：[compromised] 只在「确凿」信号下为 true——**仅**签名
 * 证书与预期指纹不符（包被重打包）这一条。注入框架特征
 * （Frida/Xposed/LSPosed）、调试器附着、TracerPid、debuggable
 * 构建一律只记录不降级：
 * - 本 App 的 Lyricon 歌词推送本身就要求用户装 LSPosed，玩机用户
 *   进程里有 lsposed/xposed 特征是正常状态，不是篡改证据；
 *   拿它摘 Cookie/网关密钥头，等于让这批用户「放不了歌」
 *   （2026-12-12 真机报告的头号嫌疑，正是 release 包 + LSPosed）。
 * - 用户在自己进程里注入，截获的也只是他自己的凭据；
 *   真正要防的是重打包分发，那条由签名判定覆盖。
 * - 误杀正常用户的代价（播放全灭）远大于放过一个注入会话。
 *
 * 降级动作只有一个：网络层不再发出凭据头（Cookie / Authorization /
 * 网关密钥头），App 其余功能照常——不崩溃、不锁死、不弹吓人提示。
 * 理由：被注入/重打包的包里，凭据一旦发出就可能被中间层截获；
 * 匿名功能不受影响，用户至多觉得「登录失效了」。
 */
object SecurityState {

    /** true = 已确凿检出重打包（签名不符），凭据类请求头应被摘除 */
    @Volatile
    var compromised: Boolean = false
        private set

    /** 人读原因（只进日志，已脱敏口径：不含指纹全文/凭据） */
    @Volatile
    var reason: String = ""
        private set

    /**
     * 降级判定（纯函数，单测钉住）：只有「非 debug 构建 + 签名确凿
     * 不符」才降级。注入掩码/调试器/TracerPid 不进这个函数——
     * 它们是软信号，只进日志。debug 永不降级（本地签名必然与
     * 正式指纹不同）；签名未判定（null：未注入预期指纹/读不到
     * 证书）也不降级，宁可放过不可误杀。
     */
    fun decideCompromised(debuggable: Boolean, signatureMatches: Boolean?): Boolean =
        !debuggable && signatureMatches == false

    fun update(compromised: Boolean, reason: String) {
        this.compromised = compromised
        this.reason = reason
    }
}
