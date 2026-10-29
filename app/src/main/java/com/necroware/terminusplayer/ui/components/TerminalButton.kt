package com.necroware.terminusplayer.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

enum class TerminalButtonVariant {
    /** Primary accent border (1dp), phosphor glow background (primary 0.15 alpha), monospace primary text. */
    PRIMARY,

    /** Muted border (1dp outline), transparent background, subdued monospace text. */
    SECONDARY,

    /** High-emphasis filled primary background with high-contrast onPrimary text. */
    SOLID,

    /** Error border (1dp), subtle error glow background (error 0.15 alpha), monospace error text. */
    DANGER
}

/** Formats a string as `[ LABEL ]` without adding duplicate brackets. */
fun formatTerminalButtonLabel(label: String): String {
    val trimmed = label.trim()
    if (trimmed.isEmpty()) return ""
    return if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
        trimmed
    } else {
        "[ $trimmed ]"
    }
}

/**
 * Terminal-styled interactive button adhering to the Terminus CRT / console theme.
 * Uses sharp rectangular borders, monospace typography, and CRT glow fills.
 */
@Composable
fun TerminalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    variant: TerminalButtonVariant = TerminalButtonVariant.PRIMARY,
    content: @Composable RowScope.() -> Unit
) {
    val (borderColor, backgroundColor, contentColor) = when (variant) {
        TerminalButtonVariant.PRIMARY -> Triple(
            MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
            MaterialTheme.colorScheme.primary
        )
        TerminalButtonVariant.SECONDARY -> Triple(
            MaterialTheme.colorScheme.outline.copy(alpha = 0.8f),
            Color.Transparent,
            MaterialTheme.colorScheme.onSurfaceVariant
        )
        TerminalButtonVariant.SOLID -> Triple(
            MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.onPrimary
        )
        TerminalButtonVariant.DANGER -> Triple(
            MaterialTheme.colorScheme.error,
            MaterialTheme.colorScheme.error.copy(alpha = 0.15f),
            MaterialTheme.colorScheme.error
        )
    }

    val disabledAlpha = if (enabled) 1f else 0.38f

    Surface(
        onClick = onClick,
        modifier = modifier.alpha(disabledAlpha),
        enabled = enabled,
        shape = RectangleShape,
        color = backgroundColor,
        contentColor = contentColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )
    }
}

/**
 * Convenience text overload for [TerminalButton]. Automatically wraps the label
 * in terminal brackets `[ LABEL ]` if not already enclosed.
 */
@Composable
fun TerminalButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    variant: TerminalButtonVariant = TerminalButtonVariant.PRIMARY,
    leadingIcon: (@Composable () -> Unit)? = null
) {
    TerminalButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        variant = variant
    ) {
        if (leadingIcon != null) {
            leadingIcon()
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = formatTerminalButtonLabel(text),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (variant == TerminalButtonVariant.SOLID || variant == TerminalButtonVariant.PRIMARY) {
                FontWeight.Bold
            } else {
                FontWeight.Normal
            },
            textAlign = TextAlign.Center,
            overflow = TextOverflow.Ellipsis,
            softWrap = true,
            maxLines = 2
        )
    }
}
