package com.yieyu.core.domain.util

/**
 * 防篡改自检的结论（app 层 TamperCheck 启动时写入，网络层只读）。
 *
 * 降级口径：[compromised] 只在「确凿」信号下为 true——签名证书与
 * 预期指纹不符（包被重打包），或进程内检出注入框架（Frida/Xposed
 * 类特征）。调试器附着、TracerPid、debuggable 构建只记录不降级：
 * 那多半是开发者自己或厂商调试工具，误杀正常用户的代价比放过
 * 一个调试会话大得多。
 *
 * 降级动作只有一个：网络层不再发出凭据头（Cookie / Authorization /
 * 网关密钥头），App 其余功能照常——不崩溃、不锁死、不弹吓人提示。
 * 理由：被注入/重打包的包里，凭据一旦发出就可能被中间层截获；
 * 匿名功能不受影响，用户至多觉得「登录失效了」。
 */
object SecurityState {

    /** true = 已确凿检出篡改/注入，凭据类请求头应被摘除 */
    @Volatile
    var compromised: Boolean = false
        private set

    /** 人读原因（只进日志，已脱敏口径：不含指纹全文/凭据） */
    @Volatile
    var reason: String = ""
        private set

    fun update(compromised: Boolean, reason: String) {
        this.compromised = compromised
        this.reason = reason
    }
}
