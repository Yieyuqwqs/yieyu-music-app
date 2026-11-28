package com.yieyu.core.domain.repository

/** 自建 API 的运行时配置（优先于 BuildConfig 默认值） */
interface RemoteApiSettings {
    fun baseUrl(): String
    fun apiKey(): String
    fun keyHeader(): String
    fun keyInQuery(): Boolean
    fun isCustomized(): Boolean
    fun update(baseUrl: String, apiKey: String, keyHeader: String, keyInQuery: Boolean)
    fun reset()
}
