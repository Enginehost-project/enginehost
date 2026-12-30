package dev.enginehost

import android.app.Activity
import android.content.ActivityNotFoundException
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The game page's Saves row (mytop-project/tracker#238): where the game's saves are, then
 * Back up now, Restore a backup and Copy to a folder ([SaveBackups]). Every copy runs off
 * the main thread with a running count; a restore asks first and backs the current saves up
 * before it. A game whose saves sit among its own files with no folder the core declares
 * for them says so and offers nothing: the game's own files are never copied.
 */
class SavesSheet(
    private val activity: EnginehostActivity,
    private val game: File,
    private val saves: SavesInfo,
    /** Called after a restore, so the page reads the saves again. */
    private val onChanged: () -> Unit,
) {
    private val operationKey = game.toPath().toAbsolutePath().normalize()

    fun show() {
        val pending = pendingResults.remove(operationKey)
        if (pending != null) {
            Sheet(activity).title(pending.title).message(pending.message).choice(R.string.ok) { show() }.show()
            return
        }
        if (operationKey in activeOperations) {
            Toast.makeText(activity, R.string.saves_operation_running, Toast.LENGTH_LONG).show()
            return
        }
        val backups = saves.backups
        val location = where()
        val message = if (backups != null && saves.sources.isEmpty() && saves.restoreSources.isNotEmpty()) {
            location + "\n\n" + activity.getString(R.string.saves_no_current_folders)
        } else location
        val sheet = Sheet(activity).title(R.string.section_saves).message(message)
        if (backups == null || (saves.sources.isEmpty() && saves.restoreSources.isEmpty())) {
            sheet.choice(R.string.ok) {}.show()
            return
        }
        if (saves.sources.isNotEmpty()) sheet.choice(R.string.saves_back_up) { backUp(backups) }
        if (saves.restoreSources.isNotEmpty()) sheet.choice(R.string.saves_restore) { chooseBackup(backups) }
        if (saves.sources.isNotEmpty()) {
            sheet.choice(activity.getString(R.string.saves_copy), activity.getString(R.string.saves_copy_detail)) {
                pickDestination()
            }
        }
        sheet.show()
    }

    /** Where the saves are, in the words of the three placements; the full path is the next line. */
    private fun where(): String {
        val folders = if (saves.besideGame) saves.restoreSources else saves.sources
        val path = folders.joinToString("\n") { it.absolutePath }.ifBlank { saves.folder?.absolutePath.orEmpty() }
        return when {
            saves.besideGame && saves.restoreSources.isEmpty() -> activity.getString(R.string.saves_beside_no_folder, path)
            saves.besideGame -> activity.getString(R.string.saves_beside_folders, path)
            else -> path
        }
    }

    private fun backUp(backups: File): Unit = run(
        R.string.saves_backing_up, R.string.saves_backup_result,
        failureAction = R.string.saves_list_retry to { backUp(backups) },
    ) { count ->
        val (_, copied) = try {
            SaveBackups.backUp(saves.restoreSources, backups, System.currentTimeMillis(), count)
        } catch (error: SaveBackups.NoSavesCopied) {
            return@run activity.getString(
                if (error.skipped == 0) R.string.saves_none_to_back_up else R.string.saves_backup_unreadable,
            )
        }
        activity.resources.getQuantityString(R.plurals.saves_backed_up, copied.files, copied.files) + skippedNote(copied.skipped)
    }

    /** The backups, newest first, read off the main thread; picking one asks before anything changes. */
    private fun chooseBackup(backups: File) {
        val loading = Sheet(activity).title(R.string.saves_restore)
            .message(R.string.saves_list_loading)
            .choice(R.string.close) {}
            .show()
        Async.load(activity, work = { SaveBackups.list(backups) }, failed = { error ->
            if (!loading.isShowing) return@load
            loading.dismiss()
            Sheet(activity).warning().title(R.string.saves_restore)
                .message(ErrorText.of(activity, error, R.string.saves_list_failed))
                .choice(android.R.string.cancel) {}
                .choice(R.string.saves_list_retry) { chooseBackup(backups) }
                .show()
        }) { list ->
            if (!loading.isShowing) return@load
            loading.dismiss()
            if (list.isEmpty()) {
                val sheet = Sheet(activity).title(R.string.saves_restore)
                if (saves.sources.isEmpty()) {
                    sheet.message(R.string.saves_no_backups_or_files)
                } else {
                    sheet.message(R.string.saves_no_backups)
                        .choice(R.string.saves_back_up) { backUp(backups) }
                }
                sheet.choice(R.string.ok) {}.show()
                return@load
            }
            val datedBackups = list.map { it to backupDate(it) }
            val dateCounts = datedBackups.groupingBy { (_, date) -> date }.eachCount()
            val datePositions = mutableMapOf<String, Int>()
            Sheet(activity).title(R.string.saves_restore).apply {
                datedBackups.forEach { (backup, date) ->
                    val size = backup.bytes?.let { Formatter.formatShortFileSize(activity, it) }
                        ?: activity.getString(R.string.saves_backup_size_unavailable)
                    val total = dateCounts.getValue(date)
                    val title = if (total > 1) {
                        val position = (datePositions[date] ?: 0) + 1
                        datePositions[date] = position
                        activity.getString(R.string.saves_backup_same_time, date, position, total)
                    } else date
                    choice(
                        title,
                        if (backup.partial) activity.getString(R.string.saves_partial_size, size) else size,
                    ) { confirmRestore(backup, backups, title) }
                }
            }.show()
        }
    }

    private fun backupDate(backup: SaveBackups.Backup): String =
        DateUtils.formatDateTime(activity, backup.takenAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR)

    private fun confirmRestore(backup: SaveBackups.Backup, backups: File, title: String) {
        Sheet(activity)
            .title(R.string.saves_restore_title)
            .message(title + "\n\n" + activity.getString(
                if (backup.partial) R.string.saves_restore_partial_message else R.string.saves_restore_message,
            ))
            .choice(R.string.saves_restore_confirm) {
                run(
                    R.string.saves_restoring,
                    R.string.saves_restore_result,
                    R.string.saves_restore_failed,
                    initialMessage = R.string.saves_restore_preparing,
                    failureAction = R.string.saves_choose_another_backup to { chooseBackup(backups) },
                ) { count ->
                    val restored = SaveBackups.restore(backup.folder, saves.restoreSources, backups, System.currentTimeMillis(), count)
                    val copied = restored.copied
                    Async.onMain(activity, onChanged)
                    val result = if (copied.files == 0) {
                        activity.getString(R.string.saves_none_restored)
                    } else {
                        activity.resources.getQuantityString(R.plurals.saves_restored, copied.files, copied.files)
                    }
                    val safetyNote = restored.safetyBackup?.let {
                        "\n\n" + activity.getString(R.string.saves_restore_safety_location, it.absolutePath)
                    }.orEmpty()
                    val partial = if (copied.files > 0 && copied.skipped > 0) {
                        activity.getString(R.string.saves_restore_incomplete) + " "
                    } else ""
                    partial + result + skippedNote(copied.skipped) + safetyNote
                }
            }
            .choice(R.string.saves_choose_another_backup) { chooseBackup(backups) }
            .choice(android.R.string.cancel) {}
            .show()
    }

    /** The folder picker; the copy goes into a new folder named for the game inside the one chosen. */
    private fun pickDestination() {
        val key = "saves-copy-${System.nanoTime()}"
        var launcher: androidx.activity.result.ActivityResultLauncher<android.content.Intent>? = null
        launcher = activity.activityResultRegistry.register(key, ActivityResultContracts.StartActivityForResult()) { result ->
            launcher?.unregister()
            if (result.resultCode != Activity.RESULT_OK) return@register
            val uri = result.data?.data
            fun chooseAnotherFolder() {
                Sheet(activity).title(R.string.saves_copy)
                    .message(R.string.choose_shared_storage_folder)
                    .choice(R.string.saves_choose_another_folder) { pickDestination() }
                    .choice(android.R.string.cancel) {}
                    .show()
            }
            Async.load(activity, work = { uri?.let { StorageFolder.absolutePath(it) } }, failed = { chooseAnotherFolder() }) { destination ->
                if (destination != null) {
                    exportTo(destination)
                } else {
                    chooseAnotherFolder()
                }
            }
        }
        try {
            launcher.launch(StorageFolder.pickerIntent())
        } catch (error: RuntimeException) {
            launcher.unregister()
            if (error !is ActivityNotFoundException && error !is SecurityException) throw error
            Sheet(activity).warning().title(R.string.saves_copy)
                .message(R.string.saves_folder_picker_unavailable)
                .choice(R.string.close) {}
                .show()
        }
    }

    private fun exportTo(destination: File) =
        run(
            R.string.saves_copying, R.string.saves_export_result, R.string.saves_export_failed,
            failureAction = R.string.saves_choose_another_folder to ::pickDestination,
        ) { count ->
            val name = activity.getString(R.string.saves_copy_folder, game.name)
            val (target, copied) = SaveBackups.copyTo(saves.sources, destination, name, count)
            val summary = activity.resources.getQuantityString(
                R.plurals.saves_copied, copied.files, copied.files, target.absolutePath,
            )
            val partial = if (copied.skipped > 0) activity.getString(R.string.saves_export_incomplete) + "\n" else ""
            partial + summary + skippedNote(copied.skipped)
        }

    /** Runs [work] off the main thread under a sheet that counts the files done, then says what happened. */
    private fun run(
        progressTitle: Int,
        resultTitle: Int,
        failure: Int = R.string.saves_failed,
        initialMessage: Int? = null,
        failureAction: Pair<Int, () -> Unit>? = null,
        work: ((Int) -> Unit) -> String,
    ) {
        if (!activeOperations.add(operationKey)) {
            Toast.makeText(activity, R.string.saves_operation_running, Toast.LENGTH_LONG).show()
            return
        }
        val counter = TextView(activity).apply {
            setTextAppearance(R.style.TextAppearance_Enginehost_Body)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            text = initialMessage?.let { activity.getString(it) }
                ?: activity.resources.getQuantityString(R.plurals.saves_files_done, 0, 0)
        }
        val progress = Sheet(activity).title(progressTitle)
            .message(R.string.saves_operation_continues)
            .content(counter)
            .choice(R.string.close) {}
            .show()
        Async.load(activity.applicationContext, work = {
            runCatching {
                work { files ->
                    if (files == 1 || files % 25 == 0) {
                        Async.onMain(activity) {
                            if (progress.isShowing) {
                                counter.text = activity.resources.getQuantityString(R.plurals.saves_files_done, files, files)
                            }
                        }
                    }
                }
            }
        }) { result ->
            activeOperations.remove(operationKey)
            val outcome = result.getOrElse { error ->
                when (error) {
                    is SaveBackups.BackupUnavailable -> activity.getString(R.string.saves_restore_backup_unavailable)
                    is SaveBackups.BackupSourcesUnverifiable -> activity.getString(R.string.saves_restore_backup_ambiguous)
                    is SaveBackups.SafetyBackupFailed -> ErrorText.of(activity, error, R.string.saves_restore_safety_failed)
                    is SaveBackups.NoSavesCopied -> activity.getString(R.string.saves_none_exported) + skippedNote(error.skipped)
                    else -> ErrorText.of(activity, error, failure)
                }
            }
            if (Async.alive(activity)) {
                progress.dismiss()
                Sheet(activity).title(resultTitle).message(outcome).apply {
                    choice(R.string.ok) {}
                    if (result.isFailure && failureAction != null) {
                        choice(failureAction.first, pick = failureAction.second)
                    }
                }.show()
            } else {
                pendingResults[operationKey] = OperationResult(resultTitle, outcome)
            }
        }
    }

    private fun skippedNote(skipped: Int): String =
        if (skipped == 0) "" else "\n" + activity.resources.getQuantityString(R.plurals.saves_skipped, skipped, skipped)

    private data class OperationResult(val title: Int, val message: String)

    private companion object {
        // Results waiting for the next visit to a game. Accessed only on the main thread.
        val pendingResults = mutableMapOf<java.nio.file.Path, OperationResult>()
        val activeOperations = ConcurrentHashMap.newKeySet<java.nio.file.Path>()
    }
}
