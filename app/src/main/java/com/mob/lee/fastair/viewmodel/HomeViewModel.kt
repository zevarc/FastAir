package com.mob.lee.fastair.viewmodel

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.mob.lee.fastair.R
import com.mob.lee.fastair.base.AppFragment
import com.mob.lee.fastair.io.transfer.TransferTask
import com.mob.lee.fastair.model.DataWrap
import com.mob.lee.fastair.model.Record
import com.mob.lee.fastair.repository.DataBaseDataSource
import com.mob.lee.fastair.repository.StorageDataSource
import com.mob.lee.fastair.utils.RecordId
import com.mob.lee.fastair.utils.dialog
import com.mob.lee.fastair.utils.errorToast
import com.mob.lee.fastair.utils.resolveShareEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class HomeViewModel : AppViewModel() {
    var isDes = true
    val hasSelectedLiveData = MutableLiveData<Boolean>()

    /** 选中的记录按 path（Content URI/本地路径）作为唯一键，可跨标签页保留。 */
    private val selected = LinkedHashMap<String, Record>()

    private val pages = LinkedHashMap<Int, CategoryViewModel>()
    private var activePage: CategoryViewModel? = null

    private val dataSource by lazy { StorageDataSource() }
    private val database by lazy { DataBaseDataSource() }

    var deleteLauncher: ActivityResultLauncher<IntentSenderRequest>? = null

    // ---------------------------------------------------------------------
    // 页面注册与加载
    // ---------------------------------------------------------------------

    fun registerPage(page: CategoryViewModel) {
        pages[page.position] = page
    }

    fun unregisterPage(page: CategoryViewModel) {
        if (pages[page.position] === page) {
            pages.remove(page.position)
        }
        if (activePage === page) {
            activePage = null
        }
    }

    fun bindActivePage(page: CategoryViewModel) {
        pages[page.position] = page
        activePage = page
    }

    fun selectedPaths(): Set<String> = selected.keys.toSet()

    fun loadPage(page: CategoryViewModel, context: Context?) {
        page.load(context) { selectedPaths() }
    }

    fun reloadAll(context: Context?) {
        dataSource.invalidate()
        pages.values.forEach { page ->
            page.load(context) { selectedPaths() }
        }
    }

    // ---------------------------------------------------------------------
    // 权限
    // ---------------------------------------------------------------------

    private fun requiredPermissions(position: Int): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> when (position) {
            0 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            1 -> arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
            2 -> arrayOf(
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            else -> emptyArray()
        }

        Build.VERSION.SDK_INT >= 33 -> when (position) {
            0 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
            1 -> arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
            2 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
            else -> emptyArray()
        }

        Build.VERSION.SDK_INT <= 28 -> arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )

        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun grantsMediaAccess(map: Map<String, Boolean>, position: Int): Boolean = when {
        Build.VERSION.SDK_INT >= 33 -> when (position) {
            0 -> map[Manifest.permission.READ_MEDIA_IMAGES] == true ||
                map[Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED] == true
            1 -> map[Manifest.permission.READ_MEDIA_AUDIO] == true
            2 -> map[Manifest.permission.READ_MEDIA_VIDEO] == true ||
                map[Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED] == true
            else -> true
        }

        else -> map[Manifest.permission.READ_EXTERNAL_STORAGE] == true
    }

    private fun hasMediaAccess(context: Context, position: Int): Boolean {
        val permissions = requiredPermissions(position).associateWith { permission ->
            PackageManager.PERMISSION_GRANTED == ContextCompat.checkSelfPermission(context, permission)
        }
        return grantsMediaAccess(permissions, position)
    }

    fun requestPagePermissions(fragment: AppFragment, position: Int, onGranted: () -> Unit) {
        if (position < 0) return
        val context = fragment.context ?: return
        if (hasMediaAccess(context, position)) {
            onGranted()
            return
        }
        val permissions = requiredPermissions(position)
        withPermissions(
            fragment,
            permissions,
            isGranted = { result -> grantsMediaAccess(result, position) },
            action = { granted ->
                if (granted) {
                    onGranted()
                } else {
                    context.errorToast(R.string.no_permission_to_scan)
                    fragment.mParent?.dialog {
                        setMessage(R.string.no_permission_to_scan)
                            .setPositiveButton(R.string.turn_on) { _, _ ->
                                openSetting(fragment)
                            }
                            .setNegativeButton(R.string.cancel, null)
                    }
                }
            }
        )
    }

    // ---------------------------------------------------------------------
    // 选择与页面操作
    // ---------------------------------------------------------------------

    fun clearSelection() {
        selected.clear()
        hasSelectedLiveData.value = false
        pages.values.forEach { it.applySelection(emptySet()) }
    }

    fun selectAll() {
        val page = activePage ?: return
        val records = page.currentRecords()
        val allSelected = records.isNotEmpty() && records.all { it.path in selected }
        if (allSelected) {
            records.forEach { selected.remove(it.path) }
        } else {
            records.forEach { selected[it.path] = it }
        }
        hasSelectedLiveData.value = selected.isNotEmpty()
        page.applySelection(selectedPaths())
    }

    fun toggleState(record: Record) {
        val key = record.path
        if (selected.remove(key) != null) {
            record.state = Record.STATE_ORIGIN
        } else {
            selected[key] = record
            record.state = Record.STATE_CHECK
        }
        hasSelectedLiveData.value = selected.isNotEmpty()
        pages.values.forEach { it.applySelection(selectedPaths()) }
    }

    fun checkedRecords(): Set<Record> = LinkedHashSet(selected.values)

    fun reverse() {
        isDes = !isDes
        activePage?.reverse()
    }

    private fun <D : Comparable<D>> sortActive(selector: (Record) -> D) {
        activePage?.sortBy(selector, isDes)
    }

    fun sortByName() {
        sortActive { it.name }
    }

    fun sortBySize() {
        sortActive { it.size }
    }

    fun sortByDate() {
        sortActive { it.date }
    }

    fun delete(context: Context?) {
        val ctx = context ?: return
        val checkedRecords = checkedRecords().toList()
        if (checkedRecords.isEmpty()) return
        val uriList = checkedRecords.mapNotNull { record ->
            val uri = try { Uri.parse(record.path) } catch (e: Exception) { null }
            uri?.takeIf { "content" == it.scheme }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && uriList.isNotEmpty()) {
            val launcher = deleteLauncher
            if (null != launcher) {
                try {
                    val pending = MediaStore.createDeleteRequest(ctx.contentResolver, uriList)
                    launcher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                return
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val deleted = ArrayList<Record>()
            checkedRecords.forEach { record ->
                if (dataSource.delete(ctx, record)) {
                    deleted.add(record)
                }
            }
            withContext(Dispatchers.Main) {
                if (deleted.isNotEmpty()) {
                    dataSource.invalidate()
                    deleted.forEach { selected.remove(it.path) }
                    pages.values.forEach { it.removeRecords(deleted) }
                    hasSelectedLiveData.value = selected.isNotEmpty()
                }
            }
        }
    }

    fun write(context: Context?) = asyncWithWrap<String> {
        val result = database.withDatabase(context) { db ->
            val recordDao = db.recordDao()
            val taskDao = db.transferTaskDao()
            val list = checkedRecords().toList()
            val now = System.currentTimeMillis()
            list.forEachIndexed { index, record ->
                record.state = Record.STATE_WAIT
                recordDao.insert(record)
                taskDao.deletePendingConfirmForRecord(record.id)
                taskDao.insert(
                    TransferTask(
                        transferId = UUID.randomUUID().toString(),
                        recordId = record.id,
                        direction = TransferTask.DIRECTION_SEND,
                        peerId = "",
                        sourcePath = record.path,
                        fileName = record.name,
                        size = record.size,
                        state = TransferTask.STATE_PENDING_CONFIRM,
                        createdAt = now + index,
                        updatedAt = now + index
                    )
                )
            }
            DataWrap.success("")
        }
        if (result.isSuccess()) {
            clearSelection()
        }
        result
    }

    // ---------------------------------------------------------------------
    // 分享 / SAF 选择文件
    // ---------------------------------------------------------------------

    fun parseSharedIntent(context: Context?, intent: Intent): LiveData<DataWrap<Int>> =
        asyncWithWrap {
            insertPendingUris(context, shareUris(intent))
        }

    fun addPickedUris(context: Context?, uris: List<Uri>): LiveData<DataWrap<Int>> =
        asyncWithWrap {
            val resolved = uris.mapNotNull { uri ->
                try {
                    context?.contentResolver?.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (e: Exception) {
                }
                uri
            }
            insertPendingUris(context, resolved)
        }

    private suspend fun insertPendingUris(context: Context?, uris: List<Uri>): DataWrap<Int> {
        val records = collectSharedRecords(context, uris)
        if (records.isEmpty()) return DataWrap.error("no file")
        return database.withDatabase(context) { db ->
            val recordDao = db.recordDao()
            val taskDao = db.transferTaskDao()
            val now = System.currentTimeMillis()
            records.forEachIndexed { index, record ->
                recordDao.insert(record)
                taskDao.insert(
                    TransferTask(
                        transferId = UUID.randomUUID().toString(),
                        recordId = record.id,
                        direction = TransferTask.DIRECTION_SEND,
                        peerId = "",
                        sourcePath = record.path,
                        fileName = record.name,
                        size = record.size,
                        state = TransferTask.STATE_PENDING_CONFIRM,
                        createdAt = now + index,
                        updatedAt = now + index
                    )
                )
            }
            DataWrap.success(records.size)
        }
    }

    private suspend fun collectSharedRecords(context: Context?, uris: List<Uri>): List<Record> =
        withContext(Dispatchers.IO) {
            val ctx = context ?: return@withContext emptyList<Record>()
            if (uris.isEmpty()) return@withContext emptyList<Record>()
            val entries = coroutineScope {
                uris.map { uri -> async { ctx.resolveShareEntry(uri) } }.awaitAll().filterNotNull()
            }
            entries.map { entry ->
                Record(
                    RecordId.next(),
                    entry.size,
                    entry.date,
                    entry.path,
                    Record.STATE_WAIT,
                    displayName = entry.name
                )
            }
        }

    private fun shareUris(intent: Intent): List<Uri> {
        val stream = when (intent.action) {
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        }
        if (!stream.isNullOrEmpty()) return stream
        return intent.clipData?.let { clip ->
            (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        } ?: emptyList()
    }
}
