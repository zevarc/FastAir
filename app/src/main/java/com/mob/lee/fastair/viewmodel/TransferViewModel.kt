package com.mob.lee.fastair.viewmodel

import android.content.Context
import com.mob.lee.fastair.adapter.History
import com.mob.lee.fastair.io.state.FailedState
import com.mob.lee.fastair.io.state.RecordState
import com.mob.lee.fastair.io.state.State
import com.mob.lee.fastair.io.state.SuccessState
import com.mob.lee.fastair.model.DataWrap
import com.mob.lee.fastair.model.Record
import com.mob.lee.fastair.utils.updateStorage
import com.mob.lee.fastair.repository.DataBaseDataSource

class TransferViewModel : AppViewModel() {
    val dataSource by lazy {
        DataBaseDataSource()
    }

    fun histories(context: Context?) = asyncWithWrap {
        dataSource.recordDao(context) {
            DataWrap.success(records().map {
                History(
                    it, when (it.state) {
                        Record.STATE_SUCCESS -> SuccessState(it)
                        else -> FailedState(it)
                    }
                )
            })
        }
    }

    fun rename(context: Context?, record: Record?) = asyncWithWrap {
        record ?: return@asyncWithWrap DataWrap.error<Int>("record is null")
        context?.updateStorage(record.path)
        dataSource.recordDao(context) {
            update(record)
            DataWrap.success(0)
        }
    }

    fun parseState(state: State): Record? {
        if (state !is RecordState) {
            return null
        }
        return if (state.record.date != 0L) state.record else null
    }

    companion object{
        @JvmStatic val TAG="TransferViewModel"
    }
}