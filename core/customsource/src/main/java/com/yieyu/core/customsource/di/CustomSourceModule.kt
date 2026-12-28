package com.yieyu.core.customsource.di

import android.content.Context
import com.yieyu.core.customsource.CustomSourceResolver
import com.yieyu.core.customsource.CustomSourceStore
import com.yieyu.core.customsource.OkHttpSandboxExecutor
import com.yieyu.core.customsource.ScriptHealthProber
import com.yieyu.core.customsource.SandboxHttpExecutor
import com.yieyu.core.domain.repository.ChannelPlayUrlProvider
import com.yieyu.core.domain.repository.ScriptContentProvider
import com.yieyu.core.domain.repository.RemoteApiSettings
import dagger.Module
import dagger.Provides
import dagger.multibindings.IntoSet
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton
import okhttp3.OkHttpClient

/** 自定义源装配。网络出口复用全 App 的 OkHttpClient：明文守卫拦截器挂在它上面，脚本请求与其它请求同一把锁；
 * 不另建客户端，就没有第二条绕过守卫的通道。脚本文件放 App 私有目录，不与账号数据混放。 */
@Module
@InstallIn(SingletonComponent::class)
object CustomSourceModule {

    @Provides
    @Singleton
    fun provideSandboxHttp(
        client: OkHttpClient,
        settings: RemoteApiSettings,
    ): SandboxHttpExecutor = OkHttpSandboxExecutor(
        client,
        allowCleartext = { settings.allowCleartext() },
        allowPrivateNetwork = { settings.allowScriptPrivateNetwork() },
    )

    @Provides
    @Singleton
    fun provideCustomSourceStore(
        @ApplicationContext context: Context,
        http: SandboxHttpExecutor,
    ): CustomSourceStore = CustomSourceStore(
        directory = File(context.filesDir, "custom_sources"),
        http = http,
    )

    @Provides
    @Singleton
    fun provideCustomSourceResolver(
        store: CustomSourceStore,
        http: SandboxHttpExecutor,
    ): CustomSourceResolver = CustomSourceResolver(store, http)

    /** 探活执行器：诊断路径专用，复用共享客户端（探活派生时摘明文守卫对齐真实拉流，封禁校验保留） */
    @Provides
    @Singleton
    fun provideScriptHealthProber(client: OkHttpClient): ScriptHealthProber =
        ScriptHealthProber(client)

    /** 注册进解析通道集合：组装层按用户排序调用，未装脚本时 resolve 返回 null 跳过 */
    @Provides
    @IntoSet
    fun provideCustomChannel(resolver: CustomSourceResolver): ChannelPlayUrlProvider = resolver

    /** lyric/pic 动作注册进歌词链兜底集合，未装脚本时返回 null 跳过 */
    @Provides
    @IntoSet
    fun provideScriptContent(resolver: CustomSourceResolver): ScriptContentProvider = resolver
}

/** 设置页入口预检用：非 composable 层先把单例 [CustomSourceStore] 构造出来，
 * 注入/类加载失败在进组合前就暴露，入口只降级这一小节。 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface CustomSourceEntryPoint {
    fun customSourceStore(): CustomSourceStore
}
