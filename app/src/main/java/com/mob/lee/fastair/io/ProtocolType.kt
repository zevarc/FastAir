package com.mob.lee.fastair.io

/**
 * Created by Andy on 2018/1/16.
 */
class ProtocolType {

    companion object {
        /*字节*/
        @JvmStatic
        val B: Byte = 0x01

        /*短整型*/
        @JvmStatic
        val S: Byte = (0x01 shl 1).toByte()

        /*整形*/
        @JvmStatic
        val I: Byte = (0x01 shl 2).toByte()

        /*长整形*/
        @JvmStatic
        val L: Byte = (0x01 shl 3).toByte()

        /*浮点*/
        @JvmStatic
        val F: Byte = (0x01 shl 4).toByte()

        /*高精度*/
        @JvmStatic
        val D: Byte = (0x01 shl 5).toByte()

        /*字符串*/
        @JvmStatic
        val W: Byte = (0x01 shl 6).toByte()

        /*分割符用*/
        @JvmStatic
        val E: Byte = 0x0

        /*心跳，用于探测对端存活*/
        @JvmStatic
        val HEARTBEAT: Byte = 0x81.toByte()

        /*握手：协议版本、服务类型、设备标识*/
        @JvmStatic
        val HELLO: Byte = 0x82.toByte()

        /*握手拒绝：对端忙/不兼容*/
        @JvmStatic
        val HELLO_REJECT: Byte = 0x83.toByte()

        /*文件传输协议 v2 控制帧*/
        @JvmStatic
        val FILE_BEGIN: Byte = 0x84.toByte()

        @JvmStatic
        val FILE_ACCEPT: Byte = 0x85.toByte()

        @JvmStatic
        val FILE_DATA: Byte = 0x86.toByte()

        @JvmStatic
        val FILE_END: Byte = 0x87.toByte()

        @JvmStatic
        val FILE_DONE: Byte = 0x88.toByte()

        @JvmStatic
        val FILE_ERROR: Byte = 0x89.toByte()

        @JvmStatic
        val FILE_CANCEL: Byte = 0x8A.toByte()
    }
}