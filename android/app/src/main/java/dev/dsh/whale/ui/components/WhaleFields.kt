package dev.dsh.whale.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.dsh.whale.ui.theme.WhaleTheme

private val FieldShape = RoundedCornerShape(12.dp)

@Composable
private fun FieldFrame(
    empty: Boolean,
    focused: Boolean,
    enabled: Boolean,
    isError: Boolean,
    singleLine: Boolean,
    label: (@Composable () -> Unit)?,
    placeholder: (@Composable () -> Unit)?,
    supportingText: (@Composable () -> Unit)?,
    leadingIcon: (@Composable () -> Unit)?,
    trailingIcon: (@Composable () -> Unit)?,
    field: @Composable () -> Unit,
) {
    val colors = WhaleTheme.colors
    val edge by animateColorAsState(
        when { isError -> colors.danger; focused -> colors.accentFill; else -> Color.Transparent },
        label = "field",
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (label != null) CompositionLocalProvider(LocalContentColor provides if (isError) colors.danger else colors.textMuted) {
            ProvideTextStyle(MaterialTheme.typography.labelMedium, label)
        }
        Row(
            Modifier.fillMaxWidth().background(if (enabled) colors.raised else colors.raised.copy(alpha = 0.5f), FieldShape)
                .border(1.5.dp, edge, FieldShape).heightIn(min = 46.dp).padding(horizontal = 14.dp, vertical = if (singleLine) 6.dp else 12.dp),
            verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CompositionLocalProvider(LocalContentColor provides colors.textFaint) { leadingIcon?.invoke() }
            Box(Modifier.weight(1f)) {
                if (empty && placeholder != null) CompositionLocalProvider(LocalContentColor provides colors.textFaint) {
                    ProvideTextStyle(MaterialTheme.typography.bodyLarge.copy(fontSize = MaterialTheme.typography.titleSmall.fontSize), placeholder)
                }
                field()
            }
            CompositionLocalProvider(LocalContentColor provides colors.textFaint) { trailingIcon?.invoke() }
        }
        if (supportingText != null) CompositionLocalProvider(LocalContentColor provides if (isError) colors.danger else colors.textFaint) {
            ProvideTextStyle(MaterialTheme.typography.labelMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal), supportingText)
        }
    }
}

@Composable
private fun fieldTextStyle(base: TextStyle?, enabled: Boolean): TextStyle {
    val colors = WhaleTheme.colors
    return (base ?: MaterialTheme.typography.bodyLarge.copy(fontSize = MaterialTheme.typography.titleSmall.fontSize))
        .copy(color = if (enabled) colors.text else colors.textMuted)
}

/** Label above, filled well below: long Chinese labels never collide with a notched outline. */
@Composable
internal fun WhaleTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    singleLine: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    isError: Boolean = false,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    textStyle: TextStyle? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    BasicTextField(
        value = value, onValueChange = onValueChange, modifier = modifier.semantics(mergeDescendants = true) {}, enabled = enabled,
        textStyle = fieldTextStyle(textStyle, enabled), singleLine = singleLine, minLines = minLines, maxLines = maxLines,
        visualTransformation = visualTransformation, keyboardOptions = keyboardOptions, keyboardActions = keyboardActions,
        interactionSource = interaction, cursorBrush = SolidColor(WhaleTheme.colors.accent),
        decorationBox = { FieldFrame(value.isEmpty(), focused, enabled, isError, singleLine, label, placeholder, supportingText, leadingIcon, trailingIcon, it) },
    )
}

@Composable
internal fun WhaleTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = Int.MAX_VALUE,
    placeholder: (@Composable () -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    BasicTextField(
        value = value, onValueChange = onValueChange, modifier = modifier, enabled = enabled,
        textStyle = fieldTextStyle(null, enabled), minLines = minLines, maxLines = maxLines,
        interactionSource = interaction, cursorBrush = SolidColor(WhaleTheme.colors.accent),
        decorationBox = { FieldFrame(value.text.isEmpty(), focused, enabled, false, false, null, placeholder, null, null, null, it) },
    )
}

@Composable
internal fun SearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    clearDescription: String,
    modifier: Modifier = Modifier,
    /** For a field that slides in on demand: takes the keyboard when it appears. */
    autoFocus: Boolean = false,
    onClose: (() -> Unit)? = null,
) {
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    if (autoFocus) LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    WhaleTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth().focusRequester(focus),
        singleLine = true,
        placeholder = { Text(placeholder, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
        leadingIcon = { Icon(WhaleIcons.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
        trailingIcon = if (value.isEmpty() && onClose == null) null else ({
            IconAction(
                WhaleIcons.Close, clearDescription, size = 30.dp, iconSize = 17.dp, tint = WhaleTheme.colors.textMuted,
                onClick = { if (value.isNotEmpty()) onValueChange("") else { manager.clearFocus(); onClose?.invoke() } },
            )
        }),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { manager.clearFocus() }),
    )
}
