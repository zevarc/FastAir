package com.mob.lee.fastair.fragment

import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mob.lee.fastair.R
import com.mob.lee.fastair.adapter.FileAdapter
import com.mob.lee.fastair.adapter.SingleAdapter
import com.mob.lee.fastair.base.AppFragment
import com.mob.lee.fastair.base.SharePreparation
import com.mob.lee.fastair.utils.errorToast
import com.mob.lee.fastair.viewmodel.BeforeViewModel
import com.mob.lee.fastair.viewmodel.DeviceViewModel

class BeforeFragment : AppFragment() {
    override val layout: Int = R.layout.before_fragment
    val viewModel by lazy {
        viewModel<BeforeViewModel>()
    }

    override fun setting() {
        title(R.string.wait_for_transport_file)
        val loadingAdapter = SingleAdapter(R.layout.loading)
        val recycler = view<RecyclerView>(R.id.rv_before_content)
        val actionButton = view<View>(R.id.btn_before_action)
        recycler?.layoutManager = LinearLayoutManager(mParent)
        recycler?.adapter = loadingAdapter
        actionButton?.isEnabled = false

        viewModel.recordsLiveData.observe { records ->
            val list = records ?: emptyList()
            recycler?.adapter = FileAdapter {
                viewModel.toggle(it)
            }.apply { replaceAll(list) }
            actionButton?.isEnabled = list.isNotEmpty()
        }
        SharePreparation.loading.observe { loading ->
            if (true == loading) {
                recycler?.adapter = loadingAdapter
                actionButton?.isEnabled = false
            }
        }
        SharePreparation.changed.observe {
            viewModel.load(mParent)
        }

        actionButton?.setOnClickListener {
            viewModel.submit(mParent).observe { data ->
                if (data?.isSuccess() == true && (data.data ?: 0) > 0) {
                    activityViewModel<DeviceViewModel>().withConnectNavigation(
                        this,
                        R.id.transferFragment
                    ) {
                        putInt("target", R.id.transferFragment)
                    }
                } else {
                    mParent?.errorToast(R.string.select_nothing)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.load(mParent)
    }
}
