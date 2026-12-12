package io.github.xerootg.gemstone.apps

import io.github.xerootg.gemstone.ui.scrubberWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import io.github.xerootg.gemstone.GemApp
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.Alignment
import io.github.xerootg.gemstone.data.AppEntry
import io.github.xerootg.gemstone.data.NotificationService
import io.github.xerootg.gemstone.ui.LetterRow
import io.github.xerootg.gemstone.ui.rememberLetterJump
import io.github.xerootg.gemstone.ui.LetterIndex
import io.github.xerootg.gemstone.ui.JumpMarker
import io.github.xerootg.gemstone.ui.MarkerShape
import io.github.xerootg.gemstone.ui.LocalPalette
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.GemText
import io.github.xerootg.gemstone.ui.GemType
import io.github.xerootg.gemstone.ui.forField
import io.github.xerootg.gemstone.ui.gemUnits

@Composable
fun AppsScreen(app: GemApp) {
    val apps by app.apps.apps.collectAsState()
    val hidden by app.prefs.hiddenApps.collectAsState()
    val notes by NotificationService.notes.collectAsState()
    val palette = LocalPalette.current
    val focus = LocalFocusManager.current
    val listState = rememberLazyListState()
    var query by rememberSaveable { mutableStateOf("") }

    val matches = remember(apps, query, hidden) { appsFor(apps, query, hidden, AppEntry::key, AppEntry::label) }
    val list = remember(matches, query) { appRows(matches, query.isNotBlank(), AppEntry::label, AppEntry::key) }
    val jump = rememberLetterJump(list, null, listState::requestScrollToItem)

    // The search box sits in the title slot over the header; the list starts below it.
    GemScreen("apps", titleSlot = {
        BasicTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            // The plain ramp style: a field lays its text out at the density the app provides,
            // whose sp already follow the canvas, so the correction drawn text needs is not applied.
            textStyle = GemType.Item.copy(color = palette.text).forField(),
            cursorBrush = SolidColor(palette.accent),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = {
                matches.firstOrNull()?.let { launchApp(app, it.item) }
                focus.clearFocus()
                query = ""
            }),
            modifier = Modifier.fillMaxWidth().padding(horizontal = gemUnits(8f), vertical = gemUnits(5f)),
            decorationBox = { field ->
                Box {
                    // Drawn over the header's strokes, so it takes the secondary text colour to stay readable.
                    if (query.isEmpty()) GemText("search", GemType.Item, color = palette.dim)
                    field()
                }
            },
        )
    }) {
        Box(Modifier.fillMaxSize().imePadding()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(end = scrubberWidth()),
                contentPadding = WindowInsets.navigationBars.asPaddingValues(),
            ) {
                items(list.rows, key = { row -> row.key }) { row ->
                    when (row) {
                        is LetterRow.Header -> JumpMarker(row.letter, MarkerShape.Row, jump)
                        is LetterRow.Item -> {
                            // A hidden app's row says so in place of its notification, so a tap opens the app.
                            val shown = row.item
                            AppListRow(app, shown.item, notes[shown.item.owner], opensNotification = !shown.hidden, hidden = shown.hidden)
                        }
                    }
                }
            }
            LetterIndex(jump, Modifier.align(Alignment.CenterEnd).navigationBarsPadding())
        }
    }
}
