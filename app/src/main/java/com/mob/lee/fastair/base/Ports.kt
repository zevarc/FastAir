package com.mob.lee.fastair.base

/**
 * 各服务监听的端口集中定义，避免 FileService 与本地 HTTP HostService
 * 同时绑定同一端口导致连接永久失败。
 */
object Ports {
    const val FILE = 9527
    const val MESSAGE = 9528
    const val HTTP = 9533
}
