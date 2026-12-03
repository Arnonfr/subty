package com.subtranslate.presentation.results

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.subtranslate.data.local.datastore.SettingsDataStore
import com.subtranslate.data.remote.tmdb.SearchSession
import com.subtranslate.data.remote.tmdb.TmdbApi
import com.subtranslate.data.repository.SubtitleRepositoryImpl
import com.subtranslate.domain.model.SubtitleFile
import com.subtranslate.domain.model.SubtitleSearchResult
import com.subtranslate.domain.model.TranslationStatus
import com.subtranslate.domain.usecase.DownloadSubtitleUseCase
import com.subtranslate.domain.usecase.SaveSubtitleUseCase
import com.subtranslate.domain.usecase.SearchSubtitlesUseCase
import com.subtranslate.domain.usecase.TranslateSubtitleUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

internal data class SeriesEpisode(val number: Int, val versions: List<SubtitleSearchResult>)
private data class DownloadedEpisode(val file: SubtitleFile, val name: String, val language: String)

internal data class SeriesSubtitlesState(
    val season: Int,
    val episodes: List<SeriesEpisode> = emptyList(),
    val selected: Map<Int, SubtitleSearchResult> = emptyMap(),
    val loading: Boolean = true,
    val working: Boolean = false,
    val downloadedCount: Int = 0,
    val message: String? = null,
)

@HiltViewModel
internal class SeriesSubtitlesViewModel @Inject constructor(
    session: SearchSession,
    settings: SettingsDataStore,
    private val tmdbApi: TmdbApi,
    private val repository: SubtitleRepositoryImpl,
    private val search: SearchSubtitlesUseCase,
    private val download: DownloadSubtitleUseCase,
    private val save: SaveSubtitleUseCase,
    private val translate: TranslateSubtitleUseCase,
) : ViewModel() {
    val title = session.movieTitle.orEmpty()
    val targetLanguage = settings.defaultTargetLanguage
    private val imdbId = session.imdbId
    private val tmdbId = session.tmdbId
    private val languages = session.languages
    private val initialSeason = session.season ?: 1
    private val initialEpisodeCount = session.episodesCount
    val seasons = 1..maxOf(initialSeason, session.seasonsCount ?: 1)
    private val downloaded = linkedMapOf<Triple<Int, Int, Int>, DownloadedEpisode>()
    private val translated = mutableSetOf<Triple<Int, Int, Int>>()
    private val cachedEpisodes = mutableMapOf<Int, List<SeriesEpisode>>()
    private var searchJob: Job? = null
    private val mutableState = MutableStateFlow(SeriesSubtitlesState(initialSeason))
    val state = mutableState.asStateFlow()

    init { loadSeason(initialSeason) }

    fun loadSeason(season: Int) {
        if (state.value.working) return
        searchJob?.cancel()
        mutableState.value = SeriesSubtitlesState(season, downloadedCount = pendingTranslations())
        searchJob = viewModelScope.launch {
            try {
                val episodes = cachedEpisodes[season] ?: findEpisodes(season)
                cachedEpisodes[season] = episodes
                mutableState.value = state.value.copy(episodes = episodes, loading = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableState.value = state.value.copy(loading = false, message = failure.message ?: "Could not load season")
            }
        }
    }

    private suspend fun findEpisodes(season: Int): List<SeriesEpisode> {
        val numbers = if (tmdbId != null) {
            tmdbApi.tvSeasonDetails(tmdbId, season).episodes.mapNotNull { it.episodeNumber }.distinct().sorted()
        } else if (season == initialSeason && initialEpisodeCount != null) {
            (1..initialEpisodeCount).toList()
        } else {
            error("The episode list is unavailable for this season.")
        }
        return numbers.mapIndexed { index, episode ->
            mutableState.value = state.value.copy(message = "Searching episode ${index + 1} of ${numbers.size}…")
            SeriesEpisode(episode, searchEpisode(season, episode))
        }.also { mutableState.value = state.value.copy(message = null) }
    }

    private suspend fun searchEpisode(season: Int, episode: Int) = coroutineScope {
        val open = async {
            search(
                query = title.takeIf { imdbId == null && tmdbId == null },
                imdbId = imdbId?.removePrefix("tt")?.toIntOrNull(),
                tmdbId = tmdbId, languages = languages, season = season, episode = episode,
            ).getOrDefault(emptyList())
        }
        val subDL = async { repository.searchSubDL(title, imdbId, tmdbId, season, episode, languages.uppercase(), "tv") }
        val screwzira = async { repository.searchScrewzira(title, season, episode, languages, "tv") }
        (open.await() + subDL.await() + screwzira.await()).distinctBy { it.fileName.lowercase() to it.languageCode }
    }

    fun choose(episode: Int, version: SubtitleSearchResult?) {
        val current = state.value
        if (current.working) return
        val selection = if (version == null) current.selected - episode else current.selected + (episode to version)
        mutableState.value = current.copy(selected = selection)
    }

    private fun allAvailable() = state.value.episodes.mapNotNull { episode ->
        val version = state.value.selected[episode.number] ?: episode.versions.firstOrNull()
        version?.let { episode.number to it }
    }.toMap()

    fun selectAll() {
        val all = allAvailable()
        mutableState.value = state.value.copy(selected = if (state.value.selected.size == all.size) emptyMap() else all)
    }

    fun downloadBatch(all: Boolean) {
        val current = state.value
        if (current.working || current.loading) return
        val selection = if (all) allAvailable() else current.selected
        val remaining = selection.filter { (episode, version) ->
            Triple(current.season, episode, version.fileId) !in downloaded
        }
        runBatch(remaining.entries.toList(), "downloaded") { (episode, version) ->
            val file = download(version.fileId, version.languageCode).getOrThrow()
            val base = version.fileName.substringBeforeLast('.').replace(Regex("[/\\\\]"), "_")
            val name = "S${current.season}E${episode}.${base}"
            saveFile(file, name)
            val key = Triple(current.season, episode, version.fileId)
            downloaded[key] = DownloadedEpisode(file, name, version.languageCode)
            if (version.languageCode.equals(targetLanguage, ignoreCase = true)) translated += key
        }
    }

    fun translateBatch() {
        runBatch(downloaded.filterKeys { it !in translated }.entries.toList(), "translated") { (key, item) ->
            val result = translate(item.file, item.language, targetLanguage).first {
                it.status == TranslationStatus.COMPLETE || it.status == TranslationStatus.ERROR
            }
            saveFile(result.translatedFile ?: error(result.errorMessage ?: "Translation failed"), "${item.name}.${targetLanguage}")
            translated += key
        }
    }

    private suspend fun saveFile(file: SubtitleFile, name: String) {
        withContext(Dispatchers.IO) { save(file, "$name.${file.format.name.lowercase()}").getOrThrow() }
    }

    private fun pendingTranslations() = downloaded.keys.count { it !in translated }

    private fun <T> runBatch(items: List<T>, action: String, process: suspend (T) -> Unit) {
        if (state.value.working || state.value.loading) return
        if (items.isEmpty()) {
            mutableState.value = state.value.copy(message = "No remaining files.")
            return
        }
        mutableState.value = state.value.copy(working = true, message = null)
        viewModelScope.launch {
            var successes = 0
            var lastError: String? = null
            items.forEachIndexed { index, item ->
                mutableState.value = state.value.copy(message = "${index + 1} of ${items.size}")
                try {
                    process(item)
                    successes++
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    lastError = failure.message ?: "Unknown error"
                }
            }
            val failures = items.size - successes
            mutableState.value = state.value.copy(
                working = false, downloadedCount = pendingTranslations(),
                message = "$successes of ${items.size} $action" +
                    if (failures > 0) " · $failures failed. $lastError" else "",
            )
        }
    }
}
