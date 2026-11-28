package io.github.kauri_off.kiroku.profile

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.window.DialogProperties
import androidx.window.core.layout.WindowSizeClass.Companion.HEIGHT_DP_MEDIUM_LOWER_BOUND
import io.github.kauri_off.kiroku.R
import io.github.kauri_off.kiroku.core.link.USER_NAME_MAX_LENGTH
import io.github.kauri_off.kiroku.design.component.WindowWithoutAutofill
import io.github.kauri_off.kiroku.design.component.withoutAutofill
import io.github.kauri_off.kiroku.design.theme.Spacing

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OpenProfileDialog(
    dialog: OpenProfile,
    onEvent: (ProfileEvent) -> Unit,
) {
    val name = dialog.nameToOpen()
    val open: () -> Unit = { name?.let { onEvent(ProfileEvent.OpenProfile(it)) } }
    val dismiss = { onEvent(ProfileEvent.DismissOpenProfile) }
    val title = @Composable { Text(stringResource(R.string.profile_open_another)) }
    val confirm = @Composable { TextButton(onClick = { open() }, enabled = name != null) { Text(stringResource(R.string.profile_open)) } }
    val cancel = @Composable { TextButton(onClick = dismiss) { Text(stringResource(R.string.profile_cancel)) } }
    val properties =
        DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false)
    val modifier = profileDialogViewport(dismiss)
    val short = !currentWindowAdaptiveInfoV2().windowSizeClass.isHeightAtLeastBreakpoint(HEIGHT_DP_MEDIUM_LOWER_BOUND)
    if (!short) {
        // The fields scroll between the title and the buttons when the keyboard leaves them too little room.
        AlertDialog(
            onDismissRequest = dismiss,
            title = title,
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { Fields(dialog, open, onEvent) } },
            confirmButton = confirm,
            dismissButton = cancel,
            properties = properties,
            modifier = modifier,
        )
    } else {
        // Above a keyboard in a short window there is no room for both the field and pinned buttons: all of it scrolls.
        BasicAlertDialog(onDismissRequest = dismiss, properties = properties, modifier = modifier) {
            Surface(
                shape = AlertDialogDefaults.shape,
                color = AlertDialogDefaults.containerColor,
                tonalElevation = AlertDialogDefaults.TonalElevation,
            ) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(Spacing.xl),
                    verticalArrangement = Arrangement.spacedBy(Spacing.l),
                ) {
                    ProvideTextStyle(MaterialTheme.typography.headlineSmall) { title() }
                    Fields(dialog, open, onEvent)
                    Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                        cancel()
                        confirm()
                    }
                }
            }
        }
    }
}

@Composable
private fun profileDialogViewport(onDismiss: () -> Unit): Modifier {
    val dismiss by rememberUpdatedState(onDismiss)
    var panelBounds by remember { mutableStateOf(Rect.Zero) }
    // Keep the Android window full-size while the IME resizes the space around the panel.
    return Modifier
        .fillMaxSize()
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                if (down.position !in panelBounds) {
                    down.consume()
                    val up = waitForUpOrCancellation()
                    if (up != null && up.position !in panelBounds) {
                        up.consume()
                        dismiss()
                    }
                }
            }
        }.safeDrawingPadding()
        .padding(horizontal = Spacing.xl)
        .wrapContentSize()
        .onPlaced { panelBounds = it.boundsInRoot() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Fields(
    dialog: OpenProfile,
    open: () -> Unit,
    onEvent: (ProfileEvent) -> Unit,
) {
    WindowWithoutAutofill()
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    // A name the dialog opens with is chosen whole, so typing replaces it.
    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(dialog.name, TextRange(0, dialog.name.length)))
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.l)) {
        OutlinedTextField(
            value = if (field.text == dialog.name) field else TextFieldValue(dialog.name, TextRange(dialog.name.length)),
            onValueChange = {
                field = it
                onEvent(ProfileEvent.TypeName(it.text))
            },
            label = { Text(stringResource(R.string.profile_user_name)) },
            isError = dialog.refused,
            supportingText =
                if (dialog.refused) {
                    { Text(pluralStringResource(R.plurals.profile_name_refused, USER_NAME_MAX_LENGTH, USER_NAME_MAX_LENGTH)) }
                } else {
                    null
                },
            singleLine = true,
            keyboardOptions =
                KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Go,
                ),
            keyboardActions = KeyboardActions(onGo = { open() }),
            modifier =
                Modifier
                    .withoutAutofill()
                    .fillMaxWidth()
                    .focusRequester(focus)
                    .testTag(ProfileTags.nameField),
        )
        if (dialog.recent.isNotEmpty()) {
            Column {
                Text(
                    stringResource(R.string.profile_recent),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    for (recent in dialog.recent) {
                        SuggestionChip(onClick = { onEvent(ProfileEvent.OpenProfile(recent)) }, label = { Text(recent) })
                    }
                }
            }
        }
    }
}
