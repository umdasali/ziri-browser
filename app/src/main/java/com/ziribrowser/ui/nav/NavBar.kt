package com.ziribrowser.ui.nav

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ziribrowser.ui.GlassSurface
import dev.chrisbanes.haze.HazeState

/** One destination in the bottom bar. [badge] is shown as a small count on the icon when above zero. */
data class NavItem(val route: String, val label: String, val icon: ImageVector, val badge: Int = 0)

/**
 * Floating glass bar. Only the selected destination shows its name, inside a tinted pill that slides
 * open; the others are icon-only, so the bar stays compact and easy to read at a glance.
 */
@Composable
fun ZiriNavBar(items: List<NavItem>, selectedRoute: String?, haze: HazeState, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    GlassSurface(modifier, shape = CircleShape, strong = true, haze = haze) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
        ) {
            // The chosen item takes whatever room the icons leave and shortens its label to fit, so a long translation or a large font never pushes the bar past the screen.
            items.forEach { item ->
                val chosen = item.route == selectedRoute
                NavBarItem(item, chosen, if (chosen) Modifier.weight(1f, fill = false) else Modifier) { onSelect(item.route) }
            }
        }
    }
}

@Composable
private fun NavBarItem(item: NavItem, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    // One progress value (0 = icon only, 1 = icon + name) drives the pill tint, the padding, the label's width and its fade together,
    // so they never get out of step with each other.
    val p by animateFloatAsState(if (selected) 1f else 0f, tween(280, easing = FastOutSlowInEasing), label = "navItem")
    val tint = lerp(scheme.onSurface.copy(alpha = 0.78f), scheme.primary, p)
    Row(
        modifier
            .height(48.dp)
            // A background in the pill shape, not clip(): clipping cut off the corners of the tab-count badge.
            .drawBehind { drawRoundRect(scheme.primary.copy(alpha = 0.16f * p), cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2)) }
            .selectable(selected = selected, role = androidx.compose.ui.semantics.Role.Tab, interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = (14f + 2f * p).dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BadgedBox(badge = { if (item.badge > 0) Badge { Text("${item.badge}") } }) {
            Icon(item.icon, if (selected) null else item.label, tint = tint) // the visible label already names the selected one
        }
        if (p > 0f) {
            Row(
                Modifier
                    // The label is measured at its natural size and revealed by width, so its text never re-wraps while opening.
                    .layout { m, c ->
                        val pl = m.measure(c.copy(minWidth = 0))
                        layout((pl.width * p).roundToInt(), pl.height) { pl.placeRelative(0, 0) }
                    }
                    .graphicsLayer { alpha = p; clip = true },
            ) {
                Spacer(Modifier.width(8.dp))
                // A very large system font is held to a size that still fits in the bar.
                val d = androidx.compose.ui.platform.LocalDensity.current
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, d.fontScale.coerceAtMost(1.3f))) {
                    Text(item.label, color = tint, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
