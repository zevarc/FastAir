package com.mob.lee.fastair.base

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

/**
 * 分享入口的解析状态：先跳转待传输页并显示加载中，解析完成后触发列表刷新。
 */
object SharePreparation {
    private val _loading = MutableLiveData(false)
    val loading: LiveData<Boolean> = _loading

    private val _changed = MutableLiveData(0L)
    val changed: LiveData<Long> = _changed

    private var generation = 0L

    fun start() {
        _loading.postValue(true)
    }

    fun finish() {
        _loading.postValue(false)
    }

    fun notifyTasksChanged() {
        generation += 1L
        _changed.postValue(generation)
    }
}
