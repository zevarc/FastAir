package com.mob.lee.fastair.fragment

import com.mob.lee.fastair.utils.defaultSharedPreferences
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import com.mob.lee.fastair.R
import com.mob.lee.fastair.base.AppFragment
import com.mob.lee.fastair.utils.errorToast
import com.mob.lee.fastair.utils.successToast

/**
 * 通过 SAF 选择接收文件的保存目录，不再直接浏览/写外部存储路径。
 */
class PathPickFragment : AppFragment() {
    override val layout: Int = R.layout.fragment_path_pick

    private lateinit var picker: ActivityResultLauncher<Uri?>
    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        picker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (null == uri) {
                mParent?.onBackPressedDispatcher?.onBackPressed()
                return@registerForActivityResult
            }
            val resolver = requireContext().contentResolver
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            val persisted = try {
                resolver.takePersistableUriPermission(uri, flags)
                true
            } catch (e: Exception) {
                try {
                    resolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                    true
                } catch (e2: Exception) {
                    false
                }
            }
            if (!persisted) {
                mParent?.errorToast(R.string.no_permission_to_scan)
                mParent?.onBackPressedDispatcher?.onBackPressed()
                return@registerForActivityResult
            }
            requireContext().defaultSharedPreferences()
                .edit()
                .putString(getString(R.string.key_default_download), uri.toString())
                .apply()
            mParent?.successToast(getString(R.string.path_setting_success, uri.toString()))
            mParent?.onBackPressedDispatcher?.onBackPressed()
        }
    }

    override fun setting() {
        title(R.string.choose_save_path)
    }

    override fun onResume() {
        super.onResume()
        if (!launched) {
            launched = true
            picker.launch(null)
        }
    }
}
