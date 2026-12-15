package com.yieyu.core.nativebridge

/** JNI 动态绑定唯一入口（keep 钉死）：其余 bridge 类全部走
 * RegisterNatives，类名可被 R8 自由改名漂移，不进 .so。 */
internal object NativeBind {

    external fun nativeBind(target: Class<*>, id: Int): Boolean
}
