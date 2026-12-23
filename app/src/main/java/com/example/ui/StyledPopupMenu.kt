package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

enum class PopupAnchorPlacement {
    /** Предпочитает располагаться вплотную над кнопкой (как выбор модели и thinking). */
    ABOVE,
    /** Предпочитает располагаться сразу под кнопкой, а при нехватке места — вплотную над ней. */
    BELOW_OR_ABOVE
}

/**
 * Единый стиль всплывающих списков приложения:
 * - привязан вплотную к якорному элементу (без лишнего отступа 48.dp от M3 DropdownMenu);
 * - контрастный фон `surfaceContainerHighest`, рамка `outline`, тень `14.dp`.
 */
@Composable
fun StyledAnchoredPopup(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    placement: PopupAnchorPlacement = PopupAnchorPlacement.ABOVE,
    alignEnd: Boolean = false,
    anchorVisualInset: Dp = 10.dp,
    verticalGap: Dp = 4.dp,
    screenMargin: Dp = 12.dp,
    minWidth: Dp = 200.dp,
    maxWidth: Dp = 340.dp,
    exactWidth: Dp? = null,
    maxHeight: Dp = 320.dp,
    popupTestTag: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    if (!expanded) return
    val density = LocalDensity.current
    val positionProvider = remember(density, placement, alignEnd, anchorVisualInset, verticalGap, screenMargin) {
        createStyledPopupPositionProvider(
            density = density,
            placement = placement,
            alignEnd = alignEnd,
            anchorVisualInset = anchorVisualInset,
            verticalGap = verticalGap,
            screenMargin = screenMargin
        )
    }
    Popup(
        popupPositionProvider = positionProvider,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = true)
    ) {
        val widthModifier = if (exactWidth != null) {
            Modifier.width(exactWidth)
        } else {
            Modifier.widthIn(min = minWidth, max = maxWidth)
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            shadowElevation = 14.dp,
            modifier = widthModifier.let { mod ->
                if (!popupTestTag.isNullOrBlank()) mod.testTag(popupTestTag) else mod
            }
        ) {
            Column(
                modifier = Modifier
                    .heightIn(max = maxHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 6.dp, horizontal = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                content = content
            )
        }
    }
}

@Composable
fun StyledPopupMenuItem(
    selected: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                } else {
                    Color.Transparent
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (leadingIcon != null) {
            leadingIcon()
        }
        Column(modifier = Modifier.weight(1f)) {
            content()
        }
        if (trailingContent != null) {
            trailingContent()
        }
    }
}

private fun createStyledPopupPositionProvider(
    density: Density,
    placement: PopupAnchorPlacement,
    alignEnd: Boolean,
    anchorVisualInset: Dp,
    verticalGap: Dp,
    screenMargin: Dp
): PopupPositionProvider {
    val insetPx = with(density) { anchorVisualInset.roundToPx() }
    val gapPx = with(density) { verticalGap.roundToPx() }
    val marginPx = with(density) { screenMargin.roundToPx() }

    return object : PopupPositionProvider {
        override fun calculatePosition(
            anchorBounds: IntRect,
            windowSize: IntSize,
            layoutDirection: LayoutDirection,
            popupContentSize: IntSize
        ): IntOffset {
            val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(marginPx)
            val rawX = if (alignEnd) {
                anchorBounds.right - popupContentSize.width
            } else {
                anchorBounds.left
            }
            val x = rawX.coerceIn(marginPx, maxX)

            val maxY = (windowSize.height - popupContentSize.height - marginPx).coerceAtLeast(marginPx)
            val yAbove = anchorBounds.top - popupContentSize.height + insetPx
            val yBelow = anchorBounds.bottom + gapPx
            val rawY = when (placement) {
                PopupAnchorPlacement.ABOVE -> {
                    if (yAbove >= marginPx || yBelow + popupContentSize.height > windowSize.height - marginPx) {
                        yAbove
                    } else {
                        yBelow
                    }
                }
                PopupAnchorPlacement.BELOW_OR_ABOVE -> {
                    if (yBelow + popupContentSize.height <= windowSize.height - marginPx) {
                        yBelow
                    } else {
                        anchorBounds.top - popupContentSize.height - gapPx
                    }
                }
            }
            return IntOffset(x, rawY.coerceIn(marginPx, maxY))
        }
    }
}
