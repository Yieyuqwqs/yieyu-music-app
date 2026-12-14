package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.EqCurve

/** 用户自存均衡曲线的存取。只四件事：读全部、存一条（同名覆盖）、删一条、判断有没有。 */
interface EqPresetStore {

    fun all(): List<EqCurve>

    fun save(curve: EqCurve): Boolean

    fun delete(name: String): Boolean

    fun exists(name: String): Boolean
}
