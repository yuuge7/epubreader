package com.ebookreader.presentation.common

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch

/**
 * Shows [message] once in [snackbar] and hands it back with [consume].
 *
 * The snackbar runs in the composition's own scope, not in the effect keyed on the
 * message: consuming the message changes that key, which cancelled the effect, and the
 * snackbar with it, before it was ever drawn. Every import error, backup result and
 * catalogue failure was lost that way.
 */
@Composable
fun ShowMessage(message: String?, snackbar: SnackbarHostState, consume: () -> Unit) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        consume()
        scope.launch { snackbar.showSnackbar(text) }
    }
}
