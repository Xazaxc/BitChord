package com.music.bitchord.data.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.music.bitchord.data.stats.Backup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Persisted Storage Access Framework (SAF) folder & file backup helper.
 *
 * Works with any Google Drive folder exposed by Android's system picker as
 * well as local/SD folders, without requiring Google Cloud Console SHA-1
 * OAuth registration. Also powers scheduled auto-backups (#25).
 */
object SafFolderBackup {

    private const val PREFS = "bitchord_saf_backup"
    private const val KEY_TREE_URI = "tree_uri"
    private const val KEY_LAST_BACKUP_AT = "last_backup_at"
    private const val KEY_LAST_STATUS = "last_status"
    private const val AUTO_FILE_NAME = "bitchord-auto-backup.json"
    private const val WORK_NAME = "bitchord_saf_auto_backup"

    data class State(
        val folderUri: String? = null,
        val lastBackupAt: Long = 0L,
        val lastStatus: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _state.value = State(
            folderUri = prefs.getString(KEY_TREE_URI, null),
            lastBackupAt = prefs.getLong(KEY_LAST_BACKUP_AT, 0L),
            lastStatus = prefs.getString(KEY_LAST_STATUS, null),
        )
        if (_state.value.folderUri != null) {
            schedulePeriodic(context)
        }
    }

    fun setFolderUri(context: Context, uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TREE_URI, uri.toString())
            .apply()
        _state.value = _state.value.copy(folderUri = uri.toString(), lastStatus = null)
        schedulePeriodic(context)
    }

    fun clearFolder(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_TREE_URI)
            .remove(KEY_LAST_STATUS)
            .apply()
        _state.value = _state.value.copy(folderUri = null, lastStatus = null)
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    suspend fun backupToFolderNow(context: Context): Result<Int> = withContext(Dispatchers.IO) {
        val uriStr = _state.value.folderUri
            ?: return@withContext Result.failure(IllegalStateException("No backup folder selected"))
        val treeUri = Uri.parse(uriStr)
        val docUri = findOrCreateFileInTree(context, treeUri, AUTO_FILE_NAME)
            ?: return@withContext Result.failure(IllegalStateException("Cannot access selected backup folder"))
        val res = Backup.exportTo(context, docUri)
        val now = System.currentTimeMillis()
        val status = res.fold(
            onSuccess = { count -> "Backed up $count items" },
            onFailure = { err -> err.message ?: "Backup failed" },
        )
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_BACKUP_AT, if (res.isSuccess) now else _state.value.lastBackupAt)
            .putString(KEY_LAST_STATUS, status)
            .apply()
        _state.value = _state.value.copy(
            lastBackupAt = if (res.isSuccess) now else _state.value.lastBackupAt,
            lastStatus = status,
        )
        res
    }

    suspend fun exportToFile(context: Context, target: Uri): Result<Int> {
        val res = Backup.exportTo(context, target)
        val now = System.currentTimeMillis()
        val status = res.fold(
            onSuccess = { count -> "Exported $count items" },
            onFailure = { err -> err.message ?: "Export failed" },
        )
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_BACKUP_AT, if (res.isSuccess) now else _state.value.lastBackupAt)
            .putString(KEY_LAST_STATUS, status)
            .apply()
        _state.value = _state.value.copy(
            lastBackupAt = if (res.isSuccess) now else _state.value.lastBackupAt,
            lastStatus = status,
        )
        return res
    }

    suspend fun restoreFromFile(context: Context, source: Uri): Result<Backup.Summary> {
        val res = Backup.importFrom(context, source)
        val status = res.fold(
            onSuccess = { summary -> "Restored ${summary.months} months" },
            onFailure = { err -> err.message ?: "Restore failed" },
        )
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_STATUS, status)
            .apply()
        _state.value = _state.value.copy(lastStatus = status)
        return res
    }

    fun schedulePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<SafAutoBackupWorker>(24, TimeUnit.HOURS, 4, TimeUnit.HOURS)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    private fun findOrCreateFileInTree(context: Context, treeUri: Uri, fileName: String): Uri? {
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        runCatching {
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val name = cursor.getString(1)
                    if (name == fileName) {
                        return DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                    }
                }
            }
        }
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        return runCatching {
            DocumentsContract.createDocument(resolver, parentDocUri, "application/json", fileName)
        }.getOrNull()
    }
}

class SafAutoBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        SafFolderBackup.init(applicationContext)
        if (SafFolderBackup.state.value.folderUri == null) return Result.success()
        return SafFolderBackup.backupToFolderNow(applicationContext).fold(
            onSuccess = { Result.success() },
            onFailure = { Result.retry() },
        )
    }
}
