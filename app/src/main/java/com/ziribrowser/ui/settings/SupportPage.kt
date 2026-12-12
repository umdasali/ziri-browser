package com.ziribrowser.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ziribrowser.AppContainer
import com.ziribrowser.R
import com.ziribrowser.billing.BillingEvent
import com.ziribrowser.billing.Products
import kotlinx.coroutines.launch

private fun Context.activity(): Activity? {
    var c = this
    while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
    return null
}

/** Support Ziri: a one-time Supporter purchase and optional tips. Nothing here unlocks or removes anything; Ziri is the same for everyone. */
@Composable
fun SupportPage(container: AppContainer, onBack: () -> Unit) {
    val billing = container.billing
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val supporter by container.settings.isSupporter.collectAsStateWithLifecycle(false)
    val products by billing.products.collectAsStateWithLifecycle()
    val ready by billing.ready.collectAsStateWithLifecycle()

    // Re-check what Google Play says every time the page opens, so a refund or a purchase made elsewhere shows up.
    LaunchedEffect(Unit) { billing.start(); billing.refresh() }
    val thanksTip = stringResource(R.string.support_thanks_tip)
    val thanksSupporter = stringResource(R.string.support_thanks_supporter)
    val pending = stringResource(R.string.support_pending)
    val failed = stringResource(R.string.support_failed)
    val checked = stringResource(R.string.support_checked)
    val unavailable = stringResource(R.string.support_unavailable)
    LaunchedEffect(Unit) {
        billing.events.collect { e ->
            val text = when (e) {
                BillingEvent.TIP_THANKS -> thanksTip
                BillingEvent.SUPPORTER_THANKS, BillingEvent.PRO_WELCOME -> thanksSupporter
                BillingEvent.PENDING -> pending
                BillingEvent.FAILED -> failed
                BillingEvent.CHECKED -> checked
                BillingEvent.UNAVAILABLE -> unavailable
            }
            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        }
    }

    SettingsPageScaffold(stringResource(R.string.support_ziri), onBack) {
        SettingsCard {
            Text(
                stringResource(R.string.support_intro),
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Buttons only appear once Google Play has given the prices; before that there is just a short note, not greyed-out controls.
        val hasProducts = products.isNotEmpty()
        if (!hasProducts) {
            SettingsCard {
                Text(
                    stringResource(if (ready) R.string.support_loading else R.string.support_unavailable),
                    Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        val supporterPrice = billing.price(Products.SUPPORTER)
        val tips = Products.TIPS.mapNotNull { id -> billing.price(id)?.let { id to it } }
        if (supporter || supporterPrice != null) SectionLabel(stringResource(R.string.supporter))
        if (supporter || supporterPrice != null) SettingsCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (supporter) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Check, null, tint = MaterialTheme.colorScheme.primary)
                        Text(stringResource(R.string.support_owned), fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Text(stringResource(R.string.supporter_desc), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button({ context.activity()?.let { billing.buy(it, Products.SUPPORTER) } }, Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.support_become, supporterPrice.orEmpty()))
                    }
                }
            }
        }

        if (tips.isNotEmpty()) SectionLabel(stringResource(R.string.support_tip_title))
        if (tips.isNotEmpty()) SettingsCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.support_tip_desc), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    tips.forEach { (id, price) ->
                        OutlinedButton({ context.activity()?.let { billing.buy(it, id) } }, Modifier.weight(1f)) { Text(price, maxLines = 1) }
                    }
                }
            }
        }

        TextButton({ scope.launch { billing.restore() } }, Modifier.padding(start = 6.dp)) { Text(stringResource(R.string.support_restore)) }
    }
}
