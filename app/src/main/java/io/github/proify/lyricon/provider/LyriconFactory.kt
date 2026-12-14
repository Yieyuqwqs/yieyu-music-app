/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.provider

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import io.github.proify.lyricon.provider.internal.LyriconProviderImpl
import io.github.proify.lyricon.provider.internal.registration.CentralBootReceiver

/** 创建 [LyriconProvider] 的工厂。@since 0.1.80； */
object LyriconFactory {

    /** 使用基础字段创建歌词提供端。Android 8.1 以下系统不支持当前 Binder/SharedMemory 通道，
     * 会返回空实现。 */
    fun createProvider(
        context: Context,
        providerPackageName: String = context.packageName,
        playerPackageName: String = providerPackageName,
        logo: ProviderLogo? = null,
        metadata: ProviderMetadata? = null,
        processName: String? = getCurrentProcessName(context),
        providerService: ProviderService? = null,
        centralPackageName: String = ProviderConstants.SYSTEM_UI_PACKAGE_NAME,
    ): LyriconProvider = createProvider(
        context,
        ProviderInfo(
            providerPackageName = providerPackageName,
            playerPackageName = playerPackageName,
            logo = logo,
            metadata = metadata,
            processName = processName
        ),
        providerService,
        centralPackageName
    )

    /** 使用完整 [ProviderInfo] 创建歌词提供端。@param context 用于注册中心服务广播接
     * 收器的上下文。 */
    fun createProvider(
        context: Context,
        providerInfo: ProviderInfo,
        providerService: ProviderService? = null,
        centralPackageName: String = ProviderConstants.SYSTEM_UI_PACKAGE_NAME,
    ): LyriconProvider {

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            initialize(context)

            return LyriconProviderImpl(
                context,
                providerInfo,
                providerService,
                centralPackageName
            )
        }

        return EmptyProvider(providerInfo)
    }

    /** 初始化中央启动广播接收器（幂等）。 */
    private fun initialize(context: Context) {
        if (!CentralBootReceiver.isInitialized) {
            CentralBootReceiver.initialize(context)
        }
    }

    /** 读取当前进程名；Android 9 以下回退到 ActivityManager 遍历。 */
    private fun getCurrentProcessName(context: Context): String? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            val pid = android.os.Process.myPid()
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
        }
    }
}
