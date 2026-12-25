package com.clauderemote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.clauderemote.model.SshServer
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import kotlinx.coroutines.flow.drop

/** What the Launcher is searched for. Held by App, so that it outlives an opened session. */
@Stable
internal class LauncherSearch {
    var query by mutableStateOf("")
    var filter by mutableStateOf(SessionFilter.All)

    /** Something is left out of the list. */
    val active: Boolean get() = query.isNotBlank() || filter != SessionFilter.All

    fun clear() {
        query = ""
        filter = SessionFilter.All
    }

    /** A server has no activity, so a status filter leaves none. */
    fun servers(all: List<SshServer>): List<SshServer> = when {
        filter != SessionFilter.All -> emptyList()
        query.isBlank() -> all
        else -> all.filter { TextMatch.matches(query, it.name, it.displayAddress) }
    }
}

/** The search field and the status chips under the Launcher's top bar; beside each other where there is room. */
@Composable
internal fun LauncherSearchBar(search: LauncherSearch, counts: Map<SessionFilter, Int>, modifier: Modifier = Modifier) {
    val field: @Composable (Modifier) -> Unit = { m ->
        SessionSearchField(search.query, { search.query = it }, m, placeholder = "Search sessions and servers…", minHeight = 36.dp)
    }
    val chips: @Composable () -> Unit = {
        SessionFilterChips(search.filter, counts, { search.filter = it }, countAll = true, touchHeight = 36.dp)
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        if (maxWidth >= 600.dp) Row(
            Modifier.padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            field(Modifier.weight(1f))
            chips()
        } else Column(Modifier.padding(top = 8.dp)) {
            field(Modifier.fillMaxWidth())
            chips()
        }
    }
}

/** A changed search shows its results from the first one; coming back to an unchanged one keeps the place in the list. */
@Composable
internal fun ScrollToResults(search: LauncherSearch, listState: LazyListState) = LaunchedEffect(search, listState) {
    snapshotFlow { search.query.trim() to search.filter }.drop(1).collect { listState.scrollToItem(0) }
}

/** [silent]: servers whose last scan did not answer — what is searched for may be there. */
@Composable
internal fun NothingFoundCard(search: LauncherSearch, silent: List<String>) {
    val c = CRTheme.colors
    CRCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(nothingFoundText(search.query.trim(), search.filter), style = CRType.bodyDim, color = c.textDim)
            if (silent.isNotEmpty()) Text(silentServersText(silent), style = CRType.bodyDim, color = c.textDim)
            TextButton(onClick = search::clear) { Text("Zobrazit vše", style = CRType.bodyDim, color = c.accent) }
        }
    }
}

internal fun silentServersText(names: List<String>): String =
    "${names.joinToString(", ")} neodpověděl${if (names.size > 1) "y" else ""}, seznam může být starý"
