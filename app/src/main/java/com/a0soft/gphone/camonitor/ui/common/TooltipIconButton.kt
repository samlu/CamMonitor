package com.a0soft.gphone.camonitor.ui.common

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable

/**
 * Wraps an icon button with a Material 3 [PlainTooltip] revealed on long-press.
 * Use [TooltipAnchorPosition.Below] for top toolbars and [TooltipAnchorPosition.Above] for bottom bars.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TooltipIconButton(
    label: String,
    above: Boolean = false,
    content: @Composable () -> Unit
) {
    val position = if (above) TooltipAnchorPosition.Above else TooltipAnchorPosition.Below
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(position),
        tooltip = {
            PlainTooltip {
                Text(label)
            }
        },
        state = rememberTooltipState()
    ) {
        content()
    }
}
