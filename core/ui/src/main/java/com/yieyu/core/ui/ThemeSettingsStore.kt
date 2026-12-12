package com.yieyu.core.ui

import android.content.Context
import com.yieyu.core.domain.codec.ThemeSettingsCodec
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 主题偏好落盘：统一偏好文件 + schema 版本（在编解码里）。
 *
 * 启动时同步读一次（小文件，首帧就是用户主题，不闪默认色），
 * 之后每次 update 先更新 StateFlow 即时预览，再异步 apply 落盘。
 * 背景图路径指向的文件若已被删（清理工具等），读回时自动清掉该项，
 * 不让 UI 对着不存在的文件渲染空白。
 */
@Singleton
class ThemeSettingsStore @Inject constructor(
    @ApplicationContext context: Context,
) : ThemeSettingsRepository {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    override val settings: StateFlow<ThemeSettings> = _settings.asStateFlow()

    private fun load(): ThemeSettings {
        val decoded = ThemeSettingsCodec.decode(prefs.getString(KEY_THEME, null))
        // 指向已删文件的路径清掉，不让 UI 对着不存在的文件渲染空白
        return decoded.copy(
            backgroundImagePath = decoded.backgroundImagePath
                ?.takeIf { File(it).isFile },
            backgroundVideoPath = decoded.backgroundVideoPath
                ?.takeIf { File(it).isFile },
            backgroundVideoPosterPath = decoded.backgroundVideoPosterPath
                ?.takeIf { File(it).isFile },
        )
    }

    // update 本身原子，但随后读 value 落盘不在同一临界区：并发改时
    // 旧快照可能后落盘，重启后设置回退。串行化整段
    @Synchronized
    override fun update(transform: (ThemeSettings) -> ThemeSettings) {
        _settings.update { transform(it).normalized() }
        prefs.edit()
            .putString(KEY_THEME, ThemeSettingsCodec.encode(_settings.value))
            .apply()
    }

    override fun reset() {
        val old = _settings.value
        update { ThemeSettings() }
        // 恢复起始参数后旧背景图/视频/海报文件一并清掉，不留孤儿占空间
        listOf(
            old.backgroundImagePath,
            old.backgroundVideoPath,
            old.backgroundVideoPosterPath,
        ).forEach { path -> path?.let { runCatching { File(it).delete() } } }
    }

    private companion object {
        const val PREFS_NAME = "yieyu_preferences"
        const val KEY_THEME = "theme_settings"
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class ThemeSettingsModule {
    @Binds
    abstract fun bindThemeSettingsRepository(
        impl: ThemeSettingsStore,
    ): ThemeSettingsRepository
}
