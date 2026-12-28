package com.mob.lee.fastair.adapter

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.ImageView
import com.mob.lee.fastair.R
import com.mob.lee.fastair.imageloader.DisplayManager
import com.mob.lee.fastair.io.state.*
import com.mob.lee.fastair.model.Record
import com.mob.lee.fastair.model.formatDate
import com.mob.lee.fastair.model.formatSpeed
import com.mob.lee.fastair.utils.dialog
import com.mob.lee.fastair.utils.openFile
import com.mob.lee.fastair.view.CircleProgress
import java.io.File

typealias History = Pair<Record, State>

class RecordAdapter(
    val action: (Record) -> Unit,
    val onCancel: ((Record) -> Unit)? = null,
    val onRetry: ((Record) -> Unit)? = null
) : AppListAdapter<History>(R.layout.item_history) {
    override fun onBindViewHolder(holder: AppViewHolder, position: Int, data: History) {

        val preview = holder.view<ImageView>(R.id.item_history_preview)
        val progress = holder.view<CircleProgress>(R.id.item_history_progress)

        val record = data.first
        val state = data.second
        holder.text(R.id.item_history_title, record.name)
        holder.text(R.id.item_history_date, record.date.formatDate("MM/dd/yy HH:mm"))
        when (state) {
            is TransmitState -> {
                progress.progress(state.percentage()*100)
                val context = holder.itemView.context
                val bytesPerSec = if (state.speedBytesPerSec > 0L) {
                    state.speedBytesPerSec
                } else {
                    // Fall back to the cumulative average if no instantaneous value was reported.
                    if (0L == state.duration) 0L else state.alreadyTransmited * 1000L / state.duration
                }
                holder.text(R.id.item_history_speed, "${bytesPerSec.formatSpeed(context)}/s")
            }

            is SuccessState -> {
                progress.updateState(CircleProgress.SUCCESS)
                if(state.needShowSpeed()) {
                    holder.text(R.id.item_history_speed, "${(state.speed * 1024F * 1024F).toLong().formatSpeed(holder.itemView.context)}/s")
                }
            }

            else -> {
                progress.updateState(CircleProgress.FAILED)
            }
        }

        preview.let {
            DisplayManager.show(it, record.path, record.name)
        }

        holder.itemView.setOnClickListener {
            if (state is SuccessState) {
                holder.itemView.context.openFile(record.path)
            }
        }
        holder.itemView.setOnLongClickListener {
            val context = holder.itemView.context
            when {
                state is SuccessState -> {
                    context.dialog {
                        setTitle(R.string.file_operation)
                            .setItems(R.array.array_file_operation) { _, which ->
                                when (which) {
                                    0 -> fileDetail(it.context, record.path)
                                    1 -> rename(it.context, position, record)
                                }
                            }
                    }
                    true
                }

                state is FailedState && null != onRetry -> {
                    context.dialog {
                        setTitle(record.name)
                        setItems(arrayOf(context.getString(R.string.retry))) { _, _ ->
                            onRetry?.invoke(record)
                        }
                    }
                    true
                }

                null != onCancel -> {
                    context.dialog {
                        setTitle(record.name)
                        setItems(arrayOf(context.getString(R.string.cancel))) { _, _ ->
                            onCancel?.invoke(record)
                        }
                    }
                    true
                }

                else -> false
            }
        }
    }

    fun fileDetail(context: Context, path: String) {
        context.dialog {
            setTitle(path.substringAfterLast(File.separator))
                    .setAdapter(FileDetailAdapter(context, path), null)
        }
    }

    fun rename(context: Context, pos: Int, record: Record) {
        val path = record.path
        val container = LayoutInflater.from(context).inflate(R.layout.item_file_rename, null)
        val et = container.findViewById<EditText>(R.id.item_et_file_rename_content)
        et.setText(record.name.substringBeforeLast("."))
        context.dialog {
            setTitle(path.substringAfterLast(File.separator))
                    .setView(container)
                    .setPositiveButton(R.string.file_rename) { dialog, which ->
                        val input = et.text.toString()
                        val origin = File(path)
                        val newName = if (origin.extension.isEmpty()) input else "$input.${origin.extension}"
                        if (path.startsWith("content://")) {
                            val values = ContentValues().apply {
                                put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
                            }
                            try {
                                val updated = context.contentResolver.update(
                                    Uri.parse(path), values, null, null
                                )
                                if (updated > 0) {
                                    val rec = record.copy(displayName = newName)
                                    update(pos, rec to SuccessState(rec))
                                    action(rec)
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                            }
                        } else {
                            val target = File("${origin.parent}${File.separator}${input}.${origin.extension}")
                            if (File(path).renameTo(target)) {
                                val rec = record.copy(path = target.absolutePath, displayName = target.name)
                                update(pos, rec to SuccessState(rec))
                                action(rec)
                            }
                        }
                    }
        }
    }

    fun update(record: Record, state: State) {
        val index = originData.indexOfFirst { it.first.id == record.id }
        if (index < 0) {
            add(record to state)
        } else {
            update(index, record to state)
        }
    }
}