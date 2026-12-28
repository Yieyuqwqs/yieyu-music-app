package com.yieyu.core.player

/**
 * 播放对外接口已归 domain（[com.yieyu.core.domain.playback.PlaybackEngine]），
 * 本文件只留旧名别名不断既有引用；新代码直接认 domain 接口。
 */
typealias MusicPlayer = com.yieyu.core.domain.playback.PlaybackEngine
typealias PlayMode = com.yieyu.core.domain.playback.PlayMode
typealias PlaybackState = com.yieyu.core.domain.playback.PlaybackState
typealias ResolvedSource = com.yieyu.core.domain.playback.ResolvedSource
typealias UrlNotReadyException = com.yieyu.core.domain.playback.UrlNotReadyException
typealias PlayUrlProvider = com.yieyu.core.domain.playback.PlayUrlProvider
typealias WaveformState = com.yieyu.core.domain.playback.WaveformState
