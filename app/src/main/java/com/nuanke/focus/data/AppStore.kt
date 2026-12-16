package com.nuanke.focus.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.time.LocalDate
import com.nuanke.focus.diagnostics.ServiceDiagnostics
import com.nuanke.focus.domain.DailyDurations
import com.nuanke.focus.domain.TimeMath
import com.nuanke.focus.focus.FocusPeriod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.nuankeDataStore by preferencesDataStore(name = "nuanke_local")

data class StoreSnapshot(
    val rules: List<AppRule>,
    val archive: StatsArchive,
    val focus: FocusState,
    val runtime: RuntimeState,
)

class AppStore internal constructor(
    context: Context,
    private val dataStore: DataStore<Preferences>,
    private val writer: CoroutineScope,
) {
    constructor(context: Context) : this(
        context, context.applicationContext.nuankeDataStore, CoroutineScope(SupervisorJob() + Dispatchers.IO)
    )

    private val context = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true }
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        writer.launch {
            for (operation in writes) {
                try { operation() } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    ServiceDiagnostics.error(this@AppStore.context, "保存本机记录", error)
                }
            }
        }
    }

    /** Process-lifetime queue: service teardown cannot cancel an accepted write. */
    fun enqueue(operation: suspend () -> Unit) { check(writes.trySend(operation).isSuccess) }

    private val preferences = dataStore.data.retryWhen { cause, _ ->
        if (cause is Exception && cause !is CancellationException) {
            ServiceDiagnostics.error(this@AppStore.context, "读取本机记录", cause)
            delay(3_000)
            true
        } else false
    }.shareIn(writer, SharingStarted.Eagerly, replay = 1)

    // Decode each changed value once on IO, even when the guard and several pages are observing.
    val snapshots: Flow<StoreSnapshot> = preferences.map { values ->
        StoreSnapshot(
            decode(values[Keys.rules], emptyList()),
            decode(values[Keys.stats], StatsArchive()),
            decode(values[Keys.focus], FocusState()),
            decode(values[Keys.runtime], RuntimeState()),
        )
    }.shareIn(writer, SharingStarted.Eagerly, replay = 1)

    private object Keys {
        val rules = stringPreferencesKey("rules")
        val stats = stringPreferencesKey("stats")
        val focus = stringPreferencesKey("focus")
        val runtime = stringPreferencesKey("runtime")
    }

    val rules: Flow<List<AppRule>> = snapshots.map { it.rules }.distinctUntilChanged()
    val statsArchive: Flow<StatsArchive> = snapshots.map { it.archive }.distinctUntilChanged()

    val todayStats: Flow<DayStats> = combine(statsArchive, flow {
        while (true) {
            val now = System.currentTimeMillis()
            emit(LocalDate.now().toString())
            delay((TimeMath.nextMidnightEpochMillis(now) - now).coerceIn(1, 60_000))
        }
    }.distinctUntilChanged()) { archive, today ->
        archive.days.firstOrNull { it.date == today } ?: DayStats(today)
    }.distinctUntilChanged()

    val focusState: Flow<FocusState> = snapshots.map { it.focus }.distinctUntilChanged()

    /** Commands read the authoritative transaction state, never a possibly lagging UI replay. */
    suspend fun currentFocusState(): FocusState =
        decode(dataStore.data.first()[Keys.focus], FocusState())

    val runtimeState: Flow<RuntimeState> = snapshots.map { it.runtime }.distinctUntilChanged()

    suspend fun upsertRule(rule: AppRule) {
        dataStore.edit { preferences ->
            val current: List<AppRule> = decode(preferences[Keys.rules], emptyList())
            if (!rule.enabled || !rule.hasSameLimits(current.firstOrNull { it.packageName == rule.packageName })) {
                preferences.replaceCooldown(rule.packageName, null)
            }
            val updated = current.filterNot { it.packageName == rule.packageName } + rule
            preferences[Keys.rules] = json.encodeToString(updated.sortedBy { it.appLabel })
        }
    }

    suspend fun deleteRule(packageName: String) {
        dataStore.edit { preferences ->
            val current: List<AppRule> = decode(preferences[Keys.rules], emptyList())
            preferences[Keys.rules] = json.encodeToString(current.filterNot { it.packageName == packageName })
            preferences.replaceCooldown(packageName, null)
        }
    }

    suspend fun addAppUsage(packageName: String, elapsedMillis: Long, endEpochMillis: Long = System.currentTimeMillis()) {
        if (elapsedMillis <= 0) return
        dataStore.edit { preferences ->
            var archive: StatsArchive = decode(preferences[Keys.stats], StatsArchive())
            DailyDurations.split(endEpochMillis, elapsedMillis).forEach { (date, duration) ->
                archive = archive.updateDay(date) { day ->
                    day.copy(appUsageMillis = day.appUsageMillis + (packageName to ((day.appUsageMillis[packageName] ?: 0) + duration)))
                }
            }
            preferences[Keys.stats] = json.encodeToString(archive)
        }
    }

    /** Commit statistics and timer state together; repeated transitions are idempotent. */
    suspend fun commitFocus(expected: FocusState, next: FocusState, periods: List<FocusPeriod>): Boolean {
        var accepted = false
        dataStore.edit { values ->
            val stored: FocusState = decode(values[Keys.focus], FocusState())
            if (stored != expected) return@edit
            var archive: StatsArchive = decode(values[Keys.stats], StatsArchive())
            for (period in periods) {
                DailyDurations.split(period.end, period.millis).forEach { (date, millis) ->
                    archive = archive.updateDay(date) { it.copy(focusMillis = it.focusMillis + millis) }
                }
                if (period.completed) {
                    val date = java.time.Instant.ofEpochMilli((period.end - 1).coerceAtLeast(0))
                        .atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
                    archive = archive.updateDay(date) { it.copy(focusCompletions = it.focusCompletions + 1) }
                }
            }
            if (periods.isNotEmpty()) values[Keys.stats] = json.encodeToString(archive)
            values[Keys.focus] = json.encodeToString(next)
            accepted = true
        }
        return accepted
    }

    suspend fun setFocusState(state: FocusState) {
        dataStore.edit { it[Keys.focus] = json.encodeToString(state) }
    }

    /** A queued overlay write must not reinstate a cooldown for a changed or removed rule. */
    suspend fun recordBlock(rule: AppRule, date: String, sessionUntil: Long?) {
        dataStore.edit { values ->
            val archive: StatsArchive = decode(values[Keys.stats], StatsArchive())
            values[Keys.stats] = json.encodeToString(archive.updateDay(date) {
                it.copy(blockedAttempts = it.blockedAttempts + 1)
            })
            if (sessionUntil != null) {
                val rules: List<AppRule> = decode(values[Keys.rules], emptyList())
                if (rule.enabled && rules.any { rule.hasSameLimits(it) }) {
                    values.replaceCooldown(rule.packageName, sessionUntil)
                }
            }
        }
    }

    private fun MutablePreferences.replaceCooldown(packageName: String, until: Long?) {
        val previous: RuntimeState = decode(this[Keys.runtime], RuntimeState())
        val now = System.currentTimeMillis()
        val retained = previous.cooldowns.filter { it.packageName != packageName && it.untilEpochMillis > now }
        val updated = if (until != null && until > now) retained + Cooldown(packageName, until) else retained
        if (updated != previous.cooldowns) this[Keys.runtime] = json.encodeToString(RuntimeState(updated))
    }

    private inline fun <reified T> decode(raw: String?, fallback: T): T =
        if (raw.isNullOrBlank()) fallback else runCatching { json.decodeFromString<T>(raw) }.getOrDefault(fallback)
}

private fun StatsArchive.updateDay(date: String, transform: (DayStats) -> DayStats): StatsArchive = StatsArchive(
    (days.filterNot { it.date == date } + transform(days.firstOrNull { it.date == date } ?: DayStats(date)))
        .sortedByDescending(DayStats::date).take(90),
)
