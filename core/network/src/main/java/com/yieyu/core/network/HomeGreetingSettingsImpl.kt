package com.yieyu.core.network

import android.content.Context
import com.yieyu.core.domain.repository.HomeGreetingSettings
import com.yieyu.core.domain.util.GreetingPrefs
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 首页问候开关 + 昵称：本地 SharedPreferences，不联网、不上传（备份导出除外，用户主动）。 */
@Singleton
class HomeGreetingSettingsImpl @Inject constructor(
    @ApplicationContext context: Context,
) : HomeGreetingSettings {

    private val store = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _prefs = MutableStateFlow(
        GreetingPrefs(
            enabled = store.getBoolean(KEY_ENABLED, true),
            nickname = store.getString(KEY_NICKNAME, "").orEmpty(),
            signatureAnimation = store.getBoolean(KEY_SIGNATURE_ANIMATION, true),
        ).normalized(),
    )
    override val prefs: StateFlow<GreetingPrefs> = _prefs.asStateFlow()

    @Synchronized
    override fun update(transform: (GreetingPrefs) -> GreetingPrefs) {
        val next = transform(_prefs.value).normalized()
        if (next == _prefs.value) return
        _prefs.value = next
        store.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putString(KEY_NICKNAME, next.nickname)
            .putBoolean(KEY_SIGNATURE_ANIMATION, next.signatureAnimation)
            .apply()
    }

    private companion object {
        const val PREFS = "home_greeting"
        const val KEY_ENABLED = "greeting_enabled"
        const val KEY_NICKNAME = "nickname"
        const val KEY_SIGNATURE_ANIMATION = "signature_animation"
    }
}
