package com.yieyu.core.player.settings

import android.content.Context
import com.yieyu.core.domain.codec.EqPresetCodec
import com.yieyu.core.domain.model.EqCurve
import com.yieyu.core.domain.model.EqCurves
import com.yieyu.core.domain.repository.EqPresetStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 用户曲线的 SharedPreferences 实现。 */
@Singleton
class EqPresetStoreImpl @Inject constructor(
    @ApplicationContext context: Context,
) : EqPresetStore {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    private var cache: List<EqCurve>? = null

    override fun all(): List<EqCurve> = cache ?: load().also { cache = it }

    override fun save(curve: EqCurve): Boolean {
        val clean = EqCurves.normalize(curve) ?: return false
        // 同名覆盖：先删掉旧的，再追加到末尾（顺序 = 最近保存的在后）
        val next = all().filterNot { it.name == clean.name } + clean
        write(next)
        return true
    }

    override fun delete(name: String): Boolean {
        val current = all()
        val next = current.filterNot { it.name == EqCurves.sanitizeName(name) }
        return next.takeIf { it.size != current.size }?.let {
            write(it)
            true
        } ?: false
    }

    override fun exists(name: String): Boolean {
        val target = EqCurves.sanitizeName(name)
        return all().any { it.name == target }
    }

    private fun load(): List<EqCurve> =
        EqPresetCodec.decode(runCatching { prefs.getString(KEY, null) }.getOrNull())

    private fun write(curves: List<EqCurve>) {
        val normalized = EqCurves.normalizeAll(curves)
        // 落盘失败也不抛：界面这一帧照常显示，下一次保存会重写
        runCatching { prefs.edit().putString(KEY, EqPresetCodec.encode(normalized)).apply() }
        cache = normalized
    }

    private companion object {
        const val PREFS = "eq_presets"
        const val KEY = "user_curves_v1"
    }
}
