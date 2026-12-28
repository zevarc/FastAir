package com.mob.lee.fastair.io.transfer

import com.mob.lee.fastair.io.ProtocolByte
import com.mob.lee.fastair.io.Writer

/** 将一帧作为单个写任务提交给 SocketService 的 Writer。 */
class SingleFrameWriter(private val frame: ProtocolByte) : Writer {
    private var remaining = true

    override fun hasNext(): Boolean = remaining

    override fun next(): ProtocolByte = frame.also { remaining = false }

    override fun cancel(cause: Exception) {
        remaining = false
    }
}
