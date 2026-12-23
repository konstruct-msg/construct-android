package com.construct.messenger.ui.screens.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.construct.messenger.R
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CornerRadius
import com.construct.messenger.ui.theme.HairlineBorder
import com.construct.messenger.ui.theme.CTSpace

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsBar(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    CenterAlignedTopAppBar(
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = {
            if (onBack != null) IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
            }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = CTColor.settingsGround),
        windowInsets = WindowInsets(0),
    )
}

@Composable
internal fun SettingsHeading(title: String, color: Color = MaterialTheme.colorScheme.onSurface) {
    Text(
        title,
        modifier = Modifier.padding(horizontal = CTSpace.l).padding(top = CTSpace.xl, bottom = CTSpace.m).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = color,
    )
}

/**
 * A hairline between the rows of a card, in [CTColor.settingsLine] (`outlineVariant` vanishes
 * on black), from where the label starts: [inset] is the row's leading padding, or
 * [SettingsIconRowInset] for rows with an icon. **Canon:** iOS `ConstructRowDivider(indent:)`.
 */
@Composable
internal fun SettingsDivider(modifier: Modifier = Modifier, inset: Dp = CTSpace.l) {
    HorizontalDivider(modifier = modifier.padding(start = inset), color = CTColor.settingsLine)
}

/** Where a row's label starts when it has an icon: `ListItem`'s leading padding, the icon, its gap. */
internal val SettingsIconRowInset: Dp = CTSpace.l + CTIcon.nav + CTSpace.l

/**
 * A group of settings rows on a raised card: `surfaceContainer` on the black ground, a hairline
 * edge, the card radius. **Canon:** iOS `CTSectionGroup` — the structure the flat layout lacked
 * (owner, 2026-12-02: iOS's proportions read better).
 */
@Composable
internal fun SettingsCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(CornerRadius.small),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(HairlineBorder, MaterialTheme.colorScheme.outlineVariant),
        content = content,
    )
}

/**
 * The outlined button of settings, in the accent: edge, label and icon (6:1 on black). **Canon:**
 * iOS, the secondary button role — Invite is the one action on the root that is not a row.
 */
@Composable
internal fun SettingsOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = ButtonDefaults.outlinedShape,
    content: @Composable RowScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = shape,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.primary),
        border = BorderStroke(
            ButtonDefaults.outlinedButtonBorder().width,
            if (enabled) scheme.primary else CTColor.settingsLine,
        ),
        content = content,
    )
}

/**
 * A [SettingsCard] with the screen's side margin, for the detail screens. Rows bring their own
 * padding; free content (a slider, a sample) asks for the card's with [contentPadding].
 */
@Composable
internal fun SettingsRows(
    modifier: Modifier = Modifier,
    contentPadding: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    SettingsCard(modifier.padding(horizontal = CTSpace.l)) {
        if (contentPadding) {
            Column(Modifier.padding(CTSpace.l), verticalArrangement = Arrangement.spacedBy(CTSpace.s), content = content)
        } else {
            content()
        }
    }
}

/** One of a few: a heading, a radio row each, and what the choice means beneath. */
@Composable
internal fun <T> ChoiceSection(
    title: String,
    footer: String,
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    label: @Composable (T) -> Unit,
) {
    SettingsHeading(title = title)
    SettingsRows(modifier = Modifier.selectableGroup()) {
        options.forEachIndexed { index, option ->
            if (index > 0) SettingsDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(selected = option == selected, role = Role.RadioButton, onClick = { onSelect(option) })
                    .padding(horizontal = CTSpace.l, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    label(option)
                }
                RadioButton(selected = option == selected, onClick = null)
            }
        }
    }
    ChoiceFooter(footer)
}

@Composable
internal fun ChoiceFooter(footer: String) {
    Text(
        text = footer,
        style = CTFont.caption,
        color = CTColor.textDim,
        modifier = Modifier.padding(horizontal = CTSpace.l, vertical = CTSpace.s),
    )
}
