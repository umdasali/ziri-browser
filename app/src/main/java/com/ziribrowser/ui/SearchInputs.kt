package com.ziribrowser.ui

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.ziribrowser.R

/**
 * Voice search through the phone's own speech recogniser. Returns null when the phone has none, so callers can hide the button.
 * The words are handled by that service (usually Google's), not by Ziri, which is why Tor tabs don't offer it.
 */
@Composable
fun rememberVoiceSearch(onText: (String) -> Unit): (() -> Unit)? {
    val context = LocalContext.current
    val latest = rememberUpdatedState(onText)
    val intent = remember {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    }
    val available = remember { runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { latest.value(it) }
        }
    }
    return if (available) ({ runCatching { launcher.launch(intent) } }) else null
}

/**
 * QR scanning through Google Play services' code scanner: it has its own camera screen, needs no camera permission in Ziri, and the
 * picture never reaches Ziri or the internet. [onText] gets the text in the code; it is up to the caller what to do with it.
 */
@Composable
fun rememberQrScan(onText: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val latest = rememberUpdatedState(onText)
    val unavailable = stringResource(R.string.qr_scan_unavailable)
    // The scanner's screen is a Play services module that real phones download on first use (the emulator already has it). If starting
    // fails, ask Play services to install it, then try once more; only a second failure is reported, with its code so it can be traced.
    fun scan(retry: Boolean) {
        runCatching {
            val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
            val scanner = GmsBarcodeScanning.getClient(context, options)
            scanner.startScan()
                .addOnSuccessListener { code -> code.rawValue?.takeIf { it.isNotBlank() }?.let { latest.value(it) } }
                .addOnFailureListener { e ->
                    val code = (e as? com.google.mlkit.common.MlKitException)?.errorCode
                    // Backing out of the scanner is not an error.
                    if (code == com.google.mlkit.common.MlKitException.CODE_SCANNER_CANCELLED) return@addOnFailureListener
                    android.util.Log.w("ZiriQr", "scan failed (code $code)", e)
                    if (!retry) { Toast.makeText(context, unavailable + (code?.let { " ($it)" } ?: ""), Toast.LENGTH_LONG).show(); return@addOnFailureListener }
                    val request = com.google.android.gms.common.moduleinstall.ModuleInstallRequest.newBuilder().addApi(scanner).build()
                    com.google.android.gms.common.moduleinstall.ModuleInstall.getClient(context).installModules(request)
                        .addOnSuccessListener { scan(false) }
                        .addOnFailureListener { ie ->
                            android.util.Log.w("ZiriQr", "module install failed", ie)
                            Toast.makeText(context, unavailable + " (${code ?: "-"})", Toast.LENGTH_LONG).show()
                        }
                }
        }.onFailure { Toast.makeText(context, unavailable, Toast.LENGTH_LONG).show() }
    }
    return { scan(true) }
}
