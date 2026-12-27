package org.compass.cng.ui.theme

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

val CompassControlMinimumHeight = 56.dp
val CompassCompactControlMinimumHeight = 48.dp

@Composable
fun CompassButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    contentPadding: PaddingValues = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = CompassControlMinimumHeight),
        enabled = enabled,
        shape = MaterialTheme.shapes.extraLarge,
        colors = colors,
        contentPadding = contentPadding,
        content = { CenteredLabel(content) },
    )
}

@Composable
fun CompassOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.outlinedButtonColors(),
    contentPadding: PaddingValues = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
    content: @Composable RowScope.() -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = CompassControlMinimumHeight),
        enabled = enabled,
        shape = MaterialTheme.shapes.extraLarge,
        colors = colors,
        contentPadding = contentPadding,
        content = { CenteredLabel(content) },
    )
}

@Composable
fun CompassTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.textButtonColors(),
    content: @Composable RowScope.() -> Unit,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = CompassCompactControlMinimumHeight),
        enabled = enabled,
        shape = MaterialTheme.shapes.extraLarge,
        colors = colors,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        content = { CenteredLabel(content) },
    )
}

/** The two answers of a dialog, side by side with equal size: dismiss first, confirm last. */
@Composable
fun CompassDialogActions(
    confirmLabel: String,
    onConfirm: () -> Unit,
    dismissLabel: String,
    onDismiss: () -> Unit,
    confirmEnabled: Boolean = true,
    dismissEnabled: Boolean = true,
) {
    val padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
    Row(
        // A label on two lines makes both buttons taller.
        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CompassOutlinedButton(
            onClick = onDismiss,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            enabled = dismissEnabled,
            contentPadding = padding,
        ) { Text(dismissLabel) }
        CompassButton(
            onClick = onConfirm,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            enabled = confirmEnabled,
            contentPadding = padding,
        ) { Text(confirmLabel) }
    }
}

/** A label on more than one line is start-aligned unless the button says otherwise. */
@Composable
private fun RowScope.CenteredLabel(content: @Composable RowScope.() -> Unit) {
    ProvideTextStyle(LocalTextStyle.current.copy(textAlign = TextAlign.Center)) { content() }
}
