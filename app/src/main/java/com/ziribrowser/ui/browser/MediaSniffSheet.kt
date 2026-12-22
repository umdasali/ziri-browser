package com.ziribrowser.ui.browser

import com.ziribrowser.ziriString
import com.ziribrowser.R
import androidx.compose.ui.res.stringResource
import android.content.Context
import android.webkit.WebSettings
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ziribrowser.AppContainer
import com.ziribrowser.browser.DetectedMedia
import com.ziribrowser.browser.MediaKind
import com.ziribrowser.browser.MediaScope
import com.ziribrowser.browser.PrivateProfile
import com.ziribrowser.browser.TabState
import com.ziribrowser.browser.UrlUtils
import com.ziribrowser.download.DownloadRequest
import com.ziribrowser.download.EnqueueResult
import com.ziribrowser.download.FileUtils
import com.ziribrowser.download.HlsVariant
import com.ziribrowser.download.StreamInfo
import com.ziribrowser.ui.IconBadge
import kotlinx.coroutines.launch

/** What a probe learned about a detected item. [usable] is false for things that aren't real downloadable media. */
private data class MediaInfo(val label: String, val usable: Boolean, val length: Long = -1, val mime: String? = null, val problem: String? = null)

/** How to ask for a file the way the page's own player did (its Referer and User-Agent), not as an app: that is what hosts that answer 403 look at. */
private class MediaRequest(val cookie: String, val ua: String, val referer: String)

private fun mediaRequest(context: Context, tab: TabState, m: DetectedMedia) = MediaRequest(
    PrivateProfile.cookieFor(m.url, tab.isPrivate, tab.isTor),
    m.userAgent.ifEmpty { WebSettings.getDefaultUserAgent(context) },
    m.referer.ifEmpty { tab.url },
)

/** Lists the videos and audio found on the page so the user can download one, or watch it while it downloads. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaSniffSheet(container: AppContainer, tab: TabState, onDismiss: () -> Unit, onOpenViewer: (Long) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val detected by container.tabs.detectedMedia.collectAsStateWithLifecycle()
    var scanning by remember(tab.id) { mutableStateOf(true) }
    LaunchedEffect(tab.id) { container.tabs.scanPageMedia(tab.id) { scanning = false } }
    // A Pinterest pin keeps loading other pins' videos in the background, so its own page is asked which video is its own instead.
    var pinChecked by remember(tab.url) { mutableStateOf(!com.ziribrowser.browser.PinterestPin.isPinUrl(tab.url) || tab.isTor) }
    val pin by produceState<com.ziribrowser.browser.PinVideo?>(null, tab.url) {
        if (!pinChecked) {
            value = container.downloads.pinterestPin(tab.url, WebSettings.getDefaultUserAgent(context), PrivateProfile.cookieFor(tab.url, tab.isPrivate, tab.isTor))
            pinChecked = true
        }
    }
    val found = pin?.let { listOf(DetectedMedia(it.masterUrl, MediaKind.STREAM, "m3u8", referer = "https://www.pinterest.com/", userAgent = "")) } ?: detected[tab.id].orEmpty()
    val lookingUp = scanning || !pinChecked

    // What each stream offers (its qualities and length), read once per stream. A player asks for a stream's master playlist and then for
    // one playlist per quality; the qualities are shown inside the master's row, so those separate requests are not listed again.
    val streams = remember(tab.id) { mutableStateMapOf<String, Result<StreamInfo>>() }
    val asked = remember(tab.id) { HashSet<String>() }
    LaunchedEffect(found) {
        for (m in found) if (m.kind == MediaKind.STREAM && asked.add(m.url)) scope.launch {
            val r = mediaRequest(context, tab, m)
            streams[m.url] = container.downloads.inspectStream(m.url, r.cookie, r.ua, r.referer)
        }
    }
    // Every video the page loaded is listed, with one exception: a stream that offers a single quality is the same video as that quality's own
    // playlist, so the second row would only repeat the first. A playlist that is one of several qualities stays listed, named after its quality.
    val knownQualities = streams.values.flatMap { it.getOrNull()?.variants.orEmpty() }.associateBy { it.url }
    val sameAsAnotherRow = streams.values.mapNotNull { it.getOrNull()?.variants?.singleOrNull()?.url }.toSet()
    val items = found.filter { it.url !in sameAsAnotherRow }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.videos_on_this_page), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            when {
                items.isEmpty() && lookingUp -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.padding(end = 12.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.looking_for_videos))
                }
                items.isEmpty() -> Text(
                    stringResource(R.string.no_downloadable_video_found_play_the_vid),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(items, key = { _, m -> m.url }) { i, m -> MediaRow(container, tab, m, i, items.size, streams[m.url], knownQualities[m.url], pin?.title, onOpenViewer) }
                }
            }
        }
    }
}

@Composable
private fun MediaRow(container: AppContainer, tab: TabState, m: DetectedMedia, index: Int, count: Int, stream: Result<StreamInfo>?, quality: HlsVariant?, titleOverride: String?, onOpenViewer: (Long) -> Unit) {
    val context = LocalContext.current
    val downloadingText = stringResource(R.string.downloading)
    val alreadyInYourDownloadsText = stringResource(R.string.already_in_your_downloads)
    val scope = rememberCoroutineScope()
    val req = remember(m.url) { mediaRequest(context, tab, m) }
    val live by container.downloads.live.collectAsStateWithLifecycle()
    var startedId by remember(m.url) { mutableLongStateOf(-1L) }
    var choosing by remember(m.url) { mutableStateOf(false) }
    val startedQuality = remember(m.url) { mutableStateMapOf<String, Long>() }

    // A name that says which video this is: the page title, and the episode number when the address has one the title lacks.
    val episode = MediaScope.episodeOf(tab.url)
    val pageTitle = titleOverride ?: tab.title.ifBlank { UrlUtils.host(m.url) }
    val episodeWord = stringResource(R.string.episode_label, "%s")
    val fullTitle = MediaScope.titleFor(pageTitle, episode) { episodeWord.replace("%s", it) }
    val shownTitle = if (count > 1) "${index + 1}. $fullTitle" else fullTitle

    val streamInfo = stream?.getOrNull()
    val variants = streamInfo?.variants.orEmpty()
    val host = UrlUtils.host(m.url)

    val info by produceState<MediaInfo?>(null, m.url, stream, quality) {
        value = if (m.kind == MediaKind.STREAM) {
            stream?.fold(
                onSuccess = { s ->
                    // This playlist is one quality of a stream found on the page: say which, with its size. A master playlist lists all of its qualities.
                    val own = quality?.let { q -> listOfNotNull(q.label.ifEmpty { null }, q.estimatedBytes(s.seconds).takeIf { it > 0 }?.let { "~" + FileUtils.formatBytes(it) }) }.orEmpty()
                    val all = s.variants.map { it.label }.filter { it.isNotEmpty() }.distinct().joinToString(" / ").ifEmpty { null }
                    // A stream with one quality shows that quality's size too; with several, the size of each is in the list that opens on Download.
                    val onlyOne = s.variants.singleOrNull()?.estimatedBytes(s.seconds)?.takeIf { it > 0 }?.let { "~" + FileUtils.formatBytes(it) }
                    MediaInfo((own + listOfNotNull(all, onlyOne, ziriString(R.string.stream, duration(s.seconds)), host)).joinToString(" · "), usable = true)
                },
                onFailure = { e -> MediaInfo(ziriString(R.string.can_t_be_saved), usable = false, problem = e.message) },
            )
        } else {
            val p = container.downloads.probe(m.url, req.cookie, req.ua, req.referer)
            when {
                p == null -> MediaInfo(listOfNotNull(m.ext.uppercase().ifEmpty { null }, host).joinToString(" · "), usable = true)
                p.mime?.startsWith("text/") == true || p.mime?.startsWith("image/") == true -> MediaInfo("", usable = false)
                p.length in 1..150_000 -> MediaInfo("", usable = false) // a tiny clip: almost certainly an ad or a sound effect
                else -> MediaInfo(
                    listOfNotNull(m.ext.uppercase().ifEmpty { null }, if (p.length > 0) FileUtils.formatBytes(p.length) else null, host).joinToString(" · "),
                    usable = true, length = p.length, mime = p.mime,
                )
            }
        }
    }
    val i = info
    if (i != null && !i.usable && i.problem == null) return // not real media: hide the row

    /** Starts the download of this row, or of one quality of it ([quality] is that quality's own playlist). */
    fun start(watch: Boolean, url: String = m.url, qualityLabel: String? = null) {
        scope.launch {
            val req2 = DownloadRequest(
                url = url, userAgent = req.ua, cookie = req.cookie, referer = req.referer,
                title = (fullTitle + (qualityLabel?.let { " · $it" } ?: "")).ifBlank { null },
                mimeType = i?.mime, contentLength = i?.length ?: -1, isPrivate = tab.isPrivate, viaTor = tab.isTor,
            )
            fun markStarted(id: Long) { if (url == m.url) startedId = id else startedQuality[url] = id }
            when (val r = container.downloads.enqueue(req2)) {
                is EnqueueResult.Started -> { markStarted(r.id); if (watch) onOpenViewer(r.id) else Toast.makeText(context, downloadingText, Toast.LENGTH_SHORT).show() }
                is EnqueueResult.Duplicate -> { markStarted(r.existing.id); if (watch) onOpenViewer(r.existing.id) else Toast.makeText(context, alreadyInYourDownloadsText, Toast.LENGTH_SHORT).show() }
                is EnqueueResult.Rejected -> Toast.makeText(context, r.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    Column(Modifier.fillMaxWidth()) {
        // The text gets the whole width and is never cut short: the buttons sit on a line of their own underneath.
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.Top) {
            IconBadge(if (m.kind == MediaKind.AUDIO) Icons.Rounded.PlayArrow else Icons.Rounded.Download, Modifier.padding(end = 12.dp))
            Column(Modifier.weight(1f)) {
                Text(shownTitle, fontWeight = FontWeight.Medium)
                val progress = live[startedId]
                Text(
                    when {
                        progress != null -> if (progress.total > 0) stringResource(R.string.downloading_percent_speed, (progress.downloaded * 100 / progress.total).toString(), FileUtils.formatSpeed(progress.speed)) else stringResource(R.string.downloading_speed, FileUtils.formatSpeed(progress.speed))
                        startedId >= 0 -> stringResource(R.string.in_your_downloads)
                        i == null -> stringResource(R.string.checking)
                        else -> i.problem ?: i.label
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (i?.usable == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (i?.usable != false) Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            IconButton({ if (startedId >= 0) onOpenViewer(startedId) else start(true) }) {
                Icon(Icons.Rounded.PlayArrow, stringResource(R.string.watch_while_downloading), tint = MaterialTheme.colorScheme.primary)
            }
            if (variants.size > 1) FilledTonalButton({ choosing = !choosing }) { Text(stringResource(R.string.download)) }
            else if (startedId < 0) FilledTonalButton({ start(false, qualityLabel = quality?.label?.ifEmpty { null }) }) { Text(stringResource(R.string.download)) }
        }
        // Several qualities: each with its size, so someone short of space or data can take the smallest.
        if (choosing && variants.size > 1) Column(Modifier.fillMaxWidth().padding(start = 52.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            variants.forEachIndexed { k, v ->
                val est = v.estimatedBytes(streamInfo?.seconds ?: 0.0)
                val tag = when (k) { 0 -> stringResource(R.string.quality_best); variants.lastIndex -> stringResource(R.string.quality_smallest); else -> null }
                val vid = startedQuality[v.url]
                val vp = live[vid ?: -1L]
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(listOfNotNull(v.label.ifEmpty { null }, if (est > 0) "~" + FileUtils.formatBytes(est) else null).joinToString(" · ").ifEmpty { host }, fontWeight = FontWeight.Medium)
                        val sub = when {
                            vp != null -> if (vp.total > 0) stringResource(R.string.downloading_percent_speed, (vp.downloaded * 100 / vp.total).toString(), FileUtils.formatSpeed(vp.speed)) else stringResource(R.string.downloading_speed, FileUtils.formatSpeed(vp.speed))
                            vid != null -> stringResource(R.string.in_your_downloads)
                            else -> tag
                        }
                        if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = if (vid == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (vid == null) FilledTonalButton({ start(false, v.url, v.label.ifEmpty { null }) }) { Icon(Icons.Rounded.Download, stringResource(R.string.download)) }
                    else IconButton({ onOpenViewer(vid) }) { Icon(Icons.Rounded.PlayArrow, stringResource(R.string.watch_while_downloading), tint = MaterialTheme.colorScheme.primary) }
                }
            }
        }
    }
}

private fun duration(seconds: Double): String {
    val s = seconds.toLong()
    return if (s >= 3600) "${s / 3600} h ${(s % 3600) / 60} min" else "${(s / 60).coerceAtLeast(1)} min"
}

/** A slim bar under the address bar while downloads run: how many, how fast. Tap to open the Downloads screen. */
@Composable
fun DownloadStrip(container: AppContainer, onClick: () -> Unit) {
    val all by remember { container.db.downloads().observeAll() }.collectAsStateWithLifecycle(emptyList())
    val live by container.downloads.live.collectAsStateWithLifecycle()
    val active = all.filter { it.status == com.ziribrowser.data.DownloadStatus.DOWNLOADING }
    if (active.isEmpty()) return
    val speed = active.sumOf { live[it.id]?.speed ?: 0L }
    val done = active.sumOf { live[it.id]?.downloaded ?: it.downloadedSize }
    val total = active.sumOf { (live[it.id]?.total ?: it.fileSize).coerceAtLeast(0L) }
    val known = active.all { (live[it.id]?.total ?: it.fileSize) > 0 }
    androidx.compose.foundation.layout.Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
            .androidClickable(onClick),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Download, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 6.dp))
            Text(
                "${active.size} downloading" + (if (speed > 0) " · ${FileUtils.formatSpeed(speed)}" else "") + (if (known && total > 0) " · ${done * 100 / total}%" else ""),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold,
            )
        }
        if (known && total > 0) androidx.compose.material3.LinearProgressIndicator({ (done.toFloat() / total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(top = 2.dp))
    }
}

private fun Modifier.androidClickable(onClick: () -> Unit): Modifier = this.then(Modifier.clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onClick))
