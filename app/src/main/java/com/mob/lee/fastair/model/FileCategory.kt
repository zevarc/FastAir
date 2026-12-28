package com.mob.lee.fastair.model

import com.mob.lee.fastair.R

/**
 * “其他文件”标签页只负责提供系统 SAF 文件选择入口，不参与 MediaStore 查询。
 */
class FileCategory : Category() {
    override val title: Int = R.string.category_file
}
