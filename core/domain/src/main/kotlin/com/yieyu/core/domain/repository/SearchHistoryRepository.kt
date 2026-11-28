package com.yieyu.core.domain.repository

/** 搜索历史的端口（实现放在数据层，用本地存储） */
interface SearchHistoryRepository {
    fun history(): List<String>
    fun add(keyword: String)
    fun clear()
}
