package com.mob.lee.fastair.base

import androidx.annotation.StringRes
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

/**
 * 连接/传输层向 UI 上报全局消息的单向事件通道。
 * 服务层没有 Activity 上下文，统一把消息资源 id 投递到这里，由 ContainerActivity 消费。
 */
object ConnectionEvents {
    private val _error = MutableLiveData<Int?>()
    val error: LiveData<Int?> = _error

    private val _message = MutableLiveData<Int?>()
    val message: LiveData<Int?> = _message

    fun report(@StringRes messageRes: Int) {
        _error.postValue(messageRes)
    }

    fun notify(@StringRes messageRes: Int) {
        _message.postValue(messageRes)
    }

    fun consume() {
        _error.value = null
    }

    fun consumeMessage() {
        _message.value = null
    }
}
