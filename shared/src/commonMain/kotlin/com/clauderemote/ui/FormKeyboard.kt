package com.clauderemote.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType

/** For a value typed exactly (a host, a path, a code, a key, a password): no corrections, no capital first letter. */
internal fun plainKeyboard(type: KeyboardType, ime: ImeAction = ImeAction.Done): KeyboardOptions = KeyboardOptions(
    capitalization = KeyboardCapitalization.None,
    autoCorrectEnabled = false,
    keyboardType = type,
    imeAction = ime,
)
