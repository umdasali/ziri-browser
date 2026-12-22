package com.ziribrowser.archive

import android.content.Context
import com.ziribrowser.adblock.Sensitive
import com.ziribrowser.browser.TabState
import com.ziribrowser.browser.TabsManager
import com.ziribrowser.browser.UrlUtils
import com.ziribrowser.data.SavedPageDao
import com.ziribrowser.data.SavedPageEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Pages saved for offline reading. Privacy rules, none of which can be switched off:
 *  - only from normal tabs (never private or Tor), and never a sign-in, payment or bank page ([Sensitive]);
 *  - files live in the app's private storage under a random name, are left out of backups (see backup_rules.xml) and never reach the gallery;
 *  - they are read back in a viewer that runs no scripts and loads nothing from the network;
 *  - "Clear history" (by hand or on exit) deletes them too.
 */
class PageArchive(context: Context, private val dao: SavedPageDao, private val scope: CoroutineScope) {
    private val dir = File(context.filesDir, "archive")

    sealed interface Result {
        data class Saved(val page: SavedPageEntity) : Result
        data object NotAllowedPrivate : Result
        data object NotAllowedSensitive : Result
        data object Failed : Result
    }

    /** Why a tab's page may not be saved, or null if it may. */
    fun refusal(tab: TabState): Result? = when {
        tab.isPrivate || tab.isTor -> Result.NotAllowedPrivate
        !UrlUtils.isHttp(tab.url) -> Result.Failed
        Sensitive.host(UrlUtils.rawHost(tab.url)) -> Result.NotAllowedSensitive
        else -> null
    }

    /** Saves the page open in [tab] (must be called on the main thread). */
    suspend fun save(tabs: TabsManager, tab: TabState): Result {
        refusal(tab)?.let { return it }
        val name = UUID.randomUUID().toString() + ".mhtml"
        val target = File(dir, name)
        val ok = withContext(Dispatchers.IO) { dir.mkdirs() }
        if (!ok && !dir.isDirectory) return Result.Failed
        val written = suspendCancellableCoroutine { c -> tabs.writeArchive(tab.id, target.absolutePath) { done -> if (c.isActive) c.resume(done) } }
        if (!written) { withContext(Dispatchers.IO) { target.delete() }; return Result.Failed }
        return withContext(Dispatchers.IO) {
            val size = target.length()
            if (size <= 0 || size > MAX_BYTES) { target.delete(); return@withContext Result.Failed }
            val old = dao.byUrl(tab.url)
            val page = SavedPageEntity(url = tab.url, title = tab.title.ifBlank { UrlUtils.host(tab.url) }, file = name, size = size)
            dao.insert(page)
            old?.let { File(dir, it.file).delete() }
            Result.Saved(dao.byUrl(tab.url) ?: page)
        }
    }

    fun fileOf(p: SavedPageEntity) = File(dir, p.file)

    suspend fun delete(id: Long) = withContext(Dispatchers.IO) {
        dao.get(id)?.let { File(dir, it.file).delete() }
        dao.delete(id)
    }

    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        dao.clearAll()
        dir.listFiles()?.forEach { it.delete() }
    }

    /** Removes files with no row (an interrupted save) and rows whose file has gone. Safe to call more than once. */
    fun tidy() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val rows = dao.all()
                val known = rows.map { it.file }.toSet()
                dir.listFiles()?.forEach { if (it.name !in known) it.delete() }
                rows.forEach { if (!File(dir, it.file).isFile) dao.delete(it.id) }
            }
        }
    }

    companion object {
        /** A single saved page above this is almost certainly a media-heavy page that would fill the phone. */
        const val MAX_BYTES = 80L * 1024 * 1024
    }
}
