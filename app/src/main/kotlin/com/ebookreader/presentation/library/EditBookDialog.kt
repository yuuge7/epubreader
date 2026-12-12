package com.ebookreader.presentation.library

import androidx.compose.runtime.saveable.rememberSaveable
import com.ebookreader.domain.model.formatSeriesIndex
import com.ebookreader.domain.model.parseSeriesIndex
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Title
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ebookreader.domain.model.Book

@Composable
fun EditBookDialog(
    book: Book,
    onSave: (title: String, author: String, series: String?, seriesIndex: Float?) -> Unit,
    onDismiss: () -> Unit
) {
    // Saveable: rotating the screen keeps what was typed.
    var title by rememberSaveable(book.id) { mutableStateOf(book.title) }
    var author by rememberSaveable(book.id) { mutableStateOf(book.author) }
    var series by rememberSaveable(book.id) { mutableStateOf(book.series.orEmpty()) }
    var number by rememberSaveable(book.id) { mutableStateOf(book.seriesIndex?.let(::formatSeriesIndex).orEmpty()) }
    // A number that does not parse is an error rather than silently dropped.
    val numberValid = number.isBlank() || parseSeriesIndex(number) != null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit details") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    leadingIcon = { Icon(Icons.Default.Title, null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = author,
                    onValueChange = { author = it },
                    label = { Text("Author") },
                    leadingIcon = { Icon(Icons.Default.Person, null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = series,
                        onValueChange = { series = it },
                        label = { Text("Series") },
                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.LibraryBooks, null) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = number,
                        onValueChange = { number = it },
                        label = { Text("No.") },
                        isError = !numberValid,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.width(76.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        title.trim(),
                        author.trim(),
                        series.trim().ifBlank { null },
                        parseSeriesIndex(number),
                    )
                },
                enabled = title.isNotBlank() && numberValid
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
