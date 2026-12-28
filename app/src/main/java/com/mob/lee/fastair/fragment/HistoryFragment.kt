package com.mob.lee.fastair.fragment

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mob.lee.fastair.R
import com.mob.lee.fastair.adapter.RecordAdapter
import com.mob.lee.fastair.base.AppFragment
import com.mob.lee.fastair.service.BinderImpl
import com.mob.lee.fastair.service.FileService
import com.mob.lee.fastair.utils.errorToast
import com.mob.lee.fastair.viewmodel.TransferViewModel

/**
 * Created by Andy on 2017/8/31.
 */
class HistoryFragment : AppFragment() {
    override val layout: Int = R.layout.fragment_recyclerview
    val viewModel by lazy {
        viewModel<TransferViewModel>()
    }

    private var mService: FileService? = null
    private var mConnection: ServiceConnection? = null

    override fun setting() {
        title(R.string.transfer_history)

        val adapter = RecordAdapter(
            action = { viewModel.rename(requireContext(), it) },
            onRetry = { record ->
                val service = mService
                if (null == service) {
                    requireContext().errorToast(R.string.disconnected)
                } else {
                    service.retry(record.id)
                }
            }
        )
        val rv_recyclerview = view<RecyclerView>(R.id.rv_recyclerview)
        rv_recyclerview?.layoutManager = LinearLayoutManager(context)
        rv_recyclerview?.adapter = adapter

        viewModel.histories(mParent).observe {
            adapter.add(it.data)
        }
    }

    override fun onStart() {
        super.onStart()
        val context = context ?: return
        mConnection = object : ServiceConnection {
            override fun onServiceDisconnected(name: ComponentName?) {
                mService = null
            }

            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                mService = (service as? BinderImpl)?.mService as? FileService
            }
        }.also {
            try {
                context.bindService(
                    Intent(context, FileService::class.java),
                    it,
                    Context.BIND_AUTO_CREATE
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        mService = null
        mConnection?.let {
            try {
                context?.unbindService(it)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        mConnection = null
    }
}
