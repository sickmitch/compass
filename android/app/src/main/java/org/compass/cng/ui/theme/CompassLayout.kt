package org.compass.cng.ui.theme

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * Shared layout vocabulary for every non-map Compass screen. All settings pages, trip creation
 * steps, favorites and vehicle management are composed from these pieces so spacing, surfaces
 * and typography stay identical across the app. Colours always come from the Material theme.
 */

/** Horizontal padding of every screen body. */
val CompassScreenPadding = 16.dp

/** Vertical gap between the blocks of a screen body. */
val CompassBlockSpacing = 16.dp

/** Scrollable screen body with the standard padding and block spacing. */
@Composable
fun CompassScreenColumn(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(
        horizontal = CompassScreenPadding,
        vertical = 12.dp,
    ),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(CompassBlockSpacing),
        content = content,
    )
}

/** A titled block: section label followed by its content. */
@Composable
fun CompassSection(
    title: String?,
    supportingText: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) CompassSectionHeader(title, supportingText)
        content()
    }
}

@Composable
fun CompassSectionHeader(title: String, supportingText: String? = null) {
    Column(
        modifier = Modifier.padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            title,
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
        supportingText?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The single card surface used for grouped content on every screen. */
@Composable
fun CompassCard(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = color,
        contentColor = contentColor,
    ) {
        Column(content = content)
    }
}

/** Card whose content is padded, for forms and free text. */
@Composable
fun CompassPaddedCard(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    spacing: Dp = 12.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    CompassCard(modifier, color, contentColor) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(spacing),
            content = content,
        )
    }
}

@Composable
fun CompassCardDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

/** Tonal round container for a leading icon. */
@Composable
fun CompassIconBadge(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    container: Color = MaterialTheme.colorScheme.secondaryContainer,
    content: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    size: Dp = 40.dp,
) {
    Surface(
        modifier = modifier.size(size),
        shape = CircleShape,
        color = container,
        contentColor = content,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(size * 0.55f))
        }
    }
}

/** Tonal round container with a number, for ordered stops and ranked results. */
@Composable
fun CompassNumberBadge(
    text: String,
    modifier: Modifier = Modifier,
    container: Color = MaterialTheme.colorScheme.secondaryContainer,
    content: Color = MaterialTheme.colorScheme.onSecondaryContainer,
) {
    Surface(
        modifier = modifier.size(40.dp),
        shape = CircleShape,
        color = container,
        contentColor = content,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        }
    }
}

/** Small tonal label. */
@Composable
fun CompassTag(
    text: String,
    container: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    content: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier: Modifier = Modifier,
) {
    Surface(modifier = modifier, color = container, contentColor = content, shape = MaterialTheme.shapes.small) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** One figure of a summary strip. */
data class CompassStat(val label: String, val value: String)

/** Row of key figures (distance, duration, …) on a tonal strip. */
@Composable
fun CompassStatStrip(stats: List<CompassStat>, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            stats.forEach { stat ->
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        stat.value,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        stat.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

enum class CompassNoticeTone { INFO, WARNING, ERROR, SUCCESS }

/** Tonal message block used for errors, warnings and explanations. */
@Composable
fun CompassNotice(
    message: String,
    modifier: Modifier = Modifier,
    tone: CompassNoticeTone = CompassNoticeTone.INFO,
    icon: ImageVector? = null,
) {
    val semantic = MaterialTheme.compassSemanticColors
    val (container, content) = when (tone) {
        CompassNoticeTone.INFO ->
            MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
        CompassNoticeTone.WARNING -> semantic.warningContainer to semantic.onWarningContainer
        CompassNoticeTone.ERROR ->
            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        CompassNoticeTone.SUCCESS -> semantic.successContainer to semantic.onSuccessContainer
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = container,
        contentColor = content,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                icon ?: if (tone == CompassNoticeTone.ERROR) Icons.Rounded.ErrorOutline else Icons.Rounded.Info,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Text(message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        }
    }
}

/** Sticky bottom area holding the primary action(s) of a screen. */
@Composable
fun CompassBottomBar(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = CompassScreenPadding, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content,
            )
        }
    }
}

/** Two buttons sharing a row, each with equal width. */
@Composable
fun CompassButtonRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** Spinner shown inside a busy button. */
@Composable
fun CompassButtonProgress(color: Color = MaterialTheme.colorScheme.onPrimary) {
    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = color)
    Spacer(modifier = Modifier.width(10.dp))
}

/** Full-screen centred progress state. */
@Composable
fun CompassLoadingState(message: String, supportingText: String? = null, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator()
            Text(message, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            supportingText?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** Centred illustration-free state with an optional action. */
@Composable
fun CompassEmptyState(
    icon: ImageVector,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Box(modifier = modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CompassIconBadge(icon, size = 64.dp)
            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            action?.invoke()
        }
    }
}

private const val MAP_SLOT = "map"
private const val SHEET_SLOT = "sheet"

/**
 * Map on top with a rounded sheet below it. The sheet takes the height its content needs, up
 * to [maxSheetFraction] of the screen. It never overlaps the map, so the map attribution stays
 * visible. Long sheet content must scroll inside [sheet].
 */
@Composable
fun CompassMapSheetLayout(
    map: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
    maxSheetFraction: Float = 0.62f,
    minMapHeight: Dp = 160.dp,
    sheet: @Composable ColumnScope.() -> Unit,
) {
    val overlap = 0.dp
    Layout(
        modifier = modifier.fillMaxSize(),
        content = {
            Box(Modifier.layoutId(MAP_SLOT)) { map(Modifier.fillMaxSize()) }
            Surface(
                modifier = Modifier.layoutId(SHEET_SLOT),
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 6.dp,
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp, bottom = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            modifier = Modifier.size(width = 36.dp, height = 4.dp),
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.outlineVariant,
                        ) {}
                    }
                    sheet()
                }
            }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val overlapPx = overlap.roundToPx()
        val maxSheet = minOf(
            (height * maxSheetFraction).toInt(),
            height - minMapHeight.roundToPx() + overlapPx,
        ).coerceAtLeast(0)
        val sheetPlaceable = measurables.first { it.layoutId == SHEET_SLOT }
            .measure(Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = maxSheet))
        val mapHeight = (height - sheetPlaceable.height + overlapPx).coerceIn(0, height)
        val mapPlaceable = measurables.first { it.layoutId == MAP_SLOT }
            .measure(Constraints.fixed(width, mapHeight))
        layout(width, height) {
            mapPlaceable.place(0, 0)
            sheetPlaceable.place(0, height - sheetPlaceable.height)
        }
    }
}

/** Padded, spaced column for the body of a [CompassMapSheetLayout] sheet. */
@Composable
fun CompassSheetBody(
    modifier: Modifier = Modifier,
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val base = modifier.fillMaxWidth()
    Column(
        modifier = (if (scrollable) base.verticalScroll(rememberScrollState()) else base)
            .padding(start = CompassScreenPadding, end = CompassScreenPadding, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
}

/** Title and supporting text at the top of a sheet or screen. */
@Composable
fun CompassTitleBlock(title: String, supportingText: String? = null, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() },
        )
        supportingText?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Tonal action tile used for every "choose how" grid (location method, stop source). A selected
 * tile switches to the success container so the active choice is unmistakable.
 */
@Composable
fun CompassChoiceTile(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    container: Color? = null,
    contentColor: Color? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val semantic = MaterialTheme.compassSemanticColors
    val background = container ?: if (selected) semantic.successContainer
    else MaterialTheme.colorScheme.surfaceContainerHigh
    val foreground = contentColor ?: if (selected) semantic.onSuccessContainer
    else MaterialTheme.colorScheme.onSurface
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .heightIn(min = CompassControlMinimumHeight)
            .semantics { this.selected = selected },
        shape = MaterialTheme.shapes.medium,
        color = background,
        contentColor = if (enabled) foreground else foreground.copy(alpha = 0.38f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
            Text(
                label,
                modifier = Modifier.weight(1f, fill = false),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            trailing?.invoke()
        }
    }
}

/** Lays out tiles two per row with equal widths. */
@Composable
fun <T> CompassTileGrid(
    items: List<T>,
    modifier: Modifier = Modifier,
    columns: Int = 2,
    tile: @Composable (T, Modifier) -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.chunked(columns).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                row.forEach { item -> tile(item, Modifier.weight(1f)) }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** Non-scrolling action area pinned to the bottom of a sheet. */
@Composable
fun CompassSheetActions(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = CompassScreenPadding, end = CompassScreenPadding, top = 4.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

/** Clickable or static row inside a [CompassCard]: badge, texts and optional trailing content. */
@Composable
fun CompassCardRow(
    title: String,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    overline: String? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    val body: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leading?.invoke()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                overline?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                supportingText?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            trailing?.invoke()
        }
    }
    if (onClick == null) {
        Box(modifier) { body() }
    } else {
        Surface(onClick = onClick, enabled = enabled, modifier = modifier, color = Color.Transparent) { body() }
    }
}
