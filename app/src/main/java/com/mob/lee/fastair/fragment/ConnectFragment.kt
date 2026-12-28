package com.mob.lee.fastair.fragment

import com.mob.lee.fastair.R
import com.mob.lee.fastair.base.AppFragment
import com.mob.lee.fastair.base.ConnectionCoordinator
import com.mob.lee.fastair.viewmodel.DeviceViewModel

abstract class ConnectFragment : AppFragment() {

    protected fun ensureSessionStarted(): Boolean {
        val deviceViewModel = activityViewModel<DeviceViewModel>()
        return deviceViewModel.isConnected() &&
            ConnectionCoordinator.ensureSession(requireContext(), deviceViewModel.sessionSpec())
    }

    override fun setting() {
        if (!ensureSessionStarted()) {
            navigation(R.id.discoverFragment)
        } else {
            super.setting()
        }
    }
}