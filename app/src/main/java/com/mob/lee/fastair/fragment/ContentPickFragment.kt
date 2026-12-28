package com.mob.lee.fastair.fragment

import androidx.fragment.app.viewModels
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mob.lee.fastair.R
import com.mob.lee.fastair.adapter.FileAdapter
import com.mob.lee.fastair.adapter.SingleAdapter
import com.mob.lee.fastair.base.AppFragment
import com.mob.lee.fastair.viewmodel.CategoryUiState
import com.mob.lee.fastair.viewmodel.CategoryViewModel
import com.mob.lee.fastair.viewmodel.HomeViewModel

/**
 * Created by Andy on 2017/6/20.
 */
class ContentPickFragment : AppFragment() {
    override val layout: Int = R.layout.fragment_content_pick
    override val defaultContainer: Int = -1

    private val position: Int
        get() = arguments?.getInt("position", 0) ?: 0

    private val categoryViewModel: CategoryViewModel by viewModels {
        CategoryViewModel.factory(position)
    }

    private val homeViewModel: HomeViewModel by lazy {
        activityViewModel<HomeViewModel>()
    }

    override fun setting() {
        val pickContent = view<RecyclerView>(R.id.pickContent)
        val adapter = FileAdapter { record ->
            homeViewModel.toggleState(record)
        }
        pickContent?.layoutManager = LinearLayoutManager(context)
        pickContent?.adapter = SingleAdapter(R.layout.loading)

        categoryViewModel.uiState.observe(viewLifecycleOwner) { state ->
            when (state) {
                CategoryUiState.LOADING -> pickContent?.adapter = SingleAdapter(R.layout.loading)
                CategoryUiState.EMPTY, CategoryUiState.ERROR ->
                    pickContent?.adapter = SingleAdapter(R.layout.empty)
                CategoryUiState.CONTENT -> pickContent?.adapter = adapter
            }
        }
        categoryViewModel.recordsLiveData.observe(viewLifecycleOwner) { records ->
            adapter.replaceAll(records)
            if (categoryViewModel.uiState.value == CategoryUiState.CONTENT) {
                pickContent?.adapter = adapter
            }
        }
        homeViewModel.registerPage(categoryViewModel)
    }

    override fun onResume() {
        super.onResume()
        homeViewModel.bindActivePage(categoryViewModel)
        homeViewModel.requestPagePermissions(this, position) {
            if (isAdded && view != null) {
                homeViewModel.loadPage(categoryViewModel, requireContext())
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        homeViewModel.unregisterPage(categoryViewModel)
    }
}
