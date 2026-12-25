package com.bandspin.relay.ledger

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.bandspin.relay.token.ConnectionTokenCodec
import com.bandspin.relay.token.ParsedConnectionToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * 投递配置与状态快照（供 iOS 27 HIG UI 与后台协调器响应式订阅）。
 */
data class RelaySettingsSnapshot(
    val ready: Boolean = false,
    val rawConnectionToken: String = "",
    val tokenOnboardingCompleted: Boolean = false,
    val useLegacyUi: Boolean = false,
    val tileAdded: Boolean = false,
    val lastAggregatedDays: Int = 0,
    val lastPendingDays: Int = 0,
    val lastDeliveredDays: Int = 0,
    val lastRelayEpochSec: Long = 0L,
    val lastRelayError: String? = null,
) {
    val parsedToken: ParsedConnectionToken?
        get() = ConnectionTokenCodec.parse(rawConnectionToken)

    val hasValidToken: Boolean
        get() = parsedToken != null

    val isRemoteEndpointConfigured: Boolean
        get() = parsedToken is ParsedConnectionToken.RemoteEndpoint
}

/**
 * 底层持久化抽象：生产环境使用独立 DataStore 文件，单元测试使用内存后端。
 */
interface RelayLedgerBackend {
    val stateFlow: Flow<PersistedRelayData>
    suspend fun updateData(transform: (PersistedRelayData) -> PersistedRelayData)
}

@Serializable
data class PersistedRelayData(
    val rawConnectionToken: String = "",
    val tokenOnboardingCompleted: Boolean = false,
    val useLegacyUi: Boolean = false,
    val tileAdded: Boolean = false,
    val lastAggregatedDays: Int = 0,
    val lastPendingDays: Int = 0,
    val lastDeliveredDays: Int = 0,
    val lastRelayEpochSec: Long = 0L,
    val lastRelayError: String? = null,
    /** `accountId -> (date -> contentSha256)`，严格按小米账号隔离每日已投递摘要。 */
    val accountHashes: Map<String, Map<String, String>> = emptyMap(),
)

/**
 * 内存持久化后端（用于单元测试）。
 */
class InMemoryRelayLedgerBackend(
    initial: PersistedRelayData = PersistedRelayData(),
) : RelayLedgerBackend {
    private val mutex = Mutex()
    private val state = MutableStateFlow(initial)
    override val stateFlow: Flow<PersistedRelayData> = state

    override suspend fun updateData(transform: (PersistedRelayData) -> PersistedRelayData) {
        mutex.withLock {
            state.update(transform)
        }
    }
}

/**
 * DataStore 持久化后端（独立文件 `bandspin_relay_prefs.preferences_pb`，与上游偏好完全隔离）。
 */
class DataStoreRelayLedgerBackend(
    private val dataStore: DataStore<Preferences>,
) : RelayLedgerBackend {

    private val ledgerJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    private val accountHashesSerializer = MapSerializer(
        String.serializer(),
        MapSerializer(String.serializer(), String.serializer()),
    )

    override val stateFlow: Flow<PersistedRelayData> = dataStore.data.map { prefs ->
        val hashesRaw = prefs[KEY_ACCOUNT_HASHES_JSON]
        val parsedHashes = if (hashesRaw.isNullOrBlank()) {
            emptyMap()
        } else {
            runCatching {
                ledgerJson.decodeFromString(accountHashesSerializer, hashesRaw)
            }.getOrDefault(emptyMap())
        }
        PersistedRelayData(
            rawConnectionToken = prefs[KEY_CONNECTION_TOKEN].orEmpty(),
            tokenOnboardingCompleted = prefs[KEY_ONBOARDING_DONE] ?: false,
            useLegacyUi = prefs[KEY_USE_LEGACY_UI] ?: false,
            tileAdded = prefs[KEY_TILE_ADDED] ?: false,
            lastAggregatedDays = prefs[KEY_LAST_AGGREGATED_DAYS] ?: 0,
            lastPendingDays = prefs[KEY_LAST_PENDING_DAYS] ?: 0,
            lastDeliveredDays = prefs[KEY_LAST_DELIVERED_DAYS] ?: 0,
            lastRelayEpochSec = prefs[KEY_LAST_RELAY_SEC] ?: 0L,
            lastRelayError = prefs[KEY_LAST_RELAY_ERROR],
            accountHashes = parsedHashes,
        )
    }

    override suspend fun updateData(transform: (PersistedRelayData) -> PersistedRelayData) {
        dataStore.edit { prefs ->
            val current = PersistedRelayData(
                rawConnectionToken = prefs[KEY_CONNECTION_TOKEN].orEmpty(),
                tokenOnboardingCompleted = prefs[KEY_ONBOARDING_DONE] ?: false,
                useLegacyUi = prefs[KEY_USE_LEGACY_UI] ?: false,
                tileAdded = prefs[KEY_TILE_ADDED] ?: false,
                lastAggregatedDays = prefs[KEY_LAST_AGGREGATED_DAYS] ?: 0,
                lastPendingDays = prefs[KEY_LAST_PENDING_DAYS] ?: 0,
                lastDeliveredDays = prefs[KEY_LAST_DELIVERED_DAYS] ?: 0,
                lastRelayEpochSec = prefs[KEY_LAST_RELAY_SEC] ?: 0L,
                lastRelayError = prefs[KEY_LAST_RELAY_ERROR],
                accountHashes = prefs[KEY_ACCOUNT_HASHES_JSON]
                    ?.takeIf { it.isNotBlank() }
                    ?.let { raw ->
                        runCatching {
                            ledgerJson.decodeFromString(accountHashesSerializer, raw)
                        }.getOrDefault(emptyMap())
                    }
                    .orEmpty(),
            )
            val next = transform(current)
            prefs[KEY_CONNECTION_TOKEN] = next.rawConnectionToken
            prefs[KEY_ONBOARDING_DONE] = next.tokenOnboardingCompleted
            prefs[KEY_USE_LEGACY_UI] = next.useLegacyUi
            prefs[KEY_TILE_ADDED] = next.tileAdded
            prefs[KEY_LAST_AGGREGATED_DAYS] = next.lastAggregatedDays
            prefs[KEY_LAST_PENDING_DAYS] = next.lastPendingDays
            prefs[KEY_LAST_DELIVERED_DAYS] = next.lastDeliveredDays
            prefs[KEY_LAST_RELAY_SEC] = next.lastRelayEpochSec
            if (next.lastRelayError.isNullOrBlank()) {
                prefs.remove(KEY_LAST_RELAY_ERROR)
            } else {
                prefs[KEY_LAST_RELAY_ERROR] = next.lastRelayError.take(300)
            }
            prefs[KEY_ACCOUNT_HASHES_JSON] = ledgerJson.encodeToString(
                accountHashesSerializer,
                next.accountHashes,
            )
        }
    }

    companion object {
        private val KEY_CONNECTION_TOKEN = stringPreferencesKey("bandspin_connection_token")
        private val KEY_ONBOARDING_DONE = booleanPreferencesKey("bandspin_onboarding_done")
        private val KEY_USE_LEGACY_UI = booleanPreferencesKey("bandspin_use_legacy_ui")
        private val KEY_TILE_ADDED = booleanPreferencesKey("bandspin_tile_added")
        private val KEY_LAST_AGGREGATED_DAYS = intPreferencesKey("bandspin_last_aggregated_days")
        private val KEY_LAST_PENDING_DAYS = intPreferencesKey("bandspin_last_pending_days")
        private val KEY_LAST_DELIVERED_DAYS = intPreferencesKey("bandspin_last_delivered_days")
        private val KEY_LAST_RELAY_SEC = longPreferencesKey("bandspin_last_relay_sec")
        private val KEY_LAST_RELAY_ERROR = stringPreferencesKey("bandspin_last_relay_error")
        private val KEY_ACCOUNT_HASHES_JSON = stringPreferencesKey("bandspin_account_hashes_json")
    }
}

/**
 * 每日增量投递账本与 BandSpin 专属配置仓库。
 *
 * 关键不变量：
 * 1. **账号隔离**：每个小米 `accountId` 拥有独立的 `date -> sha256` 已投递记录。
 * 2. **退出保留口令**：退出小米账号时不清空 [RelaySettingsSnapshot.rawConnectionToken]（严格对齐 UI 弹窗承诺）。
 * 3. **更换口令自动重传**：当用户更换为新的连接口令时，自动清空旧端点的已投递哈希表，确保新端点完整接收近期历史数据。
 */
class DeliveryLedgerStore(
    private val backend: RelayLedgerBackend,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    val snapshot: StateFlow<RelaySettingsSnapshot> = backend.stateFlow.map { data ->
        RelaySettingsSnapshot(
            ready = true,
            rawConnectionToken = data.rawConnectionToken,
            tokenOnboardingCompleted = data.tokenOnboardingCompleted,
            useLegacyUi = data.useLegacyUi,
            tileAdded = data.tileAdded,
            lastAggregatedDays = data.lastAggregatedDays,
            lastPendingDays = data.lastPendingDays,
            lastDeliveredDays = data.lastDeliveredDays,
            lastRelayEpochSec = data.lastRelayEpochSec,
            lastRelayError = data.lastRelayError,
        )
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = RelaySettingsSnapshot(),
    )

    suspend fun currentSettings(): RelaySettingsSnapshot {
        val data = backend.stateFlow.first()
        return RelaySettingsSnapshot(
            ready = true,
            rawConnectionToken = data.rawConnectionToken,
            tokenOnboardingCompleted = data.tokenOnboardingCompleted,
            useLegacyUi = data.useLegacyUi,
            tileAdded = data.tileAdded,
            lastAggregatedDays = data.lastAggregatedDays,
            lastPendingDays = data.lastPendingDays,
            lastDeliveredDays = data.lastDeliveredDays,
            lastRelayEpochSec = data.lastRelayEpochSec,
            lastRelayError = data.lastRelayError,
        )
    }

    /**
     * 保存新的连接口令；若目标口令发生实质变化，自动重置已投递哈希账本，触发向新端点的全窗口补发。
     */
    suspend fun saveConnectionToken(rawToken: String) {
        val trimmed = rawToken.trim()
        backend.updateData { current ->
            val changed = current.rawConnectionToken.trim() != trimmed
            current.copy(
                rawConnectionToken = trimmed,
                tokenOnboardingCompleted = true,
                accountHashes = if (changed) emptyMap() else current.accountHashes,
                lastDeliveredDays = if (changed) 0 else current.lastDeliveredDays,
                lastRelayError = if (changed) null else current.lastRelayError,
            )
        }
    }

    /** 允许用户在尚未部署云端时点击「稍后配置」直接进入同步主页。 */
    suspend fun markTokenOnboardingCompleted() {
        backend.updateData { current ->
            current.copy(tokenOnboardingCompleted = true)
        }
    }

    suspend fun setUseLegacyUi(useLegacy: Boolean) {
        backend.updateData { current ->
            current.copy(useLegacyUi = useLegacy)
        }
    }

    suspend fun setTileAdded(added: Boolean) {
        backend.updateData { current ->
            current.copy(tileAdded = added)
        }
    }

    suspend fun deliveredHashesForAccount(accountId: String): Map<String, String> {
        if (accountId.isBlank()) return emptyMap()
        return backend.stateFlow.first().accountHashes[accountId].orEmpty()
    }

    suspend fun recordLocalAggregation(
        aggregatedDays: Int,
        pendingDays: Int,
        epochSec: Long,
    ) {
        backend.updateData { current ->
            current.copy(
                lastAggregatedDays = aggregatedDays,
                lastPendingDays = pendingDays,
                lastRelayEpochSec = epochSec,
            )
        }
    }

    suspend fun recordDeliveredBatch(
        accountId: String,
        deliveredDateHashes: Map<String, String>,
        remainingPendingDays: Int,
        epochSec: Long,
        cumulativeDeliveredInRun: Int = deliveredDateHashes.size,
    ) {
        if (accountId.isBlank() || deliveredDateHashes.isEmpty()) return
        backend.updateData { current ->
            val existingForAccount = current.accountHashes[accountId].orEmpty()
            val mergedForAccount = trimOldestDays(existingForAccount + deliveredDateHashes)
            val updatedAccounts = current.accountHashes + (accountId to mergedForAccount)
            current.copy(
                accountHashes = updatedAccounts,
                lastDeliveredDays = cumulativeDeliveredInRun,
                lastPendingDays = remainingPendingDays.coerceAtLeast(0),
                lastRelayEpochSec = epochSec,
                lastRelayError = null,
            )
        }
    }

    suspend fun clearRelayErrorIfUpToDate(epochSec: Long) {
        backend.updateData { current ->
            if (current.lastRelayError == null) {
                current
            } else {
                current.copy(
                    lastPendingDays = 0,
                    lastRelayEpochSec = epochSec,
                    lastRelayError = null,
                )
            }
        }
    }

    suspend fun recordRelayFailure(
        errorMessage: String,
        pendingDays: Int,
        epochSec: Long,
    ) {
        backend.updateData { current ->
            current.copy(
                lastPendingDays = pendingDays,
                lastRelayEpochSec = epochSec,
                lastRelayError = errorMessage,
            )
        }
    }

    private fun trimOldestDays(hashes: Map<String, String>): Map<String, String> {
        if (hashes.size <= MAX_LEDGER_DAYS_PER_ACCOUNT) return hashes
        return hashes.entries
            .sortedByDescending { it.key }
            .take(MAX_LEDGER_DAYS_PER_ACCOUNT)
            .associate { it.key to it.value }
    }

    companion object {
        private const val MAX_LEDGER_DAYS_PER_ACCOUNT: Int = 1_500
    }
}
