package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ChannelPlayUrlProvider
import com.yieyu.core.domain.repository.ResolveChannel
import kotlinx.coroutines.CancellationException

/**
 * 自定义源解析通道：实现 domain 的 [ChannelPlayUrlProvider] 并以
 * Hilt @IntoSet 注册，组装层（app 的 AppModule）按用户在设置里排的
 * 解析优先级调用；本类只管「脚本能不能出这首歌的直链」。
 *
 * 返回 null = 没有启用且声明该平台的脚本（通道无能为力，继续下一条）；
 * 抛 [CustomSourceException] = 脚本试了但失败（原因汇总给用户）。
 * 每个脚本内按音质梯子降档，交回的直链过 [LxProtocol.validatePlayUrl]
 * 后组装成与网关同形态的 [PlayUrl]，走现有播放链，不另开后门。
 */
class CustomSourceResolver(
    private val store: CustomSourceStore,
    private val http: SandboxHttpExecutor,
) : ChannelPlayUrlProvider {

    override val channel: ResolveChannel = ResolveChannel.CUSTOM

    override suspend fun resolve(song: Song, quality: AudioQuality): PlayUrl? {
        val code = LxProtocol.codeOf(song.source) ?: return null
        val candidates = store.sources.value.filter { it.enabled && code in it.musicUrlCodes }
        if (candidates.isEmpty()) return null
        var lastError: CustomSourceException? = null
        for (source in candidates) {
            val script = store.readScript(source.id)
            if (script == null) {
                lastError = CustomSourceException("自定义源「${source.meta.name}」的脚本文件丢失")
                store.recordError(source.id, lastError.message)
                continue
            }
            val declared = source.declaredSources.firstOrNull { it.code == code }
            val ladder = LxProtocol.qualityLadder(quality, declared?.qualitys ?: emptyList())
            for (word in ladder) {
                try {
                    val url = runScript(source, script, song, code, word)
                    store.recordError(source.id, null)
                    return PlayUrl(
                        url = url,
                        quality = LxProtocol.qualityOf(word, quality),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CustomSourceException) {
                    lastError = e
                    store.recordError(source.id, e.message)
                }
            }
        }
        throw lastError ?: CustomSourceException("自定义源解析失败")
    }

    private suspend fun runScript(
        source: CustomSource,
        script: String,
        song: Song,
        code: String,
        qualityWord: String,
    ): String {
        val sandbox = QuickJsSandbox(script, source.meta, http)
        try {
            sandbox.initialize()
            val raw = sandbox.dispatchMusicUrl(
                LxProtocol.requestEnvelopeJson(song, code, qualityWord),
            )
            return LxProtocol.validatePlayUrl(raw)
        } finally {
            sandbox.close()
        }
    }
}
