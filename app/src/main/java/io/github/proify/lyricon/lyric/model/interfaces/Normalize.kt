/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.proify.lyricon.lyric.model.interfaces

/** 规范化契约。实现类通过 [normalize] 返回一个规范化后的深拷贝：实现通常遵循"先 `deepCopy()`、
 * 再就地修正" 的模式，因此原始对象及其嵌套结构不会被修改。 */
interface Normalize<T : Normalize<T>> {
    /** 规范化对象。返回规范化后的深拷贝；原对象不受影响。@return 规范化后的深拷贝； */
    fun normalize(): T
}
