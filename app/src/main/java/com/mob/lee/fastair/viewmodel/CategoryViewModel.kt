package com.mob.lee.fastair.viewmodel

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mob.lee.fastair.model.Record
import com.mob.lee.fastair.repository.StorageDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class CategoryUiState {
    LOADING,
    CONTENT,
    EMPTY,
    ERROR
}

/**
 * 每个首页标签页独立持有自己的列表/加载状态，避免快速切换时不同分类互相覆盖。
 */
class CategoryViewModel(val position: Int) : ViewModel() {

    private val dataSource = StorageDataSource()
    private val records = ArrayList<Record>()
    private var loadJob: Job? = null

    private val _recordsLiveData = MutableLiveData<List<Record>>()
    val recordsLiveData: LiveData<List<Record>> = _recordsLiveData

    private val _uiState = MutableLiveData(CategoryUiState.LOADING)
    val uiState: LiveData<CategoryUiState> = _uiState

    fun load(context: Context?, selectedPathsProvider: () -> Set<String>) {
        if (context == null) return
        val appContext = context.applicationContext
        loadJob?.cancel()
        _uiState.value = CategoryUiState.LOADING
        loadJob = viewModelScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    dataSource.load(appContext, position)
                }
                val selectedPaths = selectedPathsProvider()
                records.clear()
                loaded.forEach { record ->
                    record.state = if (record.path in selectedPaths) {
                        Record.STATE_CHECK
                    } else {
                        Record.STATE_ORIGIN
                    }
                    records.add(record)
                }
                _recordsLiveData.value = records.toList()
                _uiState.value = if (records.isEmpty()) {
                    CategoryUiState.EMPTY
                } else {
                    CategoryUiState.CONTENT
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                records.clear()
                _recordsLiveData.value = emptyList()
                _uiState.value = CategoryUiState.ERROR
            }
        }
    }

    fun applySelection(selectedPaths: Set<String>) {
        records.forEach { record ->
            record.state = if (record.path in selectedPaths) {
                Record.STATE_CHECK
            } else {
                Record.STATE_ORIGIN
            }
        }
        _recordsLiveData.value = records.toList()
    }

    fun currentRecords(): List<Record> = records.toList()

    fun reverse() {
        records.reverse()
        _recordsLiveData.value = records.toList()
    }

    fun <D : Comparable<D>> sortBy(selector: (Record) -> D, descending: Boolean) {
        val sorted = if (descending) {
            records.sortedByDescending(selector)
        } else {
            records.sortedBy(selector)
        }
        records.clear()
        records.addAll(sorted)
        _recordsLiveData.value = records.toList()
    }

    fun removeRecords(removed: Collection<Record>) {
        val paths = removed.map { it.path }.toSet()
        if (paths.isEmpty()) return
        records.removeAll { it.path in paths }
        _recordsLiveData.value = records.toList()
        if (records.isEmpty()) {
            _uiState.value = CategoryUiState.EMPTY
        }
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun factory(position: Int): androidx.lifecycle.ViewModelProvider.Factory =
            object : androidx.lifecycle.ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return CategoryViewModel(position) as T
                }
            }
    }
}
