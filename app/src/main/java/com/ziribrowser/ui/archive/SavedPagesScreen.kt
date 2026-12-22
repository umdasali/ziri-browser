package com.ziribrowser.ui.archive

import android.annotation.SuppressLint
import android.text.format.Formatter
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ziribrowser.AppContainer
import com.ziribrowser.R
import com.ziribrowser.browser.UrlUtils
import com.ziribrowser.data.SavedPageEntity
import com.ziribrowser.passwords.Authenticator
import com.ziribrowser.ui.EmptyState
import com.ziribrowser.ui.LocalBarClearance
import com.ziribrowser.ui.ZiriHeader
import com.ziribrowser.ui.ZiriSearchField
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** Saved pages hold what the person read, so they open behind the phone's screen lock (when the phone has one). */
@Composable
private fun Locked(onBack: () -> Unit, content: @Composable () -> Unit) {
    val context = LocalContext.current
    var unlocked by remember { mutableStateOf(false) }
    val title = stringResource(R.string.unlock_saved_pages)
    LaunchedEffect(Unit) { Authenticator.require(context, true, title) { ok -> if (ok) unlocked = true else onBack() } }
    if (unlocked) content() else Box(Modifier.fillMaxSize())
}

@Composable
fun SavedPagesScreen(container: AppContainer, onOpen: (Long) -> Unit, onBack: () -> Unit) = Locked(onBack) {
    val dao = container.db.savedPages()
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    val loaded by remember(query) { dao.search(UrlUtils.likeEscape(query)) }.collectAsStateWithLifecycle(null as List<SavedPageEntity>?)
    val items = loaded ?: emptyList()
    var confirmAll by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        ZiriHeader(stringResource(R.string.saved_pages), onBack) {
            if (items.isNotEmpty() || query.isNotEmpty()) TextButton({ confirmAll = true }) { Text(stringResource(R.string.clear)) }
        }
        ZiriSearchField(query, { query = it }, stringResource(R.string.search_saved_pages))
        if (loaded != null && items.isEmpty()) EmptyState(stringResource(if (query.isNotBlank()) R.string.no_matches else R.string.no_saved_pages), Icons.Rounded.CloudOff)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = LocalBarClearance.current)) {
            items(items, key = { it.id }) { p ->
                Row(
                    Modifier.fillMaxWidth().animateItem().clickable(role = androidx.compose.ui.semantics.Role.Button) { onOpen(p.id) }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(p.title.ifEmpty { p.url }, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${UrlUtils.host(p.url)} · ${fmt.format(Date(p.savedAt))} · ${Formatter.formatShortFileSize(context, p.size)}",
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    IconButton({ scope.launch { container.archive.delete(p.id) } }) { Icon(Icons.Rounded.Close, stringResource(R.string.delete)) }
                }
            }
        }
    }

    if (confirmAll) AlertDialog(
        onDismissRequest = { confirmAll = false },
        title = { Text(stringResource(R.string.delete_all_saved_pages)) },
        confirmButton = { TextButton({ confirmAll = false; scope.launch { container.archive.deleteAll() } }) { Text(stringResource(R.string.delete)) } },
        dismissButton = { TextButton({ confirmAll = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * Shows one saved page. This view is locked down on purpose: no JavaScript, no network, no cookies, no storage. A saved page is
 * somebody else's code, and it must not run again or phone home just because it is being read. A tapped link opens in a normal tab.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SavedPageViewer(container: AppContainer, id: Long, onBack: () -> Unit, onOpenLink: (String) -> Unit) = Locked(onBack) {
    val page by produceState<SavedPageEntity?>(null, id) { value = container.db.savedPages().get(id) }
    val p = page
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        ZiriHeader(p?.title.orEmpty(), onBack) {
            if (p != null) IconButton({ onOpenLink(p.url) }) { Icon(Icons.Rounded.OpenInBrowser, stringResource(R.string.open_original_page)) }
        }
        if (p != null) {
            val file = remember(p.id) { container.archive.fileOf(p) }
            AndroidView(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(bottom = LocalBarClearance.current),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.apply {
                            javaScriptEnabled = false
                            domStorageEnabled = false
                            databaseEnabled = false
                            blockNetworkLoads = true
                            allowFileAccess = true // the one place that may read a file: the saved page itself
                            allowContentAccess = false
                            @Suppress("DEPRECATION") run { allowFileAccessFromFileURLs = false; allowUniversalAccessFromFileURLs = false }
                            setGeolocationEnabled(false)
                            saveFormData = false
                            builtInZoomControls = true
                            displayZoomControls = false
                        }
                        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                val u = request.url.toString()
                                if (UrlUtils.isHttp(u)) onOpenLink(u)
                                return true // the saved page itself never navigates anywhere
                            }
                        }
                        loadUrl("file://" + file.absolutePath)
                    }
                },
                onRelease = { it.destroy() },
            )
        }
    }
}
