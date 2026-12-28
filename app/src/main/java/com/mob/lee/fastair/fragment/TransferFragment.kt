package com.mob.lee.fastair.fragment

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mob.lee.fastair.R
import com.mob.lee.fastair.adapter.RecordAdapter
import com.mob.lee.fastair.io.ProgressListener
import com.mob.lee.fastair.io.state.State
import com.mob.lee.fastair.service.BinderImpl
import com.mob.lee.fastair.service.FileService
import com.mob.lee.fastair.utils.errorToast
import com.mob.lee.fastair.viewmodel.TransferViewModel

class TransferFragment : ConnectFragment(), ProgressListener {
    override val layout: Int = R.layout.fragment_recyclerview
    private var mConntect: ServiceConnection? = null
    private var mService: FileService? = null
    private lateinit var mAdapter: RecordAdapter
    val mViewModel by lazy {
        viewModel<TransferViewModel>()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mViewModel.registerPermission(this)
    }

    override fun setting() {
        if (!ensureSessionStarted()) {
            navigation(R.id.discoverFragment)
            return
        }
        title(R.string.file_transfer)

        mAdapter = RecordAdapter(
            action = { mViewModel.rename(requireContext(), it) },
            onCancel = { record ->
                val service = mService
                if (null == service) {
                    mParent?.errorToast(R.string.disconnected)
                } else {
                    service.cancel(record.id)
                }
            },
            onRetry = { record ->
                val service = mService
                if (null == service) {
                    mParent?.errorToast(R.string.disconnected)
                } else {
                    service.retry(record.id)
                }
            }
        )
        view<RecyclerView>(R.id.rv_recyclerview)?.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = mAdapter
        }

        if (Build.VERSION.SDK_INT >= 33) {
            mViewModel.withPermission(this, Manifest.permission.POST_NOTIFICATIONS) {
                if (!it) {
                    requireContext().errorToast(R.string.notification_was_denied)
                }
            }
        }

        Intent(requireContext(), FileService::class.java).apply {
            mConntect = object : ServiceConnection {
                override fun onServiceDisconnected(name: ComponentName?) {

                }

                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    val binder = service as BinderImpl?
                    val fileService = binder?.mService as FileService?
                    mService = fileService
                    fileService?.mListener = this@TransferFragment
                }
            }
            requireActivity().bindService(this, mConntect!!, Context.BIND_IMPORTANT)
        }
    }

    override fun onStop() {
        super.onStop()
        mService?.mListener = null
        mService = null
        try {
            mConntect?.let {
                mParent?.unbindService(it)
            }
            mConntect = null
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun invoke(state: State) {
        val record = mViewModel.parseState(state)
        if (null == record) {
            //mParent?.errorToast(R.string.disconnected)
            return
        }
        mAdapter.update(record, state)
    }
}