package com.yieyu.core.player.settings

import com.yieyu.core.domain.util.finiteCoerceIn

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 空间声场定位的持久化状态 */
data class SpatialPlacementState(
    val enabled: Boolean = false,
    /** 左右 -1..1 */
    val x: Float = 0f,
    /** 前后 -1（脑后远）..1（正前近） */
    val y: Float = 0f,
)

/** 空间声场定位的独立偏好存储。 */
@Singleton
class SpatialPlacementStore @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): SpatialPlacementState = SpatialPlacementState(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        x = clamp(prefs.getFloat(KEY_X, 0f)),
        y = clamp(prefs.getFloat(KEY_Y, 0f)),
    )

    fun save(state: SpatialPlacementState) {
        prefs.edit()
            .putBoolean(KEY_ENABLED, state.enabled)
            .putFloat(KEY_X, clamp(state.x))
            .putFloat(KEY_Y, clamp(state.y))
            .apply()
    }

    private fun clamp(value: Float): Float =
        value.finiteCoerceIn(-1f, 1f, 0f)

    private companion object {
        const val PREFS = "spatial_placement"
        const val KEY_ENABLED = "enabled"
        const val KEY_X = "x"
        const val KEY_Y = "y"
    }
}
