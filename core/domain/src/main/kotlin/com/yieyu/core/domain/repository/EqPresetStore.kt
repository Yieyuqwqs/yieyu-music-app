package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.EqCurve

/**
 * 用户自存均衡曲线的存取。
 *
 * 只四件事：读全部、存一条（同名覆盖）、删一条、判断有没有。
 * 放在域层做接口，实现留在 `core:player`（SharedPreferences），
 * 这样界面层不碰存储细节，测试也能给个假实现。
 *
 * 约定：
 * - [save] 会先做 [com.yieyu.core.domain.model.EqCurves.normalize]；
 *   曲线不合格返回 false，**不落盘**（绝不存一条半成品）
 * - [delete] 名不存在返回 false，不抛异常
 * - [all] 顺序 = 保存顺序（界面按插入顺序排列，不按字典序）
 */
interface EqPresetStore {

    fun all(): List<EqCurve>

    fun save(curve: EqCurve): Boolean

    fun delete(name: String): Boolean

    fun exists(name: String): Boolean
}
