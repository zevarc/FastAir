package com.mob.lee.fastair.fragment

import android.net.Uri
import android.view.View
import android.widget.Button
import com.mob.lee.fastair.R
import com.mob.lee.fastair.base.AppFragment
import com.mob.lee.fastair.utils.errorToast
import com.mob.lee.fastair.viewmodel.HomeViewModel

/**
 * “其他文件”标签页：通过系统 SAF 文件选择器选择任意文档/压缩包/APK 等并加入待发送列表。
 */
class FilePickFragment : AppFragment() {
    override val layout: Int = R.layout.fragment_file_pick
    override val defaultContainer: Int = -1

    private val viewModel by lazy {
        activityViewModel<HomeViewModel>()
    }

    private val picker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNullOrEmpty()) {
            return@registerForActivityResult
        }
        viewModel.addPickedUris(requireContext(), uris).observe(viewLifecycleOwner) { data ->
            if (data?.isSuccess() == true && (data.data ?: 0) > 0) {
                mParent?.mNavController?.navigate(R.id.beforeFragment)
            } else {
                requireContext().errorToast(R.string.no_file_to_send)
            }
        }
    }

    override fun setting() {
        view<Button>(R.id.btn_file_pick)?.setOnClickListener {
            picker.launch(arrayOf("*/*"))
        }
    }
}
