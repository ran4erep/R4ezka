package com.example.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.RezkaApplication
import com.example.data.*
import com.example.ui.tv.TvNavDestination
import java.text.Collator
import java.util.Collections
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val FOREGROUND_SYNC_DEBOUNCE_MS = 15_000L

sealed interface CatalogState {
    object Loading : CatalogState
    data class Success(val items: List<RezkaItem>) : CatalogState
    data class Error(val message: String) : CatalogState
}

sealed interface DetailState {
    object Idle : DetailState
    object Loading : DetailState
    data class Success(val detail: RezkaDetail) : DetailState
    data class Error(val message: String) : DetailState
}

sealed interface MirrorAuditUiState {
    object Idle : MirrorAuditUiState
    data class Checking(
        val checkedCount: Int = 0,
        val totalCount: Int = 0,
        val currentMirrorHost: String = "",
        val lastCheckedMirrorHost: String = "",
        val lastCheckedStatus: String = "",
        val lastCheckedSuccess: Boolean? = null
    ) : MirrorAuditUiState
    data class Failed(val message: String) : MirrorAuditUiState
}

data class SeriesProgressCalculation(
    val absoluteEpisodeIndex: Int,
    val watchedEpisodesCount: Int,
    val totalEpisodesCount: Int,
    val totalProgressFraction: Float,
    val isFullyWatched: Boolean = false
)

data class MovieCommentsState(
    val comments: List<CommentItem> = emptyList(),
    val currentPage: Int = 1,
    val totalPages: Int = 1,
    val totalCount: Int = 0,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val numericPostId: String = ""
)

data class ScrollPosition(
    val index: Int = 0,
    val offset: Int = 0,
    val columnCount: Int = 1,
    val totalItems: Int = 0
)

data class TvDetailSavedFocus(
    val focusKey: String,
    val listIndex: Int = -1
)

class RezkaViewModel(application: Application) : AndroidViewModel(application) {
    val repository = (application as RezkaApplication).repository
    val isOnline: StateFlow<Boolean> = NetworkMonitor.isOnline

    // Store for saving scroll positions across screen orientation changes and UI mode switches
    private val scrollPositions = java.util.concurrent.ConcurrentHashMap<String, ScrollPosition>()

    /**
     * Возвращает сохраненную позицию скролла с интеллектуальной геометрической конвертацией
     * между портретным и ландшафтным режимами (сетками с разным количеством колонок).
     */
    fun getScrollPosition(key: String, targetColumns: Int = 1): ScrollPosition {
        val saved = scrollPositions[key] ?: return ScrollPosition(0, 0, targetColumns, 0)
        if (targetColumns <= 0 || saved.columnCount <= 0 || saved.columnCount == targetColumns) {
            return saved
        }
        // Геометрическая конвертация индекса ряда при смене количества колонок:
        // Элемент, который был виден в верхнем ряду, гарантированно попадает в начало нового ряда
        val targetRow = saved.index / targetColumns
        val convertedIndex = (targetRow * targetColumns).coerceAtLeast(0)
        return ScrollPosition(
            index = convertedIndex,
            offset = 0, // Сбрасываем пиксельный оффсет для идеального выравнивания по верхнему краю сетки
            columnCount = targetColumns,
            totalItems = saved.totalItems
        )
    }

    fun saveScrollPosition(key: String, index: Int, offset: Int, columnCount: Int = 1, totalItems: Int = 0) {
        if (key.isEmpty() || index < 0 || offset < 0) return
        val existing = scrollPositions[key]
        if (index == 0 && offset == 0 && totalItems == 0 && existing != null && existing.index > 0) {
            return
        }
        scrollPositions[key] = ScrollPosition(
            index = index,
            offset = offset,
            columnCount = columnCount.coerceAtLeast(1),
            totalItems = totalItems
        )
    }

    fun resetScrollPosition(key: String) {
        scrollPositions.remove(key)
    }

    // Сохранение и синхронизация выбранного раздела (Каталог, Избранное, История, Настройки)
    // Единый источник правды для двусторонней связи мобильного и ТВ интерфейсов
    private val _tvNavDestination = MutableStateFlow(TvNavDestination.CATALOG)
    val tvNavDestination: StateFlow<TvNavDestination> = _tvNavDestination.asStateFlow()

    private var lastNonSettingsDestination: TvNavDestination = TvNavDestination.CATALOG

    fun setTvNavDestination(destination: TvNavDestination) {
        if (destination != TvNavDestination.SETTINGS) {
            lastNonSettingsDestination = destination
        }
        _tvNavDestination.value = destination
    }

    fun openSettings() {
        if (_tvNavDestination.value != TvNavDestination.SETTINGS) {
            lastNonSettingsDestination = _tvNavDestination.value
        }
        _tvNavDestination.value = TvNavDestination.SETTINGS
    }

    fun closeSettings() {
        _tvNavDestination.value = lastNonSettingsDestination
    }

    // Сохранение состояния раскрытых категорий экрана настроек (аккордеонов) при смене ориентации экрана
    var isSettingsMirrorsExpanded by mutableStateOf(false)
    var isSettingsPlaybackExpanded by mutableStateOf(false)
    var isSettingsTvExpanded by mutableStateOf(false)
    var isSettingsSubscriptionsExpanded by mutableStateOf(false)
    var isSettingsOfflineExpanded by mutableStateOf(false)

    // Сохранение последнего выбранного / сфокусированного фильма в ТВ-каталоге для возврата фокуса
    @Volatile
    private var tvCatalogFocusedItemId: String? = null
    @Volatile
    private var tvCatalogFocusedIndex: Int? = null

    fun setTvCatalogFocusedItem(itemId: String?, index: Int?) {
        tvCatalogFocusedItemId = itemId
        tvCatalogFocusedIndex = index
    }

    fun getTvCatalogFocusedItemId(): String? = tvCatalogFocusedItemId
    fun getTvCatalogFocusedIndex(): Int? = tvCatalogFocusedIndex

    fun clearTvCatalogFocusedItem() {
        tvCatalogFocusedItemId = null
        tvCatalogFocusedIndex = null
    }

    // Сохранение последнего выбранного элемента в ТВ-избранном для возврата фокуса
    @Volatile
    private var tvFavoritesFocusedItemId: String? = null
    @Volatile
    private var tvFavoritesFocusedIndex: Int? = null

    fun setTvFavoritesFocusedItem(itemId: String?, index: Int?) {
        tvFavoritesFocusedItemId = itemId
        tvFavoritesFocusedIndex = index
    }

    fun getTvFavoritesFocusedItemId(): String? = tvFavoritesFocusedItemId
    fun getTvFavoritesFocusedIndex(): Int? = tvFavoritesFocusedIndex

    // Сохранение последнего выбранного элемента в ТВ-истории для возврата фокуса
    @Volatile
    private var tvHistoryFocusedItemId: String? = null
    @Volatile
    private var tvHistoryFocusedIndex: Int? = null

    fun setTvHistoryFocusedItem(itemId: String?, index: Int?) {
        tvHistoryFocusedItemId = itemId
        tvHistoryFocusedIndex = index
    }

    fun getTvHistoryFocusedItemId(): String? = tvHistoryFocusedItemId
    fun getTvHistoryFocusedIndex(): Int? = tvHistoryFocusedIndex

    // Сохранение фокуса интерактивных элементов на странице фильма (режиссёры, актёры, подборки "Из серии", списки, франшизы и т.д.)
    private val tvDetailSavedFocusMap = java.util.concurrent.ConcurrentHashMap<String, TvDetailSavedFocus>()

    fun setTvDetailFocusedItem(itemId: String, focusKey: String, listIndex: Int = -1) {
        if (itemId.isNotEmpty() && focusKey.isNotEmpty()) {
            tvDetailSavedFocusMap[itemId] = TvDetailSavedFocus(focusKey, listIndex)
        }
    }

    fun getTvDetailFocusedItem(itemId: String): TvDetailSavedFocus? {
        return if (itemId.isNotEmpty()) tvDetailSavedFocusMap[itemId] else null
    }

    fun clearTvDetailFocusedItem(itemId: String) {
        if (itemId.isNotEmpty()) {
            tvDetailSavedFocusMap.remove(itemId)
        }
    }

    private val _catalogScrollResetEvent = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)
    val catalogScrollResetEvent: SharedFlow<Unit> = _catalogScrollResetEvent.asSharedFlow()

    fun requestCatalogScrollToTop() {
        clearTvCatalogFocusedItem()
        resetScrollPosition("catalog")
        _catalogScrollResetEvent.tryEmit(Unit)
    }

    // Reactive database flows
    val favorites: StateFlow<List<FavoriteEntity>> = repository.favorites
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val watchHistory: StateFlow<List<WatchHistoryEntity>> = repository.watchHistory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val subscriptions: StateFlow<List<SeriesSubscriptionEntity>> = repository.subscriptions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val offlineMedia: StateFlow<List<OfflineMediaEntity>> = repository.offlineMedia
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val totalOfflineSizeBytes: StateFlow<Long> = repository.getTotalOfflineSizeBytes()
        .map { it ?: 0L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    val offlineCount: StateFlow<Int> = repository.getOfflineCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    private val _isCheckingSeriesUpdates = MutableStateFlow(false)
    val isCheckingSeriesUpdates: StateFlow<Boolean> = _isCheckingSeriesUpdates.asStateFlow()

    private val autoWatchedPersistedSet = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun markItemAutoWatchedIfNeeded(itemId: String, entity: WatchHistoryEntity) {
        if (autoWatchedPersistedSet.add(itemId)) {
            viewModelScope.launch(Dispatchers.IO) {
                repository.setHistoryWatched(itemId, true)
                val updated = entity.copy(isFullyWatched = true)
                FirebaseSyncManager.onWatchProgress(updated)
                FirebaseSyncManager.flushWatchProgress()
            }
        }
    }

    val aggregatedWatchHistory: StateFlow<List<AggregatedHistoryItem>> = repository.watchHistory
        .map { list ->
            val now = System.currentTimeMillis()
            val filtered = list.filter {
                !it.id.startsWith("offline_") &&
                !it.itemId.startsWith("offline_") &&
                it.url.isNotBlank() &&
                !it.url.startsWith("file://")
            }
            filtered.groupBy { it.itemId }.map { (itemId, items) ->
                val latest = resolveLatestWatchHistory(items)
                val isSeries = latest.season > 0 || latest.episode.isNotBlank() || items.any { it.season > 0 || it.episode.isNotBlank() }
                val isManualWatched = latest.isFullyWatched

                val totalProgressFraction: Float
                val watchedEpisodesCount: Int
                val totalEpisodesCount: Int
                val isFullyWatched: Boolean
                val currentEpisodeIndex: Int

                if (!isSeries) {
                    val isCompletedToEnd = latest.durationMs > 0L && (
                        latest.progressMs >= latest.durationMs ||
                        (latest.durationMs - latest.progressMs) <= 20_000L ||
                        (latest.progressMs.toDouble() / latest.durationMs.toDouble()) >= 0.98
                    )
                    val isAutoWatched = isAutoWatchedRuleMet(latest.progressMs, latest.durationMs, latest.timestamp, now)
                    isFullyWatched = isManualWatched || isCompletedToEnd || isAutoWatched
                    currentEpisodeIndex = 0

                    if (isFullyWatched) {
                        totalProgressFraction = 1.0f
                        watchedEpisodesCount = 1
                        totalEpisodesCount = 1
                        if (!latest.isFullyWatched) {
                            markItemAutoWatchedIfNeeded(itemId, latest)
                        }
                    } else {
                        val exactFraction = if (latest.durationMs > 0) {
                            (latest.progressMs.toDouble() / latest.durationMs.toDouble()).coerceIn(0.0, 0.99).toFloat()
                        } else 0f
                        totalProgressFraction = exactFraction
                        watchedEpisodesCount = 0
                        totalEpisodesCount = 1
                    }
                } else {
                    val calc = calculateSeriesProgress(latest, items, now)
                    totalProgressFraction = calc.totalProgressFraction
                    watchedEpisodesCount = calc.watchedEpisodesCount
                    totalEpisodesCount = calc.totalEpisodesCount
                    isFullyWatched = calc.isFullyWatched
                    currentEpisodeIndex = calc.absoluteEpisodeIndex
                    if (isFullyWatched && !latest.isFullyWatched) {
                        markItemAutoWatchedIfNeeded(itemId, latest)
                    }
                }

                val rawEpDigit = latest.episode.filter { it.isDigit() }.toIntOrNull() ?: 0
                val safeLatestEpisode = if (rawEpDigit > 2500) "1" else latest.episode

                val bestImageInGroup = items.mapNotNull { it.imageUrl.takeIf { img -> img.isNotBlank() } }.firstOrNull()
                val effectiveImage = when {
                    !bestImageInGroup.isNullOrBlank() -> bestImageInGroup
                    (_detailState.value as? DetailState.Success)?.detail?.let { d -> (d.id == itemId || d.numericPostId == itemId) && d.imageUrl.isNotBlank() } == true -> (_detailState.value as DetailState.Success).detail.imageUrl
                    favorites.value.find { it.id == itemId || it.url == latest.url }?.imageUrl?.isNotBlank() == true -> favorites.value.find { it.id == itemId || it.url == latest.url }!!.imageUrl
                    else -> latest.imageUrl
                }

                AggregatedHistoryItem(
                    itemId = itemId,
                    title = latest.title,
                    imageUrl = effectiveImage,
                    url = latest.url,
                    latestSeason = latest.season,
                    latestEpisode = safeLatestEpisode,
                    latestTranslatorName = latest.translatorName,
                    isSeries = isSeries,
                    totalProgressFraction = totalProgressFraction,
                    watchedEpisodesCount = watchedEpisodesCount,
                    totalEpisodesCount = totalEpisodesCount,
                    latestHistoryId = latest.id,
                    timestamp = latest.timestamp,
                    isFullyWatched = isFullyWatched,
                    currentEpisodeIndex = currentEpisodeIndex
                )
            }.sortedByDescending { it.timestamp }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // UI States
    private val _catalogState = MutableStateFlow<CatalogState>(CatalogState.Loading)
    val catalogState: StateFlow<CatalogState> = _catalogState.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()

    private val _isEndReached = MutableStateFlow(false)
    val isEndReached: StateFlow<Boolean> = _isEndReached.asStateFlow()

    private val _detailState = MutableStateFlow<DetailState>(DetailState.Idle)
    val detailState: StateFlow<DetailState> = _detailState.asStateFlow()

    // True, если видео для текущего тайтла недоступно из-за региональной блокировки
    private val _regionBlocked = MutableStateFlow(false)
    val regionBlocked: StateFlow<Boolean> = _regionBlocked.asStateFlow()

    private var lastLoadedDetailUrl: String = ""

    init {
        // При смене сети/VPN сбрасываем кэш пробника и перепроверяем регион для текущего тайтла:
        // если пользователь включил VPN, плашка должна исчезнуть, а серии — стать активными.
        viewModelScope.launch {
            combine(NetworkMonitor.isOnline, NetworkMonitor.isVpn) { online, vpn -> online to vpn }
                .drop(1)
                .distinctUntilChanged()
                .collect { (online, _) ->
                    if (online) {
                        RezkaService.clearRegionProbeCache()
                        val cur = _detailState.value as? DetailState.Success
                        if (cur != null && cur.detail.isReleased && cur.detail.numericPostId.isNotEmpty()) {
                            refreshRegionBlocked(cur.detail, lastLoadedDetailUrl)
                        }
                    }
                }
        }
    }

    private suspend fun refreshRegionBlocked(detail: RezkaDetail, pageUrl: String) {
        try {
            val defTrans = detail.translators.find { it.isDefault } ?: detail.translators.firstOrNull()
            val probe = RezkaService.probeRegionAvailability(
                itemId = detail.numericPostId,
                type = detail.type,
                translatorId = defTrans?.id.orEmpty(),
                itemUrl = pageUrl
            )
            _regionBlocked.value = probe == RezkaService.RegionProbeResult.REGION_BLOCKED
        } catch (_: Exception) {}
    }

    private val _commentsState = MutableStateFlow(MovieCommentsState())
    val commentsState: StateFlow<MovieCommentsState> = _commentsState.asStateFlow()
    private var commentsJob: Job? = null

    // Default catalog settings
    val defaultCatalogType: StateFlow<RezkaType?> = RezkaService.defaultCatalogType
    val defaultCatalogSection: StateFlow<SectionType> = RezkaService.defaultCatalogSection
    val defaultCatalogGenre: StateFlow<String> = RezkaService.defaultCatalogGenre
    val defaultCatalogCountry: StateFlow<String> = RezkaService.defaultCatalogCountry

    // Current filter selections
    private val _currentType = MutableStateFlow<RezkaType?>(RezkaService.defaultCatalogType.value)
    val currentType: StateFlow<RezkaType?> = _currentType.asStateFlow()

    private val _currentSection = MutableStateFlow(RezkaService.defaultCatalogSection.value)
    val currentSection: StateFlow<SectionType> = _currentSection.asStateFlow()

    private val _currentGenre = MutableStateFlow(RezkaService.defaultCatalogGenre.value)
    val currentGenre: StateFlow<String> = _currentGenre.asStateFlow()

    private val _genresList = MutableStateFlow<List<GenreItem>>(listOf(GenreItem("Без жанра", "")))
    val genresList: StateFlow<List<GenreItem>> = _genresList.asStateFlow()

    private val _currentYear = MutableStateFlow("")
    val currentYear: StateFlow<String> = _currentYear.asStateFlow()

    private val _yearsList = MutableStateFlow<List<YearItem>>(listOf(YearItem("Все года", "")))
    val yearsList: StateFlow<List<YearItem>> = _yearsList.asStateFlow()

    private val _currentCountry = MutableStateFlow(RezkaService.defaultCatalogCountry.value)
    val currentCountry: StateFlow<String> = _currentCountry.asStateFlow()

    private val _countriesList = MutableStateFlow<List<CountryItem>>(CountryFilterList.defaultCountries)
    val countriesList: StateFlow<List<CountryItem>> = _countriesList.asStateFlow()

    private val knownCleanCountryQueries = Collections.synchronizedSet(
        CountryFilterList.defaultCountries.map { CountryFlags.cleanCountryName(it.query) }.filter { it.isNotEmpty() }.toMutableSet()
    )

    // Активный фильтр по категории для результатов поиска (null = все категории, либо конкретный RezkaType)
    private val _searchCategoryFilter = MutableStateFlow<RezkaType?>(null)
    val searchCategoryFilter: StateFlow<RezkaType?> = _searchCategoryFilter.asStateFlow()

    private val _searchSectionFilter = MutableStateFlow(SectionType.LATEST)
    val searchSectionFilter: StateFlow<SectionType> = _searchSectionFilter.asStateFlow()

    private val _searchGenreFilter = MutableStateFlow("")
    val searchGenreFilter: StateFlow<String> = _searchGenreFilter.asStateFlow()

    private val _searchYearFilter = MutableStateFlow("")
    val searchYearFilter: StateFlow<String> = _searchYearFilter.asStateFlow()

    private val _searchCountryFilter = MutableStateFlow("")
    val searchCountryFilter: StateFlow<String> = _searchCountryFilter.asStateFlow()

    // Кэш сырых результатов поиска для мгновенной локальной фильтрации O(N) без лишних сетевых вызовов
    private var rawSearchResults = listOf<RezkaItem>()

    private var countryPrefetchJob: Job? = null

    /**
     * Сброс независимых фильтров поиска к исходным значениям
     */
    fun resetSearchFilters() {
        _searchCategoryFilter.value = null
        _searchSectionFilter.value = SectionType.LATEST
        _searchGenreFilter.value = ""
        _searchYearFilter.value = ""
        _searchCountryFilter.value = ""
    }

    fun setCountry(countryQuery: String) {
        if (_currentCountry.value != countryQuery) {
            _currentCountry.value = countryQuery
            requestCatalogScrollToTop()
            if (countryQuery.isNotEmpty()) {
                // Страна выбрана заново: сбрасываем флаг «конец каталога»,
                // иначе докачка сразу выходит и остаются только карточки первой страницы
                // (в которых нужной страны может не оказаться).
                _isEndReached.value = false
                prefetchForCountryFilter(countryQuery)
            }
        }
    }

    /**
     * Высокопроизводительное применение текущих поисковых фильтров (тип, год, страна, жанр, раздел)
     * к закэшированным результатам поиска в памяти с нулевой задержкой.
     */
    fun applySearchFilters() {
        if (searchQuery.isBlank()) return
        val raw = rawSearchResults
        if (raw.isEmpty()) {
            _catalogState.value = CatalogState.Success(emptyList())
            return
        }

        val typeFilter = _searchCategoryFilter.value
        val yearFilter = _searchYearFilter.value
        val countryFilter = _searchCountryFilter.value
        val genreSlugFilter = _searchGenreFilter.value
        val genreNameFilter = _genresList.value.find { it.slug == genreSlugFilter }?.name ?: ""
        val sectionFilter = _searchSectionFilter.value

        var filtered = raw.filter { item ->
            // 1. Фильтр по категории (фильмы, сериалы, аниме, мультики)
            if (typeFilter != null && !item.matchesType(typeFilter)) return@filter false

            // 2. Фильтр по году
            if (yearFilter.isNotEmpty() && !item.matchesYear(yearFilter)) return@filter false

            // 3. Фильтр по стране
            if (countryFilter.isNotEmpty() && !item.matchesCountry(countryFilter)) return@filter false

            // 4. Фильтр по жанру
            if (genreSlugFilter.isNotEmpty() && !item.matchesGenre(genreSlugFilter, genreNameFilter)) return@filter false

            true
        }

        // 5. Раздел (сортировка по популярности / дате)
        filtered = when (sectionFilter) {
            SectionType.POPULAR -> filtered.sortedByDescending { it.rating.filter { c -> c.isDigit() || c == '.' }.toDoubleOrNull() ?: 0.0 }
            SectionType.LATEST -> filtered.sortedWith(MovieDateParser.MovieDateComparator)
            else -> filtered
        }

        _catalogState.value = CatalogState.Success(filtered)
    }

    fun selectCategoryFilter(type: RezkaType?) {
        if (searchQuery.isNotBlank()) {
            _searchCategoryFilter.value = type
            requestCatalogScrollToTop()
            applySearchFilters()
        } else {
            val oldType = _currentType.value
            if (oldType == type) return

            // Сохраняем активные фильтры года, страны и жанра без непреднамеренного сброса
            val currentYearVal = _currentYear.value
            val currentCountryVal = _currentCountry.value
            val resolvedGenre = RezkaService.validateOrResolveGenre(type, _currentGenre.value)

            _currentType.value = type
            _currentGenre.value = resolvedGenre
            _currentYear.value = currentYearVal
            _currentCountry.value = currentCountryVal

            val cachedGenres = RezkaService.getGenresForCategory(type)
            if (cachedGenres.isNotEmpty()) {
                _genresList.value = cachedGenres
            }
            val cachedYears = RezkaService.getYearsForCategory(type)
            if (cachedYears.isNotEmpty()) {
                _yearsList.value = cachedYears
            }

            requestCatalogScrollToTop()
            loadCatalog(
                type = type,
                section = _currentSection.value,
                genre = resolvedGenre,
                year = currentYearVal,
                forceRefresh = true
            )
        }
    }

    fun selectSectionFilter(section: SectionType) {
        if (searchQuery.isNotBlank()) {
            _searchSectionFilter.value = section
            requestCatalogScrollToTop()
            applySearchFilters()
        } else {
            _currentSection.value = section
            requestCatalogScrollToTop()
            loadCatalog(section = section, forceRefresh = true)
        }
    }

    fun selectGenreFilter(genreSlug: String) {
        if (searchQuery.isNotBlank()) {
            _searchGenreFilter.value = genreSlug
            requestCatalogScrollToTop()
            applySearchFilters()
        } else {
            _currentGenre.value = genreSlug
            requestCatalogScrollToTop()
            loadCatalog(genre = genreSlug, forceRefresh = true)
        }
    }

    fun selectYearFilter(year: String) {
        if (searchQuery.isNotBlank()) {
            _searchYearFilter.value = year
            requestCatalogScrollToTop()
            applySearchFilters()
        } else {
            _currentYear.value = year
            requestCatalogScrollToTop()
            loadCatalog(year = year, forceRefresh = true)
        }
    }

    fun selectCountryFilter(countryQuery: String) {
        if (searchQuery.isNotBlank()) {
            _searchCountryFilter.value = countryQuery
            requestCatalogScrollToTop()
            applySearchFilters()
        } else {
            setCountry(countryQuery)
        }
    }

    fun prefetchForCountryFilter(countryQuery: String = _currentCountry.value) {
        if (countryQuery.isBlank() || _isEndReached.value) return
        // Защита от повторного запуска, пока предыдущий поиск ещё идёт
        if (countryPrefetchJob?.isActive == true) return
        paginationJob?.cancel()
        countryPrefetchJob?.cancel()
        countryPrefetchJob = viewModelScope.launch(Dispatchers.IO) {
            // Дожидаемся завершения первичной загрузки первой страницы (loadCatalog).
            // Иначе её последующий loadedMap.clear() сотрёт уже найденные на следующих
            // страницах фильмы, и поиск «обрубится» на паре карточек.
            val firstLoad = catalogJob
            if (firstLoad != null && firstLoad.isActive) {
                try {
                    firstLoad.join()
                } catch (_: kotlinx.coroutines.CancellationException) {
                    return@launch
                }
            }
            // Пока ждали, нас могли отменить/заменить — проверяем активность
            if (!isActive) return@launch

            _isLoadingMore.value = true
            try {
                // Ищем страну в текущем разделе/категории. Докачка идёт по страницам,
                // пока не найдётся хотя бы одно совпадение (дальше карточки добираются
                // постепенно при прокрутке каталога).
                val found = scanCountryPages(countryQuery, _currentSection.value)

                // Докачка не нашла ни одного фильма — помечаем конец каталога,
                // чтобы UI не уходил в бесконечную загрузку.
                if (!found) {
                    _isEndReached.value = true
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            } finally {
                _catalogState.value = CatalogState.Success(loadedMap.values.toList())
                _isLoadingMore.value = false
            }
        }
    }

    /**
     * Докачивает страницы каталога (по две параллельно) в поисках фильмов нужной страны.
     * Возвращает true, если хотя бы одно совпадение найдено.
     */
    private suspend fun scanCountryPages(countryQuery: String, section: SectionType): Boolean {
        // Сколько совпадений уже есть до этого прохода
        val before = loadedMap.values.count { it.matchesCountry(countryQuery) }
        var matching = before

        var processedBatches = 0
        // Ищем по страницам текущей категории НОВОЕ совпадение (первое при выборе страны,
        // следующее — при прокрутке). Жёсткий лимит страниц защищает от вечного сканирования.
        while (matching <= before && !_isEndReached.value && processedBatches < 60) {
            val page1 = currentCatalogPage + 1
            val page2 = currentCatalogPage + 2

            // Параллельная загрузка двух страниц
            val pair = coroutineScope {
                val d1 = async { RezkaService.getCatalog(_currentType.value, section, _currentGenre.value, _currentYear.value, page1) }
                val d2 = async { RezkaService.getCatalog(_currentType.value, section, _currentGenre.value, _currentYear.value, page2) }
                (try { d1.await() } catch (_: Exception) { emptyList() }) to
                    (try { d2.await() } catch (_: Exception) { emptyList() })
            }
            val items1 = pair.first
            val items2 = pair.second

            // Обработка страницы 1
            if (items1.isNotEmpty()) {
                val newUnique1 = items1.filterNot { loadedMap.containsKey(it.id) }
                if (newUnique1.isNotEmpty()) {
                    val added1 = newUnique1.count { it.matchesCountry(countryQuery) }
                    matching += added1
                    newUnique1.forEach { loadedMap[it.id] = it }
                    currentCatalogPage = page1

                    val dynamicCountries1 = mutableSetOf<String>()
                    for (item in newUnique1) {
                        dynamicCountries1.addAll(CountryFlags.extractCountries(item.subtitle))
                    }
                    if (dynamicCountries1.isNotEmpty()) {
                        updateDynamicCountries(dynamicCountries1)
                    }
                }
            }

            // Обработка страницы 2
            if (items2.isNotEmpty()) {
                val newUnique2 = items2.filterNot { loadedMap.containsKey(it.id) }
                if (newUnique2.isNotEmpty()) {
                    val added2 = newUnique2.count { it.matchesCountry(countryQuery) }
                    matching += added2
                    newUnique2.forEach { loadedMap[it.id] = it }
                    currentCatalogPage = page2

                    val dynamicCountries2 = mutableSetOf<String>()
                    for (item in newUnique2) {
                        dynamicCountries2.addAll(CountryFlags.extractCountries(item.subtitle))
                    }
                    if (dynamicCountries2.isNotEmpty()) {
                        updateDynamicCountries(dynamicCountries2)
                    }
                }
            }

            // Конец каталога — ТОЛЬКО когда обе страницы реально пустые.
            // Неполные страницы (< 32 элементов) концом НЕ считаем: в них
            // всё ещё могут попадаться фильмы нужной страны.
            if (items1.isEmpty() && items2.isEmpty()) {
                _isEndReached.value = true
            }

            if (matching > before) {
                // Обновляем состояние UI, как только найдены фильмы нужной страны
                _catalogState.value = CatalogState.Success(loadedMap.values.toList())
            }

            processedBatches++

            if (matching > before || (items1.isEmpty() && items2.isEmpty())) break
            delay(220)
        }

        return matching > before
    }

    fun updateDynamicCountries(parsedCountries: Set<String>) {
        if (parsedCountries.isEmpty()) return
        // Быстрая проверка: если все страны уже известны, мгновенный выход без каких-либо аллокаций
        var hasNew = false
        for (country in parsedCountries) {
            val q = country.trim()
            val clean = CountryFlags.cleanCountryName(q)
            if (clean.isNotEmpty() && !knownCleanCountryQueries.contains(clean)) {
                hasNew = true
                break
            }
        }
        if (!hasNew) return

        val currentList = _countriesList.value
        val newItems = ArrayList<CountryItem>()
        for (country in parsedCountries) {
            val q = country.trim()
            val clean = CountryFlags.cleanCountryName(q)
            if (clean.isNotEmpty() && knownCleanCountryQueries.add(clean)) {
                val flag = CountryFlags.getFlag(q, fallbackToDefault = false)
                if (flag.isNotEmpty()) {
                    val capitalized = q.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
                    newItems.add(CountryItem("$flag $capitalized", capitalized))
                }
            }
        }
        if (newItems.isNotEmpty()) {
            val ruLocale = Locale.forLanguageTag("ru")
            val collator = Collator.getInstance(ruLocale).apply {
                strength = Collator.PRIMARY
            }
            val rest = (currentList.drop(1) + newItems)
                .distinctBy { CountryFlags.cleanCountryName(it.query) }
                .sortedWith { a, b ->
                    collator.compare(
                        CountryFlags.stripFlags(a.name).trim(),
                        CountryFlags.stripFlags(b.name).trim()
                    )
                }
            _countriesList.value = listOf(currentList.first()) + rest
        }
    }


    private val _collectionsState = MutableStateFlow<CollectionsState>(CollectionsState.Loading)
    val collectionsState: StateFlow<CollectionsState> = _collectionsState.asStateFlow()

    private var allCollections = listOf<CollectionItem>()

    // Search History persistence (последние 5 запросов поиска)
    private val searchHistoryPrefs by lazy {
        getApplication<Application>().getSharedPreferences("rezka_search_history_prefs", Context.MODE_PRIVATE)
    }
    private val _searchHistory = MutableStateFlow<List<String>>(emptyList())
    val searchHistory: StateFlow<List<String>> = _searchHistory.asStateFlow()

    // Deep Link & Share URL navigation state
    private val _pendingDeepLink = MutableStateFlow<ParsedRezkaLink?>(null)
    val pendingDeepLink: StateFlow<ParsedRezkaLink?> = _pendingDeepLink.asStateFlow()

    private val _isPlayerActive = MutableStateFlow(false)
    val isPlayerActive: StateFlow<Boolean> = _isPlayerActive.asStateFlow()

    private val _installedPlayers = MutableStateFlow<List<ExternalPlayerApp>>(
        ExternalPlayerManager.getCachedPlayers() ?: emptyList()
    )
    val installedPlayers: StateFlow<List<ExternalPlayerApp>> = _installedPlayers.asStateFlow()

    fun setPlayerActive(active: Boolean) {
        _isPlayerActive.value = active
    }

    fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val parsed = RezkaService.parseIntent(intent)
        if (parsed != null) {
            _pendingDeepLink.value = parsed
        }
    }

    fun consumePendingDeepLink() {
        _pendingDeepLink.value = null
    }

    var currentCatalogPage = 1
        private set
    var searchQuery = ""
        private set

    // Loaded states with O(1) lookup and insertion-order preservation (zero duplicate keys)
    private val loadedMap = LinkedHashMap<String, RezkaItem>()
    private var catalogJob: Job? = null
    private var paginationJob: Job? = null
    private var searchJob: Job? = null

    private val _mirrorAuditState = MutableStateFlow<MirrorAuditUiState>(MirrorAuditUiState.Idle)
    val mirrorAuditState: StateFlow<MirrorAuditUiState> = _mirrorAuditState.asStateFlow()

    private var auditJob: Job? = null
    private var isFirstLaunchAuditSession = false

    init {
        RezkaService.clearCache()
        loadSearchHistory()
        loadInstalledPlayers()
        // Привязываем провайдер и коллбэк синхронизации истории поиска с Firebase
        FirebaseSyncManager.searchHistoryProvider = {
            _searchHistory.value
        }
        FirebaseSyncManager.onSearchHistorySynced = { syncedList ->
            _searchHistory.value = syncedList
            searchHistoryPrefs.edit().putString("recent_queries", syncedList.joinToString("\u0000")).apply()
        }

        viewModelScope.launch {
            NetworkMonitor.isOnline.collect { online ->
                if (!online) {
                    loadOfflineCatalog()
                }
            }
        }

        if (!NetworkMonitor.isOnline.value) {
            loadOfflineCatalog()
        } else if (!RezkaService.isFirstLaunchAuditDone()) {
            startMirrorAudit(isFirstLaunch = true)
        } else {
            // Load default catalog on startup
            val defType = RezkaService.defaultCatalogType.value
            val defSection = RezkaService.defaultCatalogSection.value
            val defGenre = RezkaService.defaultCatalogGenre.value
            val defCountry = RezkaService.defaultCatalogCountry.value
            _currentCountry.value = defCountry
            _currentGenre.value = defGenre
            loadCatalog(defType, defSection, defGenre, forceRefresh = true)
            if (defCountry.isNotEmpty()) {
                _isEndReached.value = false
                prefetchForCountryFilter(defCountry)
            }
        }
    }

    private fun loadSearchHistory() {
        val raw = searchHistoryPrefs.getString("recent_queries", "") ?: ""
        if (raw.isNotBlank()) {
            _searchHistory.value = raw.split("\u0000").filter { it.isNotBlank() }.take(15)
        }
    }

    // Запоминаем последний зафиксированный запрос, чтобы ровно ОДНО действие (Enter, скролл или выбор фильма)
    // добавило его в историю поиска без повторных аллокаций и лишних сетевых вызовов.
    private var lastCommittedQuery: String = ""

    fun addSearchQueryToHistory(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        val current = _searchHistory.value.toMutableList()
        // Удаляем только точные совпадения, чтобы похожие запросы (например, "Веном" и "Веном 2") не перезаписывали друг друга
        current.removeAll { it.equals(trimmed, ignoreCase = true) }
        current.add(0, trimmed)
        val updated = current.take(15)
        _searchHistory.value = updated
        searchHistoryPrefs.edit().putString("recent_queries", updated.joinToString("\u0000")).apply()
        FirebaseSyncManager.onSearchHistoryUpdated(updated)
    }

    /**
     * Фиксирует поисковый запрос в историю ровно один раз при наступлении одного из событий:
     * - Нажатие ввода на клавиатуре (Enter / Search)
     * - Скрытие клавиатуры (кнопка Back / жесты)
     * - Начало скролла выдачи
     * - Выбор фильма из результатов
     */
    fun commitSearchQuery(query: String = searchQuery) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        if (trimmed.equals(lastCommittedQuery, ignoreCase = true)) return
        lastCommittedQuery = trimmed
        addSearchQueryToHistory(trimmed)
    }

    fun removeSearchQueryFromHistory(query: String) {
        val current = _searchHistory.value.toMutableList()
        current.removeAll { it.equals(query, ignoreCase = true) }
        _searchHistory.value = current
        searchHistoryPrefs.edit().putString("recent_queries", current.joinToString("\u0000")).apply()
        FirebaseSyncManager.onSearchHistoryUpdated(current)
    }

    fun clearSearchHistory() {
        _searchHistory.value = emptyList()
        lastCommittedQuery = ""
        searchHistoryPrefs.edit().remove("recent_queries").apply()
        FirebaseSyncManager.onSearchHistoryCleared()
    }

    /**
     * Сброс всех фильтров каталога к значениям по умолчанию
     */
    fun resetCatalogFilters() {
        if (searchQuery.isNotBlank()) {
            resetSearchFilters()
            applySearchFilters()
        } else {
            val defGenre = RezkaService.defaultCatalogGenre.value
            val defCountry = RezkaService.defaultCatalogCountry.value
            _currentCountry.value = defCountry
            _currentGenre.value = defGenre
            _currentYear.value = ""
            loadCatalog(
                type = RezkaService.defaultCatalogType.value,
                section = RezkaService.defaultCatalogSection.value,
                genre = defGenre,
                year = "",
                forceRefresh = true
            )
            if (defCountry.isNotEmpty()) {
                _isEndReached.value = false
                prefetchForCountryFilter(defCountry)
            }
        }
    }

    /**
     * Loads catalog items for the specified type, section, genre, year and resets pagination
     */
    fun loadCatalog(
        type: RezkaType? = _currentType.value,
        section: SectionType = _currentSection.value,
        genre: String = _currentGenre.value,
        year: String = _currentYear.value,
        forceRefresh: Boolean = false
    ) {
        paginationJob?.cancel()
        catalogJob?.cancel()
        searchJob?.cancel()

        if (type == RezkaType.COLLECTIONS) {
            _currentType.value = RezkaType.COLLECTIONS
            searchQuery = ""
            currentCatalogPage = 1
            loadCollections(forceRefresh = forceRefresh)
            return
        }

        // При смене категории сохраняем год и страну, а жанр адаптируем под новую категорию
        val actualGenre = if (type != _currentType.value) {
            RezkaService.validateOrResolveGenre(type, genre)
        } else {
            genre
        }
        val actualYear = year
        val actualCountry = _currentCountry.value

        val isFilterChanged = type != _currentType.value || section != _currentSection.value || actualGenre != _currentGenre.value || actualYear != _currentYear.value
        if (forceRefresh || isFilterChanged) {
            requestCatalogScrollToTop()
        }

        _currentType.value = type
        _currentSection.value = section
        _currentGenre.value = actualGenre
        _currentYear.value = actualYear
        _currentCountry.value = actualCountry
        searchQuery = ""
        currentCatalogPage = 1
        _isEndReached.value = false
        _isLoadingMore.value = false

        // Update genres and years list immediately from service cache if available for this category
        val cachedGenres = RezkaService.getGenresForCategory(type)
        if (cachedGenres.isNotEmpty()) {
            _genresList.value = cachedGenres
        }
        val cachedYears = RezkaService.getYearsForCategory(type)
        if (cachedYears.isNotEmpty()) {
            _yearsList.value = cachedYears
        }

        if (!NetworkMonitor.isOnline.value) {
            loadOfflineCatalog()
            return
        }

        if (forceRefresh || loadedMap.isEmpty()) {
            loadedMap.clear()
            _catalogState.value = CatalogState.Loading
        }

        catalogJob = viewModelScope.launch {
            try {
                val items = RezkaService.getCatalog(type, section, actualGenre, actualYear, 1)
                loadedMap.clear()
                items.forEach { loadedMap[it.id] = it }
                _isEndReached.value = items.size < 32
                _catalogState.value = CatalogState.Success(loadedMap.values.toList())

                // Update dynamic genres and years list after parsing page HTML
                val dynamicGenres = RezkaService.getGenresForCategory(type)
                if (dynamicGenres.isNotEmpty()) {
                    _genresList.value = dynamicGenres
                }
                val dynamicYears = RezkaService.getYearsForCategory(type)
                if (dynamicYears.isNotEmpty()) {
                    _yearsList.value = dynamicYears
                }

                // Dynamically extract countries from parsed catalog cards
                val dynamicCountries = mutableSetOf<String>()
                for (item in items) {
                    dynamicCountries.addAll(CountryFlags.extractCountries(item.subtitle))
                }
                if (dynamicCountries.isNotEmpty()) {
                    updateDynamicCountries(dynamicCountries)
                }

                if (_currentCountry.value.isNotEmpty()) {
                    _isEndReached.value = false
                    prefetchForCountryFilter(_currentCountry.value)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                NetworkMonitor.handleNetworkException(e)
                if (!NetworkMonitor.isOnline.value) {
                    loadOfflineCatalog()
                } else {
                    _catalogState.value = CatalogState.Error(e.message ?: "Неизвестная ошибка")
                }
            }
        }
    }

    /**
     * Загружает локальный оффлайн каталог из сохраненных файлов с поддержкой фильтров и поиска
     */
    fun loadOfflineCatalog(forceRefresh: Boolean = false) {
        paginationJob?.cancel()
        catalogJob?.cancel()
        searchJob?.cancel()
        _isEndReached.value = true
        _isLoadingMore.value = false

        if (forceRefresh || _catalogState.value !is CatalogState.Success) {
            _catalogState.value = CatalogState.Loading
        }

        catalogJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val allEntities = repository.getAllOfflineMediaList()
                val query = searchQuery.trim()

                if (allEntities.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        _catalogState.value = CatalogState.Success(emptyList())
                    }
                    return@launch
                }

                // Фильтрация по категории, поиску, жанру, году, стране
                val filteredByCategory = allEntities.filter { entity ->
                    // 1. Категория
                    val matchType = when (_currentType.value) {
                        RezkaType.MOVIE -> entity.type.equals("MOVIE", ignoreCase = true) || entity.type.contains("Фильм", ignoreCase = true)
                        RezkaType.SERIES -> entity.type.equals("SERIES", ignoreCase = true) || entity.type.contains("Сериал", ignoreCase = true)
                        RezkaType.ANIME -> entity.type.equals("ANIME", ignoreCase = true) || entity.type.contains("Аниме", ignoreCase = true)
                        RezkaType.CARTOON -> entity.type.equals("CARTOON", ignoreCase = true) || entity.type.contains("Мульт", ignoreCase = true)
                        RezkaType.COLLECTIONS, null -> true
                    }
                    if (!matchType) return@filter false

                    // 2. Поиск
                    if (query.isNotEmpty()) {
                        val matchSearch = entity.title.contains(query, ignoreCase = true) ||
                                entity.description.contains(query, ignoreCase = true) ||
                                entity.translatorName.contains(query, ignoreCase = true) ||
                                entity.genres.contains(query, ignoreCase = true)
                        if (!matchSearch) return@filter false
                    }

                    // 3. Жанр
                    if (_currentGenre.value.isNotEmpty()) {
                        if (!entity.genres.contains(_currentGenre.value, ignoreCase = true)) return@filter false
                    }

                    // 4. Год
                    if (_currentYear.value.isNotEmpty()) {
                        if (entity.year != _currentYear.value) return@filter false
                    }

                    // 5. Страна
                    if (_currentCountry.value.isNotEmpty()) {
                        if (!entity.country.contains(_currentCountry.value, ignoreCase = true)) return@filter false
                    }

                    true
                }

                // Фолбэк: если категория отфильтровала все элементы, но оффлайн записи существуют и пользователь не вводил специфичный поиск/фильтр,
                // отображаем все оффлайн элементы, чтобы оффлайн библиотека не выглядела пустой.
                val finalEntities = if (filteredByCategory.isEmpty() && query.isEmpty() && _currentGenre.value.isEmpty() && _currentYear.value.isEmpty() && _currentCountry.value.isEmpty()) {
                    allEntities
                } else {
                    filteredByCategory
                }

                // Группировка по itemId (для сериалов с несколькими сериями)
                val grouped = finalEntities.groupBy { if (it.itemId.isNotBlank()) it.itemId else it.id }
                val items = grouped.map { (itemId, list) ->
                    val first = list.first()
                    val isSeries = first.type.equals("SERIES", ignoreCase = true) || list.size > 1 || first.season > 0
                    val count = list.size
                    val totalSize = list.sumOf { entity ->
                        if (entity.fileSizeBytes > 0) entity.fileSizeBytes
                        else {
                            val f = java.io.File(entity.videoPath)
                            if (f.exists()) f.length() else 0L
                        }
                    }
                    val sizeFormatted = DownloadHelper.formatFileSize(totalSize)
                    val sub = if (isSeries) {
                        "Скачано: $count сер. • $sizeFormatted"
                    } else {
                        listOfNotNull(
                            first.year.ifEmpty { null },
                            first.quality.ifEmpty { null },
                            sizeFormatted
                        ).joinToString(" • ")
                    }

                    val imageUri = if (first.localPosterPath.isNotEmpty() && java.io.File(first.localPosterPath).exists()) {
                        "file://${first.localPosterPath}"
                    } else {
                        first.imageUrl
                    }

                    val rezkaType = try {
                        RezkaType.valueOf(first.type.uppercase())
                    } catch (_: Exception) {
                        if (isSeries) RezkaType.SERIES else RezkaType.MOVIE
                    }

                    RezkaItem(
                        id = itemId,
                        title = first.title,
                        subtitle = sub,
                        imageUrl = imageUri,
                        rating = "Оффлайн",
                        url = "",
                        type = rezkaType
                    )
                }

                // Обновляем фильтры (жанры, года, страны) на основе сохраненных элементов
                val offlineGenres = allEntities.flatMap { it.genres.split(",") }
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .map { GenreItem(it, it) }
                _genresList.value = listOf(GenreItem("Все жанры", "")) + offlineGenres

                val offlineYears = allEntities.map { it.year }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .sortedDescending()
                    .map { YearItem(it, it) }
                _yearsList.value = listOf(YearItem("Все года", "")) + offlineYears

                val offlineCountries = allEntities.map { it.country }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .map { CountryItem(it, it) }
                _countriesList.value = listOf(CountryItem("Все страны", "")) + offlineCountries

                withContext(Dispatchers.Main) {
                    _catalogState.value = CatalogState.Success(items)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    _catalogState.value = CatalogState.Success(emptyList())
                }
            }
        }
    }

    /**
     * Загрузка подборок без пагинации (все страницы объединяются в единый список)
     */
    fun loadCollections(forceRefresh: Boolean = false) {
        paginationJob?.cancel()
        catalogJob?.cancel()
        searchJob?.cancel()
        _isEndReached.value = true
        _isLoadingMore.value = false

        if (!forceRefresh && allCollections.isNotEmpty()) {
            filterCollections(searchQuery)
            return
        }

        _collectionsState.value = CollectionsState.Loading
        catalogJob = viewModelScope.launch {
            try {
                // Быстрая мгновенная отдача первой страницы
                val firstPage = RezkaService.fetchCollectionsPage(1)
                allCollections = firstPage.items
                filterCollections(searchQuery)

                // Фоновая параллельная догрузка остальных страниц (без пагинации в UI)
                if (firstPage.totalPages > 1) {
                    val fullList = RezkaService.getCollections(fetchAll = true)
                    allCollections = fullList
                    filterCollections(searchQuery)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _collectionsState.value = CollectionsState.Error(e.message ?: "Ошибка загрузки подборок")
            }
        }
    }

    private fun filterCollections(query: String) {
        val q = query.trim()
        val filtered = if (q.isEmpty()) {
            allCollections
        } else {
            allCollections.filter { it.title.contains(q, ignoreCase = true) }
        }
        _collectionsState.value = CollectionsState.Success(filtered)
    }

    /**
     * Loads next page smoothly without UI flickering or CPU bottlenecks
     */
    fun loadNextPage() {
        if (_currentType.value == RezkaType.COLLECTIONS || _isLoadingMore.value || _isEndReached.value || searchQuery.isNotBlank() || _catalogState.value is CatalogState.Loading) {
            return
        }

        val country = _currentCountry.value
        if (country.isNotEmpty()) {
            if (countryPrefetchJob?.isActive == true) return
            prefetchForCountryFilter(country)
            return
        }

        val nextPage = currentCatalogPage + 1
        _isLoadingMore.value = true

        paginationJob?.cancel()
        paginationJob = viewModelScope.launch {
            try {
                val items = RezkaService.getCatalog(_currentType.value, _currentSection.value, _currentGenre.value, _currentYear.value, nextPage)
                val newUniqueItems = items.filterNot { loadedMap.containsKey(it.id) }
                if (newUniqueItems.isEmpty() || items.size < 32) {
                    _isEndReached.value = true
                }
                if (newUniqueItems.isNotEmpty()) {
                    val dynamicCountries = mutableSetOf<String>()
                    for (item in newUniqueItems) {
                        dynamicCountries.addAll(CountryFlags.extractCountries(item.subtitle))
                    }
                    if (dynamicCountries.isNotEmpty()) {
                        updateDynamicCountries(dynamicCountries)
                    }

                    newUniqueItems.forEach { loadedMap[it.id] = it }
                    currentCatalogPage = nextPage
                    _catalogState.value = CatalogState.Success(loadedMap.values.toList())
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _isEndReached.value = true
            } finally {
                _isLoadingMore.value = false
            }
        }
    }

    /**
     * Triggers search query with debounce
     */
    fun onSearchQueryChanged(query: String) {
        if (searchQuery != query) {
            requestCatalogScrollToTop()
        }
        searchQuery = query
        searchJob?.cancel()
        paginationJob?.cancel()
        _isLoadingMore.value = false

        if (_currentType.value == RezkaType.COLLECTIONS) {
            filterCollections(query)
            return
        }

        if (!NetworkMonitor.isOnline.value) {
            loadOfflineCatalog()
            return
        }

        if (query.isBlank()) {
            lastCommittedQuery = ""
            rawSearchResults = emptyList()
            resetSearchFilters() // Полностью сбрасываем фильтры поиска при возврате в каталог!
            loadCatalog(_currentType.value, forceRefresh = true)
            return
        }

        // Если начали новый поиск из пустого состояния, гарантируем чистые фильтры поиска
        if (searchQuery.isBlank() && query.isNotBlank()) {
            resetSearchFilters()
        }

        searchJob = viewModelScope.launch {
            delay(400) // Debounce for 400ms to reduce CPU load and network requests
            _catalogState.value = CatalogState.Loading
            try {
                val results = RezkaService.search(query)
                    .distinctBy { it.id }
                    .sortedWith(MovieDateParser.MovieDateComparator)
                rawSearchResults = results
                _isEndReached.value = true

                val dynamicCountries = mutableSetOf<String>()
                for (item in results) {
                    dynamicCountries.addAll(CountryFlags.extractCountries(item.subtitle))
                }
                if (dynamicCountries.isNotEmpty()) {
                    updateDynamicCountries(dynamicCountries)
                }

                applySearchFilters()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                NetworkMonitor.handleNetworkException(e)
                if (!NetworkMonitor.isOnline.value) {
                    loadOfflineCatalog()
                } else {
                    _catalogState.value = CatalogState.Error(e.message ?: "Ошибка поиска")
                }
            }
        }
    }

    fun hasOfflineMedia(itemId: String): Boolean {
        if (itemId.isBlank()) return false
        val cleanNum = itemId.filter { it.isDigit() }
        val list = offlineMedia.value
        return list.any {
            it.itemId == itemId || (cleanNum.isNotEmpty() && (it.itemId == cleanNum || it.itemId.startsWith("$cleanNum-") || it.itemId.filter { c -> c.isDigit() } == cleanNum))
        }
    }

    // Кэш страниц комментариев для текущего фильма (O(1) доступ в памяти без лишних запросов и нагрузки на CPU)
    private val commentsPageCache = HashMap<Int, CommentsResult>()

    // Идентификатор фильма, который сейчас выбран и выполняет подпрыгивание с предзагрузкой
    private val _loadingMovieId = MutableStateFlow<String?>(null)
    val loadingMovieId: StateFlow<String?> = _loadingMovieId.asStateFlow()

    /**
     * Предзагрузка информации о фильме с визуальным подпрыгиванием карточки.
     * Загружает данные заранее, исключая пустые экраны при открытии.
     */
    fun selectMovieWithPreload(
        item: RezkaItem,
        onReadyToNavigate: () -> Unit
    ) {
        if (_loadingMovieId.value != null) return // Защита от дребезга кликов

        _loadingMovieId.value = item.id
        commitSearchQuery()

        // Проактивный прогрев кеша постера через Coil в фоне для мгновенной отрисовки без мерцаний
        try {
            val app = getApplication<Application>()
            if (item.imageUrl.isNotBlank()) {
                val imageRequest = coil.request.ImageRequest.Builder(app)
                    .data(item.imageUrl)
                    .memoryCachePolicy(coil.request.CachePolicy.ENABLED)
                    .diskCachePolicy(coil.request.CachePolicy.ENABLED)
                    .build()
                coil.Coil.imageLoader(app).enqueue(imageRequest)
            }
        } catch (_: Exception) {}

        viewModelScope.launch {
            val startTime = System.currentTimeMillis()
            try {
                val current = _detailState.value
                val isAlreadyLoaded = current is DetailState.Success && current.detail.id == item.id
                if (!isAlreadyLoaded) {
                    _detailState.value = DetailState.Loading
                    _commentsState.value = MovieCommentsState(isLoading = true)
                    commentsPageCache.clear()
                    withTimeoutOrNull(3500L) {
                        executeLoadDetail(item.url, item)
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            } finally {
                val elapsed = System.currentTimeMillis() - startTime
                val minBounceMs = 520L
                if (elapsed < minBounceMs) {
                    delay(minBounceMs - elapsed)
                }
                _loadingMovieId.value = null
                onReadyToNavigate()
            }
        }
    }

    /**
     * Loads detailed info of selected item
     */
    fun loadDetail(url: String, fallbackItem: RezkaItem? = null) {
        commitSearchQuery()
        _detailState.value = DetailState.Loading
        _regionBlocked.value = false
        _commentsState.value = MovieCommentsState(isLoading = true)
        commentsPageCache.clear()
        viewModelScope.launch {
            executeLoadDetail(url, fallbackItem)
        }
    }

    private suspend fun executeLoadDetail(url: String, fallbackItem: RezkaItem? = null) {
        val offlineItemId = fallbackItem?.id ?: extractIdFromUrl(url)
        val offlineEntities = if (offlineItemId.isNotEmpty()) {
            val direct = repository.getOfflineMediaByItemId(offlineItemId)
            if (direct.isNotEmpty()) {
                direct
            } else {
                val cleanNum = offlineItemId.filter { it.isDigit() }
                repository.getAllOfflineMediaList().filter {
                    it.itemId == offlineItemId || (cleanNum.isNotEmpty() && (it.itemId == cleanNum || it.itemId.startsWith("$cleanNum-") || it.itemId.filter { c -> c.isDigit() } == cleanNum))
                }
            }
        } else emptyList()

        val isOfflineRequest = !NetworkMonitor.isOnline.value || url.isBlank() || fallbackItem?.rating == "Оффлайн" || fallbackItem?.url.isNullOrBlank()
        if (isOfflineRequest) {
            if (offlineEntities.isNotEmpty()) {
                val offlineDetail = buildOfflineDetail(offlineEntities, fallbackItem)
                _detailState.value = DetailState.Success(offlineDetail)
                _commentsState.value = MovieCommentsState(isLoading = false)
                return
            }
        }

        try {
            val detail = RezkaService.getDetail(url)
            lastLoadedDetailUrl = url
            _detailState.value = DetailState.Success(detail)

            if (detail.imageUrl.isNotBlank()) {
                viewModelScope.launch(Dispatchers.IO) {
                    try {
                        val numericId = detail.numericPostId.ifEmpty { RezkaService.extractNumericId(detail.id) }
                        val urlCleanId = extractIdFromUrl(url)
                        val fallbackId = fallbackItem?.id ?: ""
                        val allHist = repository.getAllHistoryList()
                        val toFix = allHist.filter { h ->
                            (h.itemId == detail.id || h.itemId == numericId || (fallbackId.isNotEmpty() && h.itemId == fallbackId) || (urlCleanId.isNotEmpty() && h.itemId == urlCleanId) || h.url == url) && h.imageUrl.isBlank()
                        }
                        if (toFix.isNotEmpty()) {
                            val updated = toFix.map { it.copy(imageUrl = detail.imageUrl) }
                            repository.insertHistoryList(updated)
                            for (item in updated) {
                                FirebaseSyncManager.onWatchProgress(item)
                            }
                        }
                    } catch (_: Exception) {}
                }
            }

            val initialComments = detail.comments
            val initialTotalPages = maxOf(1, detail.commentsTotalPages)
            val initialHasMore = detail.commentsHasMore
            val initialTotalCount = detail.commentsTotalCount

            if (initialComments.isNotEmpty()) {
                commentsPageCache[1] = CommentsResult(
                    comments = initialComments,
                    currentPage = 1,
                    totalPages = initialTotalPages,
                    hasMore = initialHasMore,
                    totalCommentsCount = initialTotalCount
                )
            }

            _commentsState.value = MovieCommentsState(
                comments = initialComments,
                currentPage = 1,
                totalPages = initialTotalPages,
                totalCount = initialTotalCount,
                isLoading = false,
                isLoadingMore = false,
                hasMore = initialHasMore,
                numericPostId = detail.numericPostId
            )

            // Проверяем региональную доступность (один лёгкий AJAX-запрос к CDN)
            if (NetworkMonitor.isOnline.value && detail.isReleased && detail.numericPostId.isNotEmpty()) {
                viewModelScope.launch(Dispatchers.IO) {
                    refreshRegionBlocked(detail, url)
                }
            }

            if (repository.isFavorite(detail.id)) {
                val currentFav = favorites.value.find { it.id == detail.id }
                if (currentFav != null) {
                    val latestBadge = if (detail.hasEpisodes) {
                        val maxSeason = detail.seasons.maxOfOrNull { it.id } ?: 0
                        val lastSeasonObj = detail.seasons.find { it.id == maxSeason }
                        val maxEp = lastSeasonObj?.episodes?.maxOfOrNull { it.id.toIntOrNull() ?: 0 } ?: 0
                        if (detail.type == RezkaType.MOVIE && maxEp > 0) {
                            "$maxEp серии"
                        } else if (maxSeason > 0 && maxEp > 0) {
                            "$maxSeason сезон $maxEp серия"
                        } else detail.rating
                    } else {
                        detail.rating.ifEmpty { currentFav.rating }
                    }
                    if (latestBadge.isNotEmpty() && latestBadge != currentFav.rating) {
                        val updated = currentFav.copy(rating = latestBadge)
                        repository.insertFavoriteEntity(updated)
                        FirebaseSyncManager.onFavoriteAdded(updated)
                    }
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            NetworkMonitor.handleNetworkException(e)
            if (offlineEntities.isNotEmpty()) {
                val offlineDetail = buildOfflineDetail(offlineEntities, fallbackItem)
                _detailState.value = DetailState.Success(offlineDetail)
                _commentsState.value = MovieCommentsState(isLoading = false)
            } else {
                val errorMsg = if (!NetworkMonitor.isOnline.value) {
                    "Этот фильм не сохранён в оффлайн библиотеке. Подключитесь к интернету для просмотра онлайн."
                } else {
                    "Что-то пошло не так :("
                }
                _detailState.value = DetailState.Error(errorMsg)
                _commentsState.value = MovieCommentsState(isLoading = false)
            }
        }
    }

    private fun extractIdFromUrl(url: String): String {
        if (url.isBlank()) return ""
        val match = Regex("""/(\d+)-""").find(url)
        return match?.groupValues?.get(1) ?: url.substringAfterLast("/").substringBefore(".html")
    }

    private fun buildOfflineDetail(
        entities: List<OfflineMediaEntity>,
        fallbackItem: RezkaItem?
    ): RezkaDetail {
        val first = entities.first()
        val isSeries = first.type.equals("SERIES", ignoreCase = true) || entities.size > 1 || first.season > 0

        // 1. Пытаемся восстановить полную информацию о фильме/сериале из сохранённого JSON
        var savedDetail: RezkaDetail? = null
        val jsonSource = first.detailJson.ifBlank {
            try {
                val offlineDir = DownloadHelper.getOfflineDirectory(getApplication())
                val metaFile = java.io.File(offlineDir, "metadata_${DownloadHelper.sanitizeFilename(first.itemId)}.json")
                if (metaFile.exists()) metaFile.readText() else ""
            } catch (_: Exception) {
                ""
            }
        }
        if (jsonSource.isNotBlank()) {
            savedDetail = RezkaDetailJsonEngine.fromJson(jsonSource)
        }

        val posterUrl = if (first.localPosterPath.isNotEmpty() && java.io.File(first.localPosterPath).exists()) {
            "file://${first.localPosterPath}"
        } else {
            savedDetail?.imageUrl?.ifEmpty { null } ?: first.imageUrl.ifEmpty { fallbackItem?.imageUrl ?: "" }
        }

        if (savedDetail != null) {
            // Восстанавливаем озвучки с сохранением флагов и настроек
            val translators = if (savedDetail.translators.isNotEmpty()) {
                savedDetail.translators
            } else {
                entities.map { it.translatorName }
                    .distinct()
                    .filter { it.isNotBlank() }
                    .mapIndexed { idx, name ->
                        val transId = entities.firstOrNull { it.translatorName == name }?.translatorId?.ifEmpty { idx.toString() } ?: idx.toString()
                        Translator(id = transId, name = name, isDefault = idx == 0)
                    }.ifEmpty {
                        listOf(Translator("0", "Оффлайн", isDefault = true))
                    }
            }

            // Сезоны для сериала — ТОЛЬКО реально скачанные серии из оффлайн библиотеки
            val seasons = if (isSeries) {
                val downloadedGroup = entities.groupBy { it.season }
                downloadedGroup.map { (sNum, eps) ->
                    val origSeason = savedDetail.seasons.find { it.id == sNum }
                    val seasonName = origSeason?.name?.ifEmpty { null } ?: "Сезон $sNum"
                    val episodeList = eps.map { epEntity ->
                        val origEp = origSeason?.episodes?.find { it.id == epEntity.episode }
                        val epName = origEp?.name?.ifEmpty { null } ?: "Серия ${epEntity.episode}"
                        Episode(
                            id = epEntity.episode,
                            name = epName,
                            seasonId = sNum,
                            translatorId = epEntity.translatorId
                        )
                    }.sortedBy { it.id.toIntOrNull() ?: 0 }

                    Season(
                        id = sNum,
                        name = seasonName,
                        episodes = episodeList
                    )
                }.sortedBy { it.id }
            } else emptyList()

            return savedDetail.copy(
                imageUrl = posterUrl,
                translators = translators,
                seasons = seasons,
                rating = "Оффлайн",
                isReleased = true
            )
        }

        // Резервный фоллбек для старых записей без JSON метаданных
        val genresList = if (first.genres.isNotBlank()) first.genres.split(", ").map { it.trim() } else emptyList()
        val translators = entities.map { it.translatorName }
            .distinct()
            .filter { it.isNotBlank() }
            .mapIndexed { idx, name ->
                val transId = entities.firstOrNull { it.translatorName == name }?.translatorId?.ifEmpty { idx.toString() } ?: idx.toString()
                Translator(id = transId, name = name, isDefault = idx == 0)
            }.ifEmpty {
                listOf(Translator("0", "Оффлайн", isDefault = true))
            }

        val seasons = if (isSeries) {
            entities.groupBy { it.season }.map { (sNum, eps) ->
                Season(
                    id = sNum,
                    name = "Сезон $sNum",
                    episodes = eps.map { epEntity ->
                        Episode(
                            id = epEntity.episode,
                            name = "Серия ${epEntity.episode}",
                            seasonId = sNum,
                            translatorId = epEntity.translatorId
                        )
                    }
                )
            }.sortedBy { it.id }
        } else emptyList()

        val rezkaType = try {
            RezkaType.valueOf(first.type)
        } catch (_: Exception) {
            fallbackItem?.type ?: RezkaType.MOVIE
        }

        return RezkaDetail(
            id = first.itemId,
            title = first.title,
            originalTitle = "",
            description = first.description.ifEmpty { "Сохранено в оффлайн библиотеке для автономного просмотра." },
            imageUrl = posterUrl,
            year = first.year,
            releaseDate = first.year,
            country = first.country,
            countryFlag = CountryFlags.getFlag(first.country),
            genres = genresList,
            rating = "Оффлайн",
            ratingInfo = RatingInfo(),
            type = rezkaType,
            translators = translators,
            seasons = seasons,
            numericPostId = first.itemId,
            isReleased = true
        )
    }

    fun deleteOfflineMedia(entity: OfflineMediaEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            DownloadHelper.deleteOfflineMedia(getApplication(), entity, repository)
            if (!NetworkMonitor.isOnline.value) {
                loadOfflineCatalog()
            }
        }
    }

    fun clearOfflineLibrary() {
        viewModelScope.launch(Dispatchers.IO) {
            DownloadHelper.clearAllOffline(getApplication(), repository)
            if (!NetworkMonitor.isOnline.value) {
                loadOfflineCatalog()
            }
        }
    }

    fun clearDetail() {
        _detailState.value = DetailState.Idle
        _regionBlocked.value = false
        _commentsState.value = MovieCommentsState()
        commentsPageCache.clear()
        commentsJob?.cancel()
    }

    /**
     * Очищает сбойный кэш/куки и повторно загружает детали фильма с сети
     */
    fun clearCacheAndReloadDetail(url: String) {
        RezkaService.clearAllCacheAndSession()
        commentsPageCache.clear()
        loadDetail(url)
    }

    /**
     * Очищает сбойный кэш/куки и повторно загружает каталог с сети
     */
    fun clearCacheAndReloadCatalog() {
        RezkaService.clearAllCacheAndSession()
        commentsPageCache.clear()
        loadCatalog(_currentType.value, forceRefresh = true)
    }

    /**
     * Полный сброс всех кэшей и сессионных данных
     */
    fun clearAllCacheAndSession() {
        RezkaService.clearAllCacheAndSession()
        loadedMap.clear()
        commentsPageCache.clear()
        loadCatalog(_currentType.value, forceRefresh = true)
    }

    /**
     * Загрузка определенной страницы отзывов (пагинация 1, 2, 3...)
     * Использует быстрый кэш в памяти: при переключении назад не тратит трафик и ресурсы процессора.
     */
    fun loadCommentsPage(page: Int, forceRefresh: Boolean = false) {
        val current = _commentsState.value
        val postId = current.numericPostId
        if (postId.isEmpty() || page < 1) return
        if (current.isLoading || current.isLoadingMore) return
        if (!forceRefresh && page == current.currentPage && current.comments.isNotEmpty()) return

        // 1. Проверяем кэш в памяти: если страница уже загружалась, выдаем моментально
        if (!forceRefresh && commentsPageCache.containsKey(page)) {
            val cached = commentsPageCache[page]
            if (cached != null) {
                _commentsState.value = current.copy(
                    comments = cached.comments,
                    currentPage = page,
                    totalPages = maxOf(current.totalPages, cached.totalPages, page),
                    totalCount = if (cached.totalCommentsCount > 0) cached.totalCommentsCount else current.totalCount,
                    isLoading = false,
                    isLoadingMore = false,
                    hasMore = cached.hasMore
                )
                return
            }
        }

        // 2. Иначе запрашиваем с сервера
        _commentsState.value = current.copy(isLoading = true)
        commentsJob?.cancel()
        commentsJob = viewModelScope.launch {
            try {
                val result = RezkaService.getComments(postId, page)
                if (result.comments.isNotEmpty()) {
                    commentsPageCache[page] = result
                }
                _commentsState.value = current.copy(
                    comments = if (result.comments.isNotEmpty()) result.comments else current.comments,
                    currentPage = page,
                    totalPages = maxOf(current.totalPages, result.totalPages, page),
                    totalCount = if (result.totalCommentsCount > 0) result.totalCommentsCount else current.totalCount,
                    isLoading = false,
                    isLoadingMore = false,
                    hasMore = result.hasMore
                )
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _commentsState.value = _commentsState.value.copy(isLoading = false)
            }
        }
    }

    /**
     * Подгрузка следующей страницы отзывов в общий список (режим "Загрузить ещё")
     */
    fun appendNextCommentsPage() {
        val current = _commentsState.value
        val postId = current.numericPostId
        if (postId.isEmpty() || current.isLoading || current.isLoadingMore || !current.hasMore) return

        val nextPage = current.currentPage + 1
        _commentsState.value = current.copy(isLoadingMore = true)
        commentsJob?.cancel()
        commentsJob = viewModelScope.launch {
            try {
                val result = RezkaService.getComments(postId, nextPage)
                if (result.comments.isNotEmpty()) {
                    commentsPageCache[nextPage] = result
                }
                val combined = (current.comments + result.comments).distinctBy { it.id }
                _commentsState.value = current.copy(
                    comments = combined,
                    currentPage = nextPage,
                    totalPages = maxOf(current.totalPages, result.totalPages, nextPage),
                    totalCount = if (result.totalCommentsCount > 0) result.totalCommentsCount else current.totalCount,
                    isLoading = false,
                    isLoadingMore = false,
                    hasMore = result.hasMore
                )
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _commentsState.value = _commentsState.value.copy(isLoadingMore = false)
            }
        }
    }

    /**
     * Favorite management
     */
    fun toggleFavorite(item: RezkaItem, isFav: Boolean) {
        viewModelScope.launch {
            if (isFav) {
                repository.removeFavorite(item.id)
                FirebaseSyncManager.onFavoriteRemoved(item.id)
            } else {
                val entity = FavoriteEntity(
                    id = item.id,
                    title = item.title,
                    subtitle = item.subtitle,
                    imageUrl = item.imageUrl,
                    rating = item.rating,
                    url = item.url,
                    type = item.type.name
                )
                repository.insertFavoriteEntity(entity)
                FirebaseSyncManager.onFavoriteAdded(entity)
            }
        }
    }

    fun removeFavorite(itemId: String) {
        viewModelScope.launch {
            repository.removeFavorite(itemId)
            FirebaseSyncManager.onFavoriteRemoved(itemId)
        }
    }

    private var refreshFavoritesJob: Job? = null

    /**
     * Подтягивает с сайта актуальные сезоны и серии для всех сериалов в избранном.
     */
    fun refreshFavoritesInfo() {
        val currentFavorites = favorites.value
        if (currentFavorites.isEmpty()) return

        refreshFavoritesJob?.cancel()
        refreshFavoritesJob = viewModelScope.launch(Dispatchers.IO) {
            val semaphore = Semaphore(3)
            currentFavorites.map { fav ->
                async {
                    semaphore.withPermit {
                        try {
                            val updatedRating = RezkaService.fetchLatestRatingForUrl(fav.url, fav.type)
                            if (!updatedRating.isNullOrBlank() && updatedRating != fav.rating) {
                                val updatedEntity = fav.copy(rating = updatedRating)
                                repository.insertFavoriteEntity(updatedEntity)
                                FirebaseSyncManager.onFavoriteAdded(updatedEntity)
                            }
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                        }
                    }
                }
            }.awaitAll()
        }
    }

    /**
     * Series episodes subscription management
     */
    fun isSubscribedFlow(id: String): Flow<Boolean> = repository.isSubscribedFlow(id)

    fun toggleSubscription(
        item: RezkaItem,
        detail: RezkaDetail?,
        selectedTranslatorId: String? = null,
        isSubscribed: Boolean,
        onResult: ((isSubscribedNow: Boolean, season: Int, episode: Int) -> Unit)? = null
    ) {
        viewModelScope.launch {
            if (isSubscribed) {
                repository.removeSubscription(item.id)
                FirebaseSyncManager.onSubscriptionRemoved(item.id)
                onResult?.invoke(false, 0, 0)
            } else {
                val isMovie = detail?.let { !it.hasEpisodes } ?: !item.isSeriesContent()
                val isUnreleased = if (detail != null) {
                    !detail.isReleased || detail.rating.contains("ожидани", ignoreCase = true)
                } else {
                    val subText = item.subtitle.lowercase()
                    val rText = item.rating.lowercase()
                    com.example.ui.util.PosterBadgeEngine.isAwaiting(subText) || com.example.ui.util.PosterBadgeEngine.isAwaiting(rText)
                }

                var maxSeason = 1
                var maxEpisode = 1
                var lastEpName = "Серия 1"

                if (isMovie) {
                    val movieName = when (item.type) {
                        RezkaType.ANIME -> "аниме"
                        RezkaType.CARTOON -> "мультфильма"
                        else -> "фильма"
                    }
                    if (isUnreleased) {
                        maxSeason = 0
                        maxEpisode = 0
                        lastEpName = "Ожидается выход $movieName"
                    } else {
                        maxSeason = 1
                        maxEpisode = 1
                        lastEpName = "Фильм вышел"
                    }
                } else {
                    val effectiveSeasons = detail?.seasons.orEmpty().filter { it.episodes.isNotEmpty() }
                    if (isUnreleased || effectiveSeasons.isEmpty()) {
                        maxSeason = 0
                        maxEpisode = 0
                        lastEpName = "В ожидании выхода"
                    } else {
                        maxSeason = effectiveSeasons.maxOfOrNull { it.id } ?: 1
                        val seasonObj = effectiveSeasons.find { it.id == maxSeason }
                        val eps = seasonObj?.episodes.orEmpty()
                        if (eps.isNotEmpty()) {
                            val parsedMax = eps.mapNotNull { ep ->
                                Regex("""\d+""").find(ep.id)?.value?.toIntOrNull()
                                    ?: Regex("""\d+""").find(ep.name)?.value?.toIntOrNull()
                            }.maxOrNull() ?: eps.size
                            maxEpisode = parsedMax
                            lastEpName = eps.lastOrNull()?.name ?: "Серия $maxEpisode"
                        }
                    }
                }

                val subTitle = detail?.title?.takeIf { it.isNotBlank() } ?: item.title
                val subImageUrl = detail?.imageUrl?.takeIf { it.isNotBlank() } ?: item.imageUrl
                val subUrl = item.url
                val subType = (detail?.type ?: item.type).name

                // Быстрые идентификаторы для прямого точечного AJAX-запроса get_episodes
                val numericId = detail?.numericPostId?.takeIf { it.isNotBlank() }
                    ?: RezkaService.extractNumericId(item.url).takeIf { it.isNotBlank() }
                    ?: RezkaService.extractNumericId(item.id)

                val transId = selectedTranslatorId?.takeIf { it.isNotBlank() }
                    ?: detail?.translators?.firstOrNull()?.id
                    ?: ""

                val subscription = SeriesSubscriptionEntity(
                    id = item.id,
                    title = subTitle,
                    imageUrl = subImageUrl,
                    url = subUrl,
                    type = subType,
                    numericPostId = numericId,
                    translatorId = transId,
                    lastKnownSeason = maxSeason,
                    lastKnownEpisode = maxEpisode,
                    lastEpisodeName = lastEpName,
                    subscribedAt = System.currentTimeMillis(),
                    lastCheckedAt = System.currentTimeMillis(),
                    hasUnseenUpdate = false
                )
                repository.addSubscription(subscription)
                FirebaseSyncManager.onSubscriptionAdded(subscription)
                onResult?.invoke(true, maxSeason, maxEpisode)
            }
        }
    }

    fun removeSubscription(id: String) {
        viewModelScope.launch {
            repository.removeSubscription(id)
            FirebaseSyncManager.onSubscriptionRemoved(id)
        }
    }

    fun markSubscriptionSeen(id: String) {
        viewModelScope.launch {
            val sub = repository.getSubscription(id)
            repository.markSubscriptionSeen(id)
            if (sub != null) {
                FirebaseSyncManager.onSubscriptionProgressUpdated(
                    id = id,
                    season = sub.lastKnownSeason,
                    episode = sub.lastKnownEpisode,
                    episodeName = sub.lastEpisodeName,
                    hasUpdate = false
                )
            }
        }
    }

    private val _logContent = MutableStateFlow("")
    val logContent: StateFlow<String> = _logContent.asStateFlow()

    fun refreshLogContent(context: Context) {
        viewModelScope.launch {
            _logContent.value = SeriesUpdateLogger.readLogContent(context)
        }
    }

    fun clearLog(context: Context, onResult: ((String) -> Unit)? = null) {
        viewModelScope.launch {
            SeriesUpdateLogger.clearLog(context)
            _logContent.value = SeriesUpdateLogger.readLogContent(context)
            onResult?.invoke("Журнал проверок очищен")
        }
    }

    fun exportLogToDownloads(context: Context, onResult: (String) -> Unit) {
        viewModelScope.launch {
            val res = SeriesUpdateLogger.exportToPublicDownloads(context)
            onResult(res)
        }
    }

    fun shareLogFile(context: Context) {
        SeriesUpdateLogger.shareLogFile(context)
    }

    fun getLogFilePath(context: Context): String {
        return SeriesUpdateLogger.getLogFile(context).absolutePath
    }

    fun triggerManualSeriesCheck(context: Context) {
        viewModelScope.launch {
            if (_isCheckingSeriesUpdates.value) return@launch
            _isCheckingSeriesUpdates.value = true
            try {
                SeriesUpdateEngine.checkAllSubscriptions(context, repository)
                refreshLogContent(context)
            } finally {
                _isCheckingSeriesUpdates.value = false
            }
        }
    }

    /**
     * Точечная фоновая проверка обновлений для конкретного сериала при его запуске/просмотре.
     */
    fun checkSeriesUpdateOnLaunch(context: Context, itemId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val sub = repository.getSubscription(itemId) ?: return@launch
            SeriesUpdateEngine.checkSingleSubscriptionUpdate(context, repository, sub)
        }
    }

    private var checkHistoryJob: Job? = null
    private data class HistorySeriesCandidate(
        val itemId: String,
        val title: String,
        val url: String,
        val translatorId: String,
        val latest: WatchHistoryEntity,
        val allItems: List<WatchHistoryEntity>,
        val calculatedAbsoluteEpisodeIndex: Int,
        val calculatedWatchedEpisodesCount: Int,
        val currentTotalEpisodes: Int,
        val isFullyWatched: Boolean
    )

    private val lastHistoryCheckTimestamps = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Высокопроизводительный движок проверки и пересчёта количества серий и прогресса для всех сериалов в истории.
     * Запускается при каждом входе в окно истории:
     * 1. Считывает историю напрямую из локальной базы данных SQLite без задержек StateFlow.
     * 2. Выполняет легковесные точечные AJAX-запросы к HDRezka с ограничением параллелизма (Semaphore=2).
     * 3. При обнаружении новых серий мгновенно сохраняет точное число серий в базе,
     *    сбрасывает статус "полностью просмотрено", если вышли новые серии,
     *    что автоматически и реактивно обновляет счётчик (например, "32 из 33 серий") и процент прогресса (например, "97%").
     */
    fun checkHistorySeriesUpdates(force: Boolean = false) {
        checkHistoryJob?.cancel()
        checkHistoryJob = viewModelScope.launch(Dispatchers.IO) {
            val allHistory = repository.getAllHistoryList()
            if (allHistory.isEmpty()) return@launch

            // Точечная автоматическая проверка и восстановление отсутствующих обложек у всех элементов истории
            val blankItems = allHistory.filter { it.imageUrl.isBlank() && it.url.isNotBlank() }
            if (blankItems.isNotEmpty()) {
                val groupedByUrl = blankItems.groupBy { it.url }
                for ((rawUrl, hItems) in groupedByUrl) {
                    try {
                        val adjusted = RezkaService.adjustUrlToCurrentMirror(rawUrl)
                        val det = RezkaService.getDetail(adjusted)
                        if (det.imageUrl.isNotBlank()) {
                            val fixed = hItems.map { it.copy(imageUrl = det.imageUrl) }
                            repository.insertHistoryList(fixed)
                            for (item in fixed) {
                                FirebaseSyncManager.onWatchProgress(item)
                            }
                        }
                    } catch (_: Exception) {}
                }
            }

            val now = System.currentTimeMillis()
            val grouped = allHistory.groupBy { it.itemId }
            val seriesCandidates = grouped.mapNotNull { (itemId, items) ->
                val latest = resolveLatestWatchHistory(items)
                val isSeries = latest.season > 0 ||
                               latest.episode.isNotBlank() ||
                               items.any { it.season > 0 || it.episode.isNotBlank() } ||
                               latest.url.contains("/series/") ||
                               latest.url.contains("/animation/")
                if (!isSeries) return@mapNotNull null

                val bestUrl = items.firstOrNull { it.url.isNotBlank() }?.url ?: latest.url
                val bestTranslatorId = items.firstOrNull { it.translatorId.isNotBlank() }?.translatorId ?: latest.translatorId
                val calc = calculateSeriesProgress(latest, items, now)

                HistorySeriesCandidate(
                    itemId = itemId,
                    title = latest.title,
                    url = bestUrl,
                    translatorId = bestTranslatorId,
                    latest = latest,
                    allItems = items,
                    calculatedAbsoluteEpisodeIndex = calc.absoluteEpisodeIndex,
                    calculatedWatchedEpisodesCount = calc.watchedEpisodesCount,
                    currentTotalEpisodes = calc.totalEpisodesCount,
                    isFullyWatched = latest.isFullyWatched || calc.isFullyWatched
                )
            }

            if (seriesCandidates.isEmpty()) return@launch

            _isCheckingSeriesUpdates.value = true
            try {
                val semaphore = Semaphore(2)
                seriesCandidates.map { candidate ->
                    async {
                        val lastCheck = lastHistoryCheckTimestamps[candidate.itemId] ?: 0L
                        // Защита от спама: если force = false, то 10 секунд; если force = true, то 3 секунды
                        val minInterval = if (force) 3_000L else 10_000L
                        if (now - lastCheck < minInterval) return@async

                        semaphore.withPermit {
                            try {
                                lastHistoryCheckTimestamps[candidate.itemId] = now

                                val targetUrl = RezkaService.adjustUrlToCurrentMirror(candidate.url, RezkaType.SERIES, candidate.itemId)
                                val numericPostId = RezkaService.extractNumericId(targetUrl).ifEmpty { RezkaService.extractNumericId(candidate.itemId) }
                                val transId = candidate.translatorId

                                var newTotalEpisodes = 0
                                var newTotalSeasons = 0

                                // 1. Сверхбыстрый точечный AJAX-запрос к API HDRezka
                                if (numericPostId.isNotBlank()) {
                                    try {
                                        val ajaxRes = SeriesUpdateEngine.fetchSeriesLatestEpisodeAjax(numericPostId, transId)
                                        if (ajaxRes.isSuccess && ajaxRes.totalEpisodes > 0) {
                                            newTotalEpisodes = ajaxRes.totalEpisodes
                                            newTotalSeasons = ajaxRes.totalSeasons
                                        }
                                    } catch (_: Exception) {}
                                }

                                // 2. Сканирование страницы если AJAX не дал результата
                                if (newTotalEpisodes == 0) {
                                    try {
                                        val scanRes = SeriesUpdateEngine.fetchSeriesLatestEpisode(targetUrl)
                                        if (scanRes.isSuccess && scanRes.totalEpisodes > 0) {
                                            newTotalEpisodes = scanRes.totalEpisodes
                                            newTotalSeasons = scanRes.totalSeasons
                                        }
                                    } catch (_: Exception) {}
                                }

                                // 3. Fallback: RezkaService.getDetail
                                if (newTotalEpisodes == 0) {
                                    try {
                                        val detail = RezkaService.getDetail(targetUrl)
                                        if (detail.seasons.isNotEmpty()) {
                                            newTotalEpisodes = detail.seasons.sumOf { it.episodes.size }
                                            newTotalSeasons = detail.seasons.maxOfOrNull { it.id } ?: detail.seasons.size
                                        }
                                    } catch (_: Exception) {}
                                }

                                if (newTotalEpisodes > 0) {
                                    val finalSeasons = maxOf(newTotalSeasons, 1)
                                    val currentKnownTotal = candidate.currentTotalEpisodes

                                    // Обновляем точное количество серий во всей истории сериала в базе данных,
                                    // только если реально найдены новые серии или если общее количество серий не было известно
                                    if (newTotalEpisodes > currentKnownTotal || currentKnownTotal <= 0) {
                                        repository.updateExactTotalEpisodes(candidate.itemId, newTotalEpisodes, finalSeasons)
                                    }

                                    // Если вышли новые серии, которых не было раньше, сбрасываем статус "полностью просмотрено":
                                    if (newTotalEpisodes > currentKnownTotal && currentKnownTotal > 0) {
                                        autoWatchedPersistedSet.remove(candidate.itemId)
                                        repository.setHistoryWatched(candidate.itemId, false)
                                        val updated = candidate.latest.copy(
                                            isFullyWatched = false,
                                            totalEpisodes = newTotalEpisodes,
                                            totalSeasons = finalSeasons
                                        )
                                        FirebaseSyncManager.onWatchProgress(updated)
                                        FirebaseSyncManager.flushWatchProgress()
                                    }
                                }
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                            }
                        }
                    }
                }.awaitAll()
            } finally {
                _isCheckingSeriesUpdates.value = false
            }
        }
    }

    /**
     * Высокоточный детектор типа подписки: фильм или сериал.
     */
    fun isMovieSubscription(sub: SeriesSubscriptionEntity): Boolean = sub.isMovie()

    /**
     * Тестирование подписок: четко разграничивает логику фильмов и сериалов.
     * Для фильма: переводит в статус ожидания с тестовым маркером [TEST] для последующей проверки фоновым чекером через 10 секунд.
     * Для сериала: понижает номер последней серии на -1 для последующего сканирования обновлений через 10 секунд.
     */
    fun simulatePreviousEpisodeForTest(
        id: String,
        context: Context? = null,
        onResult: ((String) -> Unit)? = null
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val sub = repository.getSubscription(id) ?: return@launch
            val now = System.currentTimeMillis()
            val isMovie = sub.isMovie()

            if (isMovie) {
                // Тест фильма: переводим в статус ожидания релиза с тестовым маркером
                val targetSeason = 0
                val targetEpisode = 0
                val epName = "Ожидается выход фильма [TEST]"

                repository.updateSubscriptionProgress(
                    id = sub.id,
                    season = targetSeason,
                    episode = targetEpisode,
                    episodeName = epName,
                    checkedAt = now,
                    hasUpdate = false
                )
                FirebaseSyncManager.onSubscriptionProgressUpdated(
                    id = sub.id,
                    season = targetSeason,
                    episode = targetEpisode,
                    episodeName = epName,
                    hasUpdate = false
                )

                val msg = "Фильм '${sub.title}' переведён в статус ожидания для теста."
                withContext(Dispatchers.Main) {
                    onResult?.invoke(msg)
                }
                return@launch
            }

            // Сериал: понижение номера серии для теста фонового сканера
            var targetSeason = sub.lastKnownSeason
            var targetEpisode = sub.lastKnownEpisode

            if (targetEpisode > 1) {
                targetEpisode -= 1
            } else if (targetEpisode == 1) {
                if (targetSeason > 1) {
                    targetSeason -= 1
                    targetEpisode = 1
                } else {
                    targetEpisode = 0
                }
            } else if (targetSeason > 0) {
                targetSeason = 0
                targetEpisode = 0
            }

            val epName = if (targetSeason == 0 && targetEpisode == 0) "Ожидает выхода" else "Серия $targetEpisode"

            repository.updateSubscriptionProgress(
                id = sub.id,
                season = targetSeason,
                episode = targetEpisode,
                episodeName = epName,
                checkedAt = now,
                hasUpdate = false
            )
            FirebaseSyncManager.onSubscriptionProgressUpdated(
                id = sub.id,
                season = targetSeason,
                episode = targetEpisode,
                episodeName = epName,
                hasUpdate = false
            )

            val msg = if (targetSeason == 0 && targetEpisode == 0) {
                "Статус сериала '${sub.title}' изменён на 'Ожидается' (0/0)"
            } else {
                "'${sub.title}': установлена серия S${targetSeason}E${targetEpisode}."
            }
            withContext(Dispatchers.Main) {
                onResult?.invoke(msg)
            }
        }
    }

    /**
     * Saves watching progress to local database and cloud Firebase RTDB engine
     */
    fun saveWatchProgress(
        itemId: String,
        title: String,
        imageUrl: String,
        subtitle: String,
        url: String = "",
        translatorId: String = "",
        translatorName: String = "",
        season: Int = 0,
        episode: String = "",
        progressMs: Long = 0L,
        durationMs: Long = 0L,
        totalEpisodes: Int = 0,
        episodeIndex: Int = 0,
        totalSeasons: Int = 0,
        isFullyWatched: Boolean = false,
        isOfflineStream: Boolean = false
    ) {
        // Просмотр в оффлайн режиме из оффлайн библиотеки никак не должен отмечаться в истории
        if (isOfflineStream || !NetworkMonitor.isOnline.value || url.isBlank() || url.startsWith("file://") || itemId.startsWith("offline_")) {
            return
        }

        var effectiveImageUrl = imageUrl.trim()
        if (effectiveImageUrl.isEmpty()) {
            val currentDetail = (_detailState.value as? DetailState.Success)?.detail
            if (currentDetail != null && currentDetail.imageUrl.isNotBlank() &&
                (currentDetail.id == itemId || currentDetail.numericPostId == itemId || RezkaService.extractNumericId(currentDetail.id) == RezkaService.extractNumericId(itemId))
            ) {
                effectiveImageUrl = currentDetail.imageUrl
            }
        }
        if (effectiveImageUrl.isEmpty()) {
            val fav = favorites.value.find { it.id == itemId || (url.isNotBlank() && it.url == url) }
            if (fav != null && fav.imageUrl.isNotBlank()) {
                effectiveImageUrl = fav.imageUrl
            }
        }

        val id = "${itemId}_${season}_${episode}"
        viewModelScope.launch {
            if (effectiveImageUrl.isEmpty()) {
                val existingHistory = repository.getWatchHistoryForMovie(itemId)
                if (existingHistory != null && existingHistory.imageUrl.isNotBlank()) {
                    effectiveImageUrl = existingHistory.imageUrl
                }
            }

            val entity = WatchHistoryEntity(
                id = id,
                itemId = itemId,
                title = title,
                imageUrl = effectiveImageUrl,
                subtitle = subtitle,
                url = url,
                translatorId = translatorId,
                translatorName = translatorName,
                season = season,
                episode = episode,
                progressMs = progressMs,
                durationMs = durationMs,
                totalEpisodes = totalEpisodes,
                episodeIndex = episodeIndex,
                totalSeasons = totalSeasons,
                isFullyWatched = isFullyWatched,
                timestamp = System.currentTimeMillis()
            )
            if (isFullyWatched) {
                repository.setHistoryWatched(itemId, true)
            } else {
                repository.setHistoryWatched(itemId, false)
            }
            repository.insertHistoryEntity(entity)
            FirebaseSyncManager.onWatchProgress(entity)
        }
    }

    fun flushWatchProgress() {
        FirebaseSyncManager.flushPendingProgress()
    }

    fun deleteHistoryByItemId(itemId: String) {
        viewModelScope.launch {
            repository.deleteHistoryByItemId(itemId)
            FirebaseSyncManager.onHistoryDeletedByItemId(itemId)
        }
    }

    fun toggleHistoryWatched(itemId: String) {
        viewModelScope.launch {
            repository.toggleHistoryWatched(itemId)
            // Синхронизируем обновленные локальные элементы с Firebase
            val updatedEntities = repository.getAllHistoryList().filter { it.itemId == itemId }
            for (entity in updatedEntities) {
                FirebaseSyncManager.onWatchProgress(entity)
            }
            FirebaseSyncManager.flushWatchProgress()
        }
    }

    /**
     * Fetches stream URLs for playback or download.
     * @param forceOnline When true, forces network request for direct remote HTTP/HTTPS streams
     *                    (critical for downloading via system DownloadManager or refreshing online links).
     */
    suspend fun getStreamUrls(
        itemId: String,
        translatorId: String,
        isSeries: Boolean,
        season: Int = 0,
        episode: String = "",
        forceOnline: Boolean = false,
        itemUrl: String = "",
        cam: Int = 0,
        ads: Int = 0,
        director: Int = 0
    ): List<StreamUrl> {
        val cleanNum = itemId.filter { it.isDigit() }
        val offlineList = repository.getOfflineMediaByItemId(itemId).ifEmpty {
            repository.getAllOfflineMediaList().filter {
                it.itemId == itemId || (cleanNum.isNotEmpty() && (it.itemId == cleanNum || it.itemId.startsWith("$cleanNum-") || it.itemId.filter { c -> c.isDigit() } == cleanNum))
            }
        }

        // Высокоточный поиск сохраненного оффлайн медиа (СТРОГО запрошенный сезон и серия, без подмены чужими сериями!)
        val isEpisodic = isSeries || season > 0 || (episode.isNotBlank() && episode != "0")
        val matchingOffline = if (isEpisodic) {
            val cleanTargetEp = episode.filter { it.isDigit() }
            offlineList.firstOrNull { entity ->
                if (entity.season != season) return@firstOrNull false
                val cleanEntityEp = entity.episode.filter { it.isDigit() }
                val isEpisodeMatch = entity.episode == episode ||
                    (cleanTargetEp.isNotEmpty() && cleanEntityEp.isNotEmpty() && cleanTargetEp == cleanEntityEp)
                isEpisodeMatch && DownloadHelper.resolveOfflineVideoFile(entity, getApplication()) != null
            }
        } else {
            offlineList.firstOrNull { DownloadHelper.resolveOfflineVideoFile(it, getApplication()) != null }
        }

        val isExplicitOffline = !NetworkMonitor.isOnline.value || itemId.startsWith("offline_")

        // 1. Если сети нет или карточка открыта из оффлайн библиотеки (и мы не требуем онлайн)
        if (!forceOnline && isExplicitOffline && matchingOffline != null) {
            val resolvedFile = DownloadHelper.resolveOfflineVideoFile(matchingOffline, getApplication())
            if (resolvedFile != null && resolvedFile.exists()) {
                return listOf(
                    StreamUrl(
                        quality = matchingOffline.quality.ifEmpty { "1080p" },
                        url = "file://${resolvedFile.absolutePath}",
                        directMp4Url = "file://${resolvedFile.absolutePath}"
                    )
                )
            }
        }

        // 2. Если сети нет, а конкретной серии нет в оффлайне
        if (!forceOnline && isExplicitOffline && matchingOffline == null) {
            val epInfo = if (isSeries) "сезон $season, серия $episode" else "видео"
            throw java.io.IOException("Эпизод ($epInfo) не найден в оффлайн библиотеке")
        }

        // 3. Запрос потоков через сеть (для скачивания или онлайн просмотра)
        return try {
            val onlineStreams = RezkaService.getStreamUrls(itemId, translatorId, isSeries, season, episode, itemUrl, cam, ads, director)
            // Если запрос для воспроизведения (не скачивания) и серия уже скачана локально — добавляем локальный файл
            if (!forceOnline && matchingOffline != null) {
                val resolvedFile = DownloadHelper.resolveOfflineVideoFile(matchingOffline, getApplication())
                if (resolvedFile != null && resolvedFile.exists()) {
                    val localStream = StreamUrl(
                        quality = "Локально (${matchingOffline.quality.ifEmpty { "1080p" }})",
                        url = "file://${resolvedFile.absolutePath}",
                        directMp4Url = "file://${resolvedFile.absolutePath}"
                    )
                    listOf(localStream) + onlineStreams
                } else {
                    onlineStreams
                }
            } else {
                onlineStreams
            }
        } catch (e: Exception) {
            // Если сеть дала сбой, но точный локальный файл есть на устройстве
            if (!forceOnline && matchingOffline != null) {
                val resolvedFile = DownloadHelper.resolveOfflineVideoFile(matchingOffline, getApplication())
                if (resolvedFile != null && resolvedFile.exists()) {
                    return listOf(
                        StreamUrl(
                            quality = matchingOffline.quality.ifEmpty { "1080p" },
                            url = "file://${resolvedFile.absolutePath}",
                            directMp4Url = "file://${resolvedFile.absolutePath}"
                        )
                    )
                }
            }
            NetworkMonitor.handleNetworkException(e)
            throw e
        }
    }

    suspend fun getEpisodesForTranslator(
        numericId: String,
        translatorId: String,
        translatorUrl: String = ""
    ): List<Season> {
        val isExplicitOffline = !NetworkMonitor.isOnline.value || numericId.startsWith("offline_")
        if (isExplicitOffline) {
            val cleanNum = numericId.filter { it.isDigit() }
            val offlineList = repository.getOfflineMediaByItemId(numericId).ifEmpty {
                repository.getAllOfflineMediaList().filter {
                    it.itemId == numericId || (cleanNum.isNotEmpty() && (it.itemId == cleanNum || it.itemId.startsWith("$cleanNum-") || it.itemId.filter { c -> c.isDigit() } == cleanNum))
                }
            }
            if (offlineList.isNotEmpty()) {
                val filtered = offlineList.filter { it.translatorId == translatorId || translatorId.isBlank() }
                    .ifEmpty { offlineList }
                val res = filtered.groupBy { it.season }.map { (sNum, eps) ->
                    Season(
                        id = sNum,
                        name = "Сезон $sNum",
                        episodes = eps.map { epEntity ->
                            Episode(
                                id = epEntity.episode,
                                name = "Серия ${epEntity.episode}",
                                seasonId = sNum,
                                translatorId = epEntity.translatorId
                            )
                        }.sortedBy { it.id.toIntOrNull() ?: 0 }
                    )
                }.sortedBy { it.id }
                TranslatorEpisodeEngine.registerSeasons(numericId, translatorId, res)
                return res
            }
        }
        return try {
            val res = RezkaService.getEpisodesForTranslator(numericId, translatorId, translatorUrl)
            if (res.isNotEmpty()) {
                TranslatorEpisodeEngine.registerSeasons(numericId, translatorId, res)
            }
            res
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            NetworkMonitor.handleNetworkException(e)
            val cleanNum = numericId.filter { it.isDigit() }
            val offlineList = repository.getOfflineMediaByItemId(numericId).ifEmpty {
                repository.getAllOfflineMediaList().filter {
                    it.itemId == numericId || (cleanNum.isNotEmpty() && (it.itemId == cleanNum || it.itemId.startsWith("$cleanNum-") || it.itemId.filter { c -> c.isDigit() } == cleanNum))
                }
            }
            if (offlineList.isNotEmpty()) {
                offlineList.groupBy { it.season }.map { (sNum, eps) ->
                    Season(
                        id = sNum,
                        name = "Сезон $sNum",
                        episodes = eps.map { epEntity ->
                            Episode(
                                id = epEntity.episode,
                                name = "Серия ${epEntity.episode}",
                                seasonId = sNum,
                                translatorId = epEntity.translatorId
                            )
                        }
                    )
                }.sortedBy { it.id }
            } else {
                throw e
            }
        }
    }

    suspend fun getSavedProgress(itemId: String): WatchHistoryEntity? {
        val allItems = repository.getAllWatchHistoryForMovie(itemId)
        if (allItems.isEmpty()) return repository.getWatchHistoryForMovie(itemId)
        return resolveLatestWatchHistory(allItems)
    }

    suspend fun getSavedProgressForEpisode(itemId: String, season: Int, episode: String): WatchHistoryEntity? {
        return repository.getWatchHistoryForEpisode(itemId, season, episode)
    }

    fun deleteHistory(id: String) {
        viewModelScope.launch {
            repository.deleteHistory(id)
            FirebaseSyncManager.onHistoryDeleted(id)
        }
    }

    fun clearAllHistory() {
        viewModelScope.launch {
            repository.clearAllHistory()
            FirebaseSyncManager.onAllHistoryCleared()
        }
    }

    val isLoggedIn: StateFlow<Boolean> = FirebaseSyncManager.isLoggedIn
    val currentUser: StateFlow<String?> = FirebaseSyncManager.currentUser
    val currentUserAvatar: StateFlow<String?> = FirebaseSyncManager.currentUserAvatar
    val currentUserRegisteredAt: StateFlow<Long?> = FirebaseSyncManager.currentUserRegisteredAt
    val isSyncing: StateFlow<Boolean> = FirebaseSyncManager.isSyncing

    fun register(loginName: String, loginPass: String, avatar: String? = null, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            val res = FirebaseSyncManager.register(loginName, loginPass, avatar, repository)
            if (res.isSuccess) {
                onResult(true, "Регистрация успешна")
            } else {
                onResult(false, res.exceptionOrNull()?.message ?: "Ошибка регистрации")
            }
        }
    }

    fun updateAvatar(avatar: String?, onResult: ((Boolean, String) -> Unit)? = null) {
        viewModelScope.launch {
            val res = FirebaseSyncManager.updateAvatar(avatar)
            if (res.isSuccess) {
                onResult?.invoke(true, "Аватар обновлен")
            } else {
                onResult?.invoke(false, res.exceptionOrNull()?.message ?: "Ошибка обновления аватара")
            }
        }
    }

    fun login(loginName: String, loginPass: String, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            val res = FirebaseSyncManager.login(loginName, loginPass, repository)
            if (res.isSuccess) {
                // После синхронизации облачных настроек (включая дефолтные фильтры каталога)
                // обновляем каталог, если пользователь ещё не выбирал свои фильтры вручную.
                // Иначе после очистки данных + входа каталог может остаться со старыми/чужими фильтрами.
                refreshCatalogFromDefaultsIfPristine()
                onResult(true, res.getOrNull() ?: "Вход выполнен")
            } else {
                onResult(false, res.exceptionOrNull()?.message ?: "Ошибка авторизации")
            }
        }
    }

    /**
     * Перезагружает каталог с облачными дефолтными фильтрами, только если пользователь
     * ещё не менял текущие фильтры вручную (текущие совпадают с локальными дефолтами).
     */
    private fun refreshCatalogFromDefaultsIfPristine() {
        if (searchQuery.isNotBlank()) return
        val defType = RezkaService.defaultCatalogType.value
        val defSection = RezkaService.defaultCatalogSection.value
        val defGenre = RezkaService.defaultCatalogGenre.value
        val defCountry = RezkaService.defaultCatalogCountry.value
        val matchesDefaults = _currentType.value == defType &&
            _currentSection.value == defSection &&
            _currentGenre.value == defGenre &&
            _currentYear.value.isEmpty() &&
            _currentCountry.value == defCountry
        if (matchesDefaults) return
        _currentCountry.value = defCountry
        _currentGenre.value = defGenre
        loadCatalog(defType, defSection, defGenre, forceRefresh = true)
        if (defCountry.isNotEmpty()) {
            _isEndReached.value = false
            prefetchForCountryFilter(defCountry)
        }
    }

    fun logout() {
        FirebaseSyncManager.logout()
    }

    fun syncCloudData(onFinished: (() -> Unit)? = null) {
        viewModelScope.launch {
            FirebaseSyncManager.syncAll(repository)
            onFinished?.invoke()
        }
    }

    private var lastForegroundSyncAtMs = 0L

    /**
     * Синхронизация с облаком при возврате приложения на передний план.
     * Закрывает проблему «тёплого» возврата: раньше данные (история и т.п.)
     * обновлялись только при холодном старте или входе в аккаунт.
     * Дебаунсинг защищает от частых срабатываний ON_RESUME.
     */
    fun onForegroundResumed() {
        if (!FirebaseSyncManager.isLoggedIn.value) return
        val now = System.currentTimeMillis()
        if (now - lastForegroundSyncAtMs < FOREGROUND_SYNC_DEBOUNCE_MS) return
        lastForegroundSyncAtMs = now
        viewModelScope.launch {
            delay(1000L)
            FirebaseSyncManager.syncAll(repository)
        }
    }

    // Mirror management for dynamic mirror switching
    val currentMirror: StateFlow<String> = RezkaService.currentMirror
    val presetMirrors: List<String> = RezkaService.PRESET_MIRRORS

    // Quality settings for video playback
    val defaultQuality: StateFlow<String> = RezkaService.defaultQuality

    // Auto next episode setting
    val autoNextEpisode: StateFlow<Boolean> = RezkaService.autoNextEpisode

    // Dirty Hands Mode (voice commands)
    val dirtyHandsMode: StateFlow<Boolean> = RezkaService.dirtyHandsMode

    // Subtitle and Player settings
    val preferredSubtitleLang: StateFlow<String> = RezkaService.preferredSubtitleLang
    val subtitleTextScale: StateFlow<Float> = RezkaService.subtitleTextScale
    val defaultResizeMode: StateFlow<String> = RezkaService.defaultResizeMode
    val tvModePreference: StateFlow<String> = RezkaService.tvModePreference
    val cardGridMode: StateFlow<String> = RezkaService.cardGridMode
    val seriesBadgeMode: StateFlow<com.example.ui.util.SeriesBadgeMode> = RezkaService.seriesBadgeMode

    // Player Selection (локальная настройка, без синхронизации с облаком)
    val selectedPlayer: StateFlow<String> = RezkaService.selectedPlayer
    val playerSurfaceEngine: StateFlow<String> = RezkaService.playerSurfaceEngine

    fun setPlayerSurfaceEngine(engine: String) {
        RezkaService.setPlayerSurfaceEngine(engine)
    }

    // DNS Preference (локальная настройка, без синхронизации с облаком)
    val dnsPreference: StateFlow<DnsPreference> = RezkaService.dnsPreference
    val customDnsAddress: StateFlow<String> = RezkaService.customDnsAddress

    fun setDnsPreference(preference: DnsPreference, customAddress: String = "") {
        RezkaService.setDnsPreference(preference, customAddress)
    }

    suspend fun testDnsLookup(): SafeDns.DnsTestResult = withContext(Dispatchers.IO) {
        val host = try {
            val url = java.net.URL(currentMirror.value)
            url.host
        } catch (_: Exception) {
            "hdrezka.ag"
        }
        SafeDns.testLookup(host)
    }

    fun clearDnsCache() {
        SafeDns.clearCache()
    }

    // Прокси (обход гео-ограничений через Vercel)
    val proxyEnabled: StateFlow<Boolean> = RezkaService.proxyEnabled
    val proxyBaseUrl: StateFlow<String> = RezkaService.proxyBaseUrl

    fun setProxyEnabled(enabled: Boolean) {
        RezkaService.setProxyEnabled(enabled)
    }

    /**
     * Включение прокси + тихий фоновый поиск рабочего зеркала.
     * Не показывает оверлей аудита: просто перебирает зеркала через прокси
     * и переключается на первое, которое отдаёт каталог.
     */
    fun enableProxyWithSilentMirrorSearch() {
        RezkaService.setProxyEnabled(true)
        viewModelScope.launch(Dispatchers.IO) {
            val found = RezkaService.findWorkingMirrorViaProxy()
            withContext(Dispatchers.Main) {
                if (found != null) {
                    setMirror(found)
                }
            }
        }
    }

    fun setProxyBaseUrl(url: String): Boolean {
        return RezkaService.setProxyBaseUrl(url)
    }

    suspend fun testProxy(): Result<Long> = withContext(Dispatchers.IO) {
        RezkaService.testProxy()
    }

    // Anti-DPI SNI Fragmentation (обход блокировок ТСПУ и провайдеров)
    val sniBypassEnabled: StateFlow<Boolean> = com.example.data.SniFragmentationEngine.isEnabledFlow
    val sniBypassMode: StateFlow<com.example.data.SniBypassMode> = com.example.data.SniFragmentationEngine.modeFlow

    fun setSniBypassEnabled(enabled: Boolean) {
        com.example.data.SniFragmentationEngine.setEnabled(enabled)
    }

    fun setSniBypassMode(mode: com.example.data.SniBypassMode) {
        com.example.data.SniFragmentationEngine.setMode(mode)
    }

    suspend fun testSniBypass(): com.example.data.BypassTestResult = withContext(Dispatchers.IO) {
        val host = try {
            val url = java.net.URL(currentMirror.value)
            url.host
        } catch (_: Exception) {
            "hdrezka.me"
        }
        com.example.data.SniFragmentationEngine.testBypass(host)
    }

    fun setSelectedPlayer(playerKey: String) {
        RezkaService.setSelectedPlayer(playerKey)
    }

    fun loadInstalledPlayers(forceRefresh: Boolean = false) {
        val current = _installedPlayers.value
        if (!forceRefresh && current.isNotEmpty()) return
        viewModelScope.launch {
            val list = ExternalPlayerManager.getInstalledVideoPlayers(getApplication(), forceRefresh)
            _installedPlayers.value = list
        }
    }

    fun setDefaultQuality(quality: String) {
        RezkaService.setDefaultQuality(quality)
        FirebaseSyncManager.onSettingsUpdated(quality = quality)
    }

    fun setAutoNextEpisode(enabled: Boolean) {
        RezkaService.setAutoNextEpisode(enabled)
        FirebaseSyncManager.onSettingsUpdated(autoNextEpisode = enabled)
    }

    fun setDirtyHandsMode(enabled: Boolean) {
        RezkaService.setDirtyHandsMode(enabled)
        FirebaseSyncManager.onSettingsUpdated(dirtyHandsMode = enabled)
    }

    fun setPreferredSubtitleLang(lang: String) {
        RezkaService.setPreferredSubtitleLang(lang)
        FirebaseSyncManager.onSettingsUpdated(preferredSubtitleLang = lang)
    }

    fun setSubtitleTextScale(scale: Float) {
        RezkaService.setSubtitleTextScale(scale)
        FirebaseSyncManager.onSettingsUpdated(subtitleTextScale = scale)
    }

    fun setDefaultResizeMode(mode: String) {
        RezkaService.setDefaultResizeMode(mode)
        FirebaseSyncManager.onSettingsUpdated(resizeMode = mode)
    }

    fun setTvModePreference(mode: String) {
        RezkaService.setTvModePreference(mode)
        FirebaseSyncManager.onSettingsUpdated(tvMode = mode)
    }

    fun setCardGridMode(mode: String) {
        RezkaService.setCardGridMode(mode)
        FirebaseSyncManager.onSettingsUpdated(cardGridMode = mode)
    }

    fun setSeriesBadgeMode(mode: com.example.ui.util.SeriesBadgeMode) {
        RezkaService.setSeriesBadgeMode(mode)
        FirebaseSyncManager.onSettingsUpdated(seriesBadgeMode = mode.id)
    }

    fun setDefaultCatalogType(type: RezkaType?) {
        if (type == RezkaType.COLLECTIONS) return
        RezkaService.setDefaultCatalogType(type)
        if (searchQuery.isEmpty()) {
            _currentType.value = type
            loadCatalog(type = type, section = _currentSection.value, forceRefresh = true)
        }
        FirebaseSyncManager.onSettingsUpdated(defaultCatalogType = type?.name ?: "ALL")
    }

    fun setDefaultCatalogSection(section: SectionType) {
        RezkaService.setDefaultCatalogSection(section)
        if (searchQuery.isEmpty()) {
            _currentSection.value = section
            loadCatalog(type = _currentType.value, section = section, forceRefresh = true)
        }
        FirebaseSyncManager.onSettingsUpdated(defaultCatalogSection = section.name)
    }

    fun setDefaultCatalogGenre(genre: String) {
        RezkaService.setDefaultCatalogGenre(genre)
        if (searchQuery.isEmpty()) {
            _currentGenre.value = genre
            loadCatalog(
                type = _currentType.value,
                section = _currentSection.value,
                genre = genre,
                year = _currentYear.value,
                forceRefresh = true
            )
        }
        FirebaseSyncManager.onSettingsUpdated(defaultCatalogGenre = genre)
    }

    fun setDefaultCatalogCountry(country: String) {
        RezkaService.setDefaultCatalogCountry(country)
        if (searchQuery.isEmpty()) {
            _currentCountry.value = country
            requestCatalogScrollToTop()
            if (country.isNotEmpty()) {
                _isEndReached.value = false
                prefetchForCountryFilter(country)
            } else {
                loadCatalog(
                    type = _currentType.value,
                    section = _currentSection.value,
                    genre = _currentGenre.value,
                    year = _currentYear.value,
                    forceRefresh = true
                )
            }
        }
        FirebaseSyncManager.onSettingsUpdated(defaultCatalogCountry = country)
    }

    fun setMirror(newUrl: String): Boolean {
        val success = RezkaService.setMirror(newUrl)
        if (success) {
            loadCatalog(_currentType.value, forceRefresh = true)
            FirebaseSyncManager.onSettingsUpdated(mirror = RezkaService.currentMirror.value)
        }
        return success
    }

    fun resetMirrorToDefault(): String {
        val defaultUrl = RezkaService.resetMirrorToDefault()
        loadCatalog(_currentType.value, forceRefresh = true)
        FirebaseSyncManager.onSettingsUpdated(mirror = defaultUrl)
        return defaultUrl
    }

    suspend fun testMirror(url: String): Result<Long> {
        return RezkaService.testMirror(url)
    }

    /**
     * Высокопроизводительный асинхронный аудит зеркал с проверкой видеопотока.
     * 1. Проверяет зеркала по порядку как в настройках, начиная с основного (PRIMARY_MIRROR).
     * 2. Проверяет зеркала асинхронно пачками по 5 штук.
     * 3. Для каждого зеркала проверяет каталог и отклик видеопотока.
     * 4. Если поток успешен — сразу выбирает это зеркало и прерывает аудит.
     * 5. Если ни у одного зеркала поток не грузится — выбирает первое зеркало с рабочим каталогом.
     */
    fun startMirrorAudit(isFirstLaunch: Boolean = false) {
        auditJob?.cancel()
        isFirstLaunchAuditSession = isFirstLaunch

        val currentSaved = RezkaService.getMirror()
        val mirrors = buildList {
            // Текущее настроенное зеркало пользователя проверяем в первую очередь
            if (currentSaved.isNotBlank()) {
                add(currentSaved)
            }
            if (!contains(RezkaService.PRIMARY_MIRROR)) {
                add(RezkaService.PRIMARY_MIRROR)
            }
            for (m in RezkaService.PRESET_MIRRORS) {
                if (!contains(m)) add(m)
            }
        }
        val totalCount = mirrors.size
        var checkedCount = 0

        val primaryHost = mirrors.firstOrNull()?.removePrefix("https://")?.removePrefix("http://")?.trimEnd('/').orEmpty()
        _mirrorAuditState.value = MirrorAuditUiState.Checking(
            checkedCount = 0,
            totalCount = totalCount,
            currentMirrorHost = primaryHost,
            lastCheckedStatus = "Подготовка к проверке..."
        )

        auditJob = viewModelScope.launch(Dispatchers.IO) {
            // Меньше параллелизма, чтобы не выглядеть как сканер и не провоцировать
            // временные WAF-блокады (403) для домашнего IP.
            val chunks = mirrors.chunked(2)
            var selectedWorkingMirror: String? = null
            var selectedCatalogItems: List<RezkaItem>? = null
            var firstCatalogOnlyMirror: String? = null
            var firstCatalogOnlyItems: List<RezkaItem>? = null

            for (chunk in chunks) {
                if (!isActive || selectedWorkingMirror != null) break

                val firstHostInChunk = chunk.firstOrNull()?.removePrefix("https://")?.removePrefix("http://")?.trimEnd('/').orEmpty()
                withContext(Dispatchers.Main) {
                    _mirrorAuditState.value = MirrorAuditUiState.Checking(
                        checkedCount = checkedCount,
                        totalCount = totalCount,
                        currentMirrorHost = firstHostInChunk,
                        lastCheckedStatus = "Проверка доступности..."
                    )
                }

                // Асинхронная проверка пачки с неблокирующей обработкой результатов в реальном времени.
                // Как только ЛЮБОЕ зеркало подтверждает рабочий видеопоток и каталог — аудит МГНОВЕННО
                // прерывается, а остальные фоновые сетевые запросы отменяются без ожидания таймаутов.
                val resultsChannel = Channel<Pair<String, MirrorAuditCheckResult>>(capacity = chunk.size)
                val chunkJobs = mutableListOf<Job>()

                coroutineScope {
                    chunk.forEach { mirrorUrl ->
                        val job = launch(Dispatchers.IO) {
                            try {
                                val checkRes = RezkaService.testMirrorWithStreamCheck(mirrorUrl)
                                if (isActive) {
                                    resultsChannel.send(Pair(mirrorUrl, checkRes))
                                }
                            } catch (e: CancellationException) {
                                // Штатная отмена корутины при нахождении первого рабочего зеркала
                                throw e
                            } catch (e: Exception) {
                                if (isActive) {
                                    resultsChannel.send(
                                        Pair(
                                            mirrorUrl,
                                            MirrorAuditCheckResult(
                                                mirror = mirrorUrl,
                                                catalogSuccess = false,
                                                streamSuccess = false,
                                                errorMessage = e.message
                                            )
                                        )
                                    )
                                }
                            }
                        }
                        chunkJobs.add(job)
                    }

                    // Принимаем результаты по мере их реального поступления из сети:
                    var processedCount = 0
                    while (processedCount < chunk.size && isActive) {
                        val (mirrorUrl, checkRes) = resultsChannel.receive()
                        processedCount++

                        val host = checkRes.mirror.removePrefix("https://").removePrefix("http://").trimEnd('/')
                        withContext(Dispatchers.Main) {
                            checkedCount++
                            val statusMsg = when {
                                checkRes.streamSuccess -> "$host: отлично (поток и каталог)"
                                checkRes.catalogSuccess -> "$host: каталог доступен"
                                else -> "$host: ${checkRes.errorMessage ?: "недоступно"}"
                            }
                            _mirrorAuditState.value = MirrorAuditUiState.Checking(
                                checkedCount = checkedCount,
                                totalCount = totalCount,
                                currentMirrorHost = host,
                                lastCheckedMirrorHost = host,
                                lastCheckedStatus = statusMsg,
                                lastCheckedSuccess = checkRes.streamSuccess || checkRes.catalogSuccess
                            )
                        }

                        // 1. НАЙДЕНО РАБОЧЕЕ ЗЕРКАЛО (видеопоток и каталог проверены на 100%)!
                        // Не ждем остальные зеркала пачки: немедленно отменяем их и прерываем аудит!
                        if (checkRes.streamSuccess) {
                            selectedWorkingMirror = checkRes.mirror
                            selectedCatalogItems = checkRes.catalogItems
                            chunkJobs.forEach { if (it.isActive) it.cancel() }
                            break
                        }

                        // 2. Если это ранее настроенное зеркало пользователя и его каталог подтвержден
                        if (checkRes.catalogSuccess && mirrorUrl == currentSaved && selectedWorkingMirror == null) {
                            selectedWorkingMirror = currentSaved
                            selectedCatalogItems = checkRes.catalogItems
                            chunkJobs.forEach { if (it.isActive) it.cancel() }
                            break
                        }

                        // 3. Сохраняем запасное зеркало с каталогом на случай если стрим не отдастся нигде
                        if (checkRes.catalogSuccess && firstCatalogOnlyMirror == null) {
                            firstCatalogOnlyMirror = checkRes.mirror
                            firstCatalogOnlyItems = checkRes.catalogItems
                        }
                    }

                    // Гарантированно отменяем все оставшиеся активные задачи пачки
                    if (selectedWorkingMirror != null) {
                        chunkJobs.forEach { if (it.isActive) it.cancel() }
                    }
                }

                // Если рабочее зеркало найдено — прерываем цикл по остальным пачкам
                if (selectedWorkingMirror != null) {
                    break
                }

                // Пауза между пачками зеркал — чтобы не создавать всплески запросов
                kotlinx.coroutines.delay(350)
            }

            if (!isActive) return@launch

            // Если прямого совпадения нет — аварийное спасательное сканирование основных зеркал по HTTP/HTTPS
            if (selectedWorkingMirror == null && firstCatalogOnlyMirror == null) {
                val rescueCandidates = listOf(
                    "https://rezka-tv.org",
                    "http://rezka-tv.org",
                    "https://hdrezka.me",
                    "http://hdrezka.me",
                    "https://hdrezka.club",
                    "http://hdrezka.club",
                    "https://hdrezka.ag",
                    "http://hdrezka.ag",
                    "https://rezka.ag",
                    "http://rezka.ag"
                )
                for (cand in rescueCandidates) {
                    if (!isActive) break
                    val catRes = RezkaService.testMirrorWithCatalog(cand)
                    if (catRes.isSuccess) {
                        val items = catRes.getOrNull()
                        if (!items.isNullOrEmpty()) {
                            firstCatalogOnlyMirror = cand
                            firstCatalogOnlyItems = items
                            break
                        }
                    }
                }
            }

            if (!isActive) return@launch

            val targetMirror = selectedWorkingMirror ?: firstCatalogOnlyMirror
            val targetItems = selectedCatalogItems ?: firstCatalogOnlyItems

            if (targetMirror != null && targetItems != null) {
                delay(150)
                withContext(Dispatchers.Main) {
                    RezkaService.setMirror(targetMirror)
                    RezkaService.markFirstLaunchAuditDone()
                    FirebaseSyncManager.onSettingsUpdated(mirror = targetMirror)

                    loadedMap.clear()
                    targetItems.forEach { loadedMap[it.id] = it }
                    _catalogState.value = CatalogState.Success(loadedMap.values.toList())

                    val dynamicGenres = RezkaService.getGenresForCategory(_currentType.value)
                    if (dynamicGenres.isNotEmpty()) {
                        _genresList.value = dynamicGenres
                    }

                    _mirrorAuditState.value = MirrorAuditUiState.Idle
                }
            } else {
                withContext(Dispatchers.Main) {
                    if (isFirstLaunch) {
                        RezkaService.markFirstLaunchAuditDone()
                    }
                    val isClockDesync = NetworkSecurityEngine.isSystemClockDesynchronized()
                    val errorMessage = if (isClockDesync) {
                        "На телевизоре сбиты дата и время (рассинхронизация системных часов).\n\n" +
                        "Из-за этого защищенное подключение к зеркалам отклоняется системой.\n" +
                        "Откройте «Настройки ТВ» -> «Дата и время» и включите «Использовать время сети» или установите актуальную дату."
                    } else {
                        "Не найдено ни одного работающего зеркала... :(\n" +
                        "Проверьте доступ в интернет на телевизоре или укажите рабочий адрес зеркала в настройках."
                    }
                    _mirrorAuditState.value = MirrorAuditUiState.Failed(errorMessage)
                }
            }
        }
    }

    /**
     * Перезапускает процедуру аудита зеркал.
     */
    fun retryMirrorAudit() {
        startMirrorAudit(isFirstLaunch = isFirstLaunchAuditSession)
    }

    /**
     * Прерывает аудит зеркал.
     * При первом запуске прерывает процесс и открывает каталог с основным зеркалом, как обычно.
     */
    fun cancelMirrorAudit() {
        auditJob?.cancel()
        val wasFirstLaunch = isFirstLaunchAuditSession
        _mirrorAuditState.value = MirrorAuditUiState.Idle

        if (wasFirstLaunch) {
            RezkaService.markFirstLaunchAuditDone()
            RezkaService.resetMirrorToDefault()
            val defType = RezkaService.defaultCatalogType.value
            val defSection = RezkaService.defaultCatalogSection.value
            val defGenre = RezkaService.defaultCatalogGenre.value
            val defCountry = RezkaService.defaultCatalogCountry.value
            _currentCountry.value = defCountry
            _currentGenre.value = defGenre
            loadCatalog(defType, defSection, defGenre, forceRefresh = true)
            if (defCountry.isNotEmpty()) {
                _isEndReached.value = false
                prefetchForCountryFilter(defCountry)
            }
        }
    }

    fun dismissMirrorAudit() {
        auditJob?.cancel()
        val wasFirstLaunch = isFirstLaunchAuditSession
        _mirrorAuditState.value = MirrorAuditUiState.Idle
        // Если аудит первого запуска закрыт без выбора — считаем его выполненным,
        // чтобы он не перезапускался при каждом следующем холодном старте
        // (иначе он мог в любой момент заново сменить зеркало).
        if (wasFirstLaunch) {
            RezkaService.markFirstLaunchAuditDone()
        }
    }

    companion object {
        fun parseEpisodeNumber(epStr: String): Int {
            return Regex("""\d+""").find(epStr)?.value?.toIntOrNull() ?: 1
        }

        fun getSeriesOrderWeight(item: WatchHistoryEntity): Long {
            val s = item.season.coerceAtLeast(1)
            val epNum = parseEpisodeNumber(item.episode).coerceAtLeast(1)
            return s.toLong() * 100_000L + epNum.toLong()
        }

        /**
         * Высокопроизводительный движок вычисления наиболее актуальной серии просмотра.
         * Честно и динамически отражает то, что пользователь смотрел в последний раз (last-watched).
         * Если пользователь ушёл смотреть прошлые серии — последняя просмотренная серия мгновенно становится актуальной.
         */
        fun resolveLatestWatchHistory(items: List<WatchHistoryEntity>): WatchHistoryEntity {
            if (items.isEmpty()) throw NoSuchElementException("History items list is empty")
            if (items.size == 1) return items[0]

            return items.maxWithOrNull(
                compareBy<WatchHistoryEntity> { it.timestamp }
                    .thenBy { it.progressMs }
            ) ?: items.first()
        }

        /**
         * Проверяет, осталось ли менее 5% хронометража и прошло ли более 24 часов (суток) с момента просмотра.
         */
        fun isAutoWatchedRuleMet(
            progressMs: Long,
            durationMs: Long,
            timestamp: Long,
            now: Long = System.currentTimeMillis()
        ): Boolean {
            if (durationMs <= 0L) return false
            val remainingMs = durationMs - progressMs
            val remainingFraction = remainingMs.toFloat() / durationMs.toFloat()
            val isLessThan5PercentRemaining = remainingFraction in 0f..0.05f || progressMs >= durationMs
            val is24HoursPassed = (now - timestamp) >= 24 * 60 * 60 * 1000L // 86,400,000 ms
            return isLessThan5PercentRemaining && is24HoursPassed
        }

        /**
         * Высокопроизводительный движок вычисления прогресса сериала по последней просмотренной серии.
         * Учитывает фактическое распределение серий по сезонам, сквозной номер серии из общего числа,
         * прогресс текущей серии, правило 24ч + <5% и ручные отметки.
         */
        fun calculateSeriesProgress(
            latest: WatchHistoryEntity,
            items: List<WatchHistoryEntity>,
            now: Long = System.currentTimeMillis()
        ): SeriesProgressCalculation {
            val latestSeason = latest.season.coerceAtLeast(1)
            val rawEpNum = parseEpisodeNumber(latest.episode)
            val latestEpNumber = if (rawEpNum in 1..2500) rawEpNum else 1

            val rawStoredTotalEpisodes = items.mapNotNull { it.totalEpisodes.takeIf { ep -> ep in 1..2500 } }.maxOrNull() ?: 0
            val storedTotalEpisodes = if (rawStoredTotalEpisodes > 2500) 0 else rawStoredTotalEpisodes

            // Точный сквозной порядковый номер серии (файла)
            val absoluteEpisodeIndex = if (latest.episodeIndex > 0) {
                latest.episodeIndex
            } else {
                val priorEpisodesFromHistory = if (latestSeason > 1) {
                    (1 until latestSeason).sumOf { s ->
                        items.filter { it.season == s }.map { it.episode }.distinct().size
                    }
                } else 0
                (priorEpisodesFromHistory + latestEpNumber).coerceAtLeast(1)
            }.coerceAtLeast(1)

            val totalEpisodesCount = maxOf(storedTotalEpisodes, latest.totalEpisodes, absoluteEpisodeIndex, 1)
            val isLastEpisode = absoluteEpisodeIndex >= totalEpisodesCount

            // Завершена ли серия до конца (окончание видео / последние 20 секунд / >= 98%):
            val isCompletedToEnd = latest.durationMs > 0L && (
                latest.progressMs >= latest.durationMs ||
                (latest.durationMs - latest.progressMs) <= 20_000L ||
                (latest.progressMs.toDouble() / latest.durationMs.toDouble()) >= 0.98
            )

            // Правило автозавершения: осталось менее 5% и прошло не менее 24 часов:
            val isLatestEpAutoWatched = isAutoWatchedRuleMet(latest.progressMs, latest.durationMs, latest.timestamp, now)

            // Полностью завершенным сериал считается при ручной отметке "Просмотрено" или если последняя серия завершена
            val isFullyWatched = latest.isFullyWatched || (isLastEpisode && (isCompletedToEnd || isLatestEpAutoWatched))

            val watchedEpisodesCount: Int
            val totalProgressFraction: Float

            if (isFullyWatched) {
                watchedEpisodesCount = totalEpisodesCount
                totalProgressFraction = 1.0f
            } else {
                val currentEpProgress = if (latest.durationMs > 0L) {
                    (latest.progressMs.toDouble() / latest.durationMs.toDouble()).coerceIn(0.0, 1.0)
                } else 0.0

                val isCurrentEpFinished = currentEpProgress >= 0.95 || isCompletedToEnd

                watchedEpisodesCount = if (isCurrentEpFinished) {
                    absoluteEpisodeIndex.coerceIn(0, totalEpisodesCount)
                } else {
                    (absoluteEpisodeIndex - 1).coerceIn(0, totalEpisodesCount - 1)
                }

                val rawFraction = ((absoluteEpisodeIndex - 1).toDouble() + currentEpProgress) / totalEpisodesCount.toDouble()
                totalProgressFraction = rawFraction.coerceIn(0.0, 0.99).toFloat()
            }

            return SeriesProgressCalculation(
                absoluteEpisodeIndex = absoluteEpisodeIndex,
                watchedEpisodesCount = watchedEpisodesCount,
                totalEpisodesCount = totalEpisodesCount,
                totalProgressFraction = totalProgressFraction,
                isFullyWatched = isFullyWatched
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        FirebaseSyncManager.searchHistoryProvider = null
        FirebaseSyncManager.onSearchHistorySynced = null
        catalogJob?.cancel()
        paginationJob?.cancel()
        searchJob?.cancel()
        auditJob?.cancel()
        countryPrefetchJob?.cancel()
        checkHistoryJob?.cancel()
        commentsJob?.cancel()
    }
}

