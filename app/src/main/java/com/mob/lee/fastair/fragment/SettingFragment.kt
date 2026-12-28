package com.mob.lee.fastair.fragment

import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.mob.lee.fastair.R
import com.mob.lee.fastair.base.AppFragment
import com.mob.lee.fastair.utils.defaultSharedPreferences

class SettingFragment : AppFragment() {
    override val layout: Int = R.layout.fragment_setting

    override fun setting() {
        title(R.string.settings)
        val prefs = requireContext().defaultSharedPreferences()
        val rewriteKey = getString(R.string.key_default_rewrite)
        val switch = view<SwitchCompat>(R.id.switch_rewrite)
        switch?.isChecked = prefs.getBoolean(rewriteKey, false)
        switch?.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(rewriteKey, checked).apply()
        }
        view<View>(R.id.row_download)?.setOnClickListener {
            mParent?.mNavController?.navigate(R.id.pathPickFragment)
        }
    }

    override fun onResume() {
        super.onResume()
        updateDownloadSummary()
    }

    private fun updateDownloadSummary() {
        val prefs = requireContext().defaultSharedPreferences()
        val value = prefs.getString(getString(R.string.key_default_download), null)
        val summary = if (value?.startsWith("content://") == true) {
            Uri.decode(Uri.parse(value).lastPathSegment ?: value)
        } else {
            value
        }
        view<TextView>(R.id.tv_download_summary)?.text =
            summary?.takeIf { it.isNotBlank() } ?: getString(R.string.default_download_dir)
    }
}
