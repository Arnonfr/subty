package com.subtranslate.presentation.results

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.subtranslate.presentation.theme.*
import com.subtranslate.util.GOOGLE_TRANSLATE_LANGUAGES

@Composable
internal fun SeriesSubtitlesScreen(
    onBack: () -> Unit,
    translateEnabled: Boolean,
    viewModel: SeriesSubtitlesViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val available = state.episodes.count { it.versions.isNotEmpty() }
    val canDownload = !state.loading && !state.working && available > 0
    val targetName = GOOGLE_TRANSLATE_LANGUAGES.firstOrNull { it.first == viewModel.targetLanguage }?.second
        ?: viewModel.targetLanguage
    Column(Modifier.fillMaxSize().background(SubtyBg)) {
        SubtyTopBar("Series subtitles", onBack)
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SubtyText(viewModel.title, fontSize = 22)
            SubtyLabel("Season")
            LazyRow {
                items(viewModel.seasons.toList()) { season ->
                    SubtySegmentChip(
                        text = season.toString(),
                        selected = season == state.season,
                        onClick = { viewModel.loadSeason(season) },
                        modifier = Modifier.widthIn(min = 48.dp),
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                SubtyLabel(if (state.loading) "Searching…" else "$available of ${state.episodes.size} episodes")
                if (available > 0) SubtyButton(
                    text = if (state.selected.size == available) "Clear selection" else "Select all in season",
                    onClick = viewModel::selectAll,
                    small = true,
                    enabled = canDownload,
                )
            }
            LazyColumn(Modifier.weight(1f)) {
                items(state.episodes, key = { it.number }) { episode ->
                    var expanded by remember(state.season, episode.number) { mutableStateOf(false) }
                    val selected = state.selected[episode.number]
                    val first = episode.versions.firstOrNull()
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.weight(1f).heightIn(min = 54.dp).toggleable(
                                value = selected != null,
                                enabled = first != null && !state.working,
                                role = Role.Checkbox,
                                onValueChange = { viewModel.choose(episode.number, if (it) first else null) },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = selected != null, onCheckedChange = null, enabled = first != null && !state.working)
                            Column(Modifier.padding(start = 12.dp)) {
                                SubtyText("Episode ${episode.number}", fontSize = 14)
                                SubtyText((selected ?: first)?.languageCode?.uppercase() ?: "No subtitles found", fontSize = 12, color = SubtyText3)
                            }
                        }
                        if (episode.versions.isNotEmpty()) Box {
                            SubtyButton(
                                text = "${episode.versions.size} versions",
                                onClick = { expanded = true },
                                enabled = !state.working,
                                small = true,
                            )
                            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                                episode.versions.forEach { version ->
                                    DropdownMenuItem(
                                        text = { SubtyText("${version.languageCode.uppercase()} · ${version.fileName}", fontSize = 13) },
                                        onClick = {
                                            viewModel.choose(episode.number, version)
                                            expanded = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                    SubtyDividerDim()
                }
            }
            state.message?.let { SubtyText(it, fontSize = 12, color = SubtyText3) }
            if (!state.loading && state.episodes.isEmpty()) {
                SubtyButton("Retry season", { viewModel.loadSeason(state.season) }, enabled = !state.working)
            }
            SubtyButton(
                "Download ${state.selected.size} selected",
                { viewModel.downloadBatch(all = false) },
                Modifier.fillMaxWidth(), SubtyButtonStyle.FILLED,
                enabled = canDownload && state.selected.isNotEmpty(),
            )
            SubtyButton(
                "Download all in season",
                { viewModel.downloadBatch(all = true) },
                Modifier.fillMaxWidth(),
                enabled = canDownload,
            )
            if (translateEnabled && state.downloadedCount > 0) SubtyButton(
                "Translate ${state.downloadedCount} files to $targetName",
                viewModel::translateBatch,
                Modifier.fillMaxWidth(),
                enabled = !state.working && !state.loading,
            )
        }
    }
}
