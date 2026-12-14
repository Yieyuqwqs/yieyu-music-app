package com.yieyu.core.domain.util

/** 防篡改自检的结论（app 层 TamperCheck 启动时写入，网络层只读）。降级口径：
 * [compromised] 只在「确凿」信号下为 true——仅签名证书与预期指纹不符（包被重打包）这一条。 */
object SecurityState {

    /** true = 已确凿检出重打包（签名不符），凭据类请求头应被摘除 */
    @Volatile
    var compromised: Boolean = false
        private set

    /** 人读原因（只进日志，已脱敏口径：不含指纹全文/凭据） */
    @Volatile
    var reason: String = ""
        private set

    /** 降级判定（纯函数，单测钉住）：只有「非 debug 构建 + 签名确凿不符」才降级。注入掩码/调试器/
     * TracerPid 不进这个函数——它们是软信号，只进日志。 */
    fun decideCompromised(debuggable: Boolean, signatureMatches: Boolean?): Boolean =
        !debuggable && signatureMatches == false

    fun update(compromised: Boolean, reason: String) {
        this.compromised = compromised
        this.reason = reason
    }
}
