package com.mob.lee.fastair.utils

import android.content.Context
import android.content.SharedPreferences

/**
 * AndroidX PreferenceManager 默认使用的 SharedPreferences 文件：
 * ${packageName}_preferences，保持与原设置项完全兼容。
 */
fun Context.defaultSharedPreferences(): SharedPreferences =
    getSharedPreferences("${packageName}_preferences", Context.MODE_PRIVATE)
