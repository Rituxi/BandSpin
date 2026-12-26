package com.bandspin.relay.ledger

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.bandspin.relay.state.StateProgress
import com.bandspin.relay.token.ConnectionTokenCodec
import com.bandspin.relay.token.ParsedConnectionToken
import com.bettermifitness.sync.data.localstore.LocalEraseListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Delivery state belongs to one source account and one revision of its destination. */
@Serializable
data class AccountRelay(
    val rawConnectionToken: String = "",
    val tokenOnboardingCompleted: Boolean = false,
    val revision: Long = 0,
    val lastAggregatedDays: Int = 0,
    val lastRelayError: String? = null,
    val delivered: Map<String, String> = emptyMap(),
    val pendingDates: Set<String> = emptySet(),
    val state: StateProgress? = null,
    val requiresReconnect: Boolean = false,
) {
    val parsedToken: ParsedConnectionToken? get() = ConnectionTokenCodec.parse(rawConnectionToken)
    val isRemoteEndpointConfigured: Boolean get() = state != null || parsedToken is ParsedConnectionToken.RemoteEndpoint
}

data class RelaySettingsSnapshot(
    val accountId: String?,
    val account: AccountRelay,
    val tileAdded: Boolean,
)

@Serializable
data class PersistedRelayData(
    val useLegacyUi: Boolean = false,
    val tileAdded: Boolean = false,
    val accounts: Map<String, AccountRelay> = emptyMap(),
    val previouslySkipped: Boolean = false,
) {
    fun account(id: String?): AccountRelay =
        accounts[id] ?: AccountRelay(tokenOnboardingCompleted = previouslySkipped)

    fun settingsFor(accountId: String?) = RelaySettingsSnapshot(accountId, account(accountId), tileAdded)
}

interface RelayLedgerBackend {
    val stateFlow: Flow<PersistedRelayData>
    suspend fun updateData(transform: (PersistedRelayData) -> PersistedRelayData)
}

/** This DataStore file is dedicated to the relay. Never guess which account owned a v1 URL. */
class DataStoreRelayLedgerBackend(private val dataStore: DataStore<Preferences>) : RelayLedgerBackend {
    private val json = Json { ignoreUnknownKeys = true }
    private val stateKey = stringPreferencesKey("bandspin_relay_v2")

    private fun read(prefs: Preferences): PersistedRelayData {
        val stored = prefs[stateKey]
        if (stored != null) return json.decodeFromString(PersistedRelayData.serializer(), stored)
        val previousToken = prefs[stringPreferencesKey("bandspin_connection_token")]
        return PersistedRelayData(
            useLegacyUi = prefs[booleanPreferencesKey("bandspin_use_legacy_ui")] ?: false,
            tileAdded = prefs[booleanPreferencesKey("bandspin_tile_added")] ?: false,
            previouslySkipped = previousToken.isNullOrBlank() &&
                prefs[booleanPreferencesKey("bandspin_onboarding_done")] == true,
        )
    }

    override val stateFlow = dataStore.data.map(::read)

    override suspend fun updateData(transform: (PersistedRelayData) -> PersistedRelayData) {
        dataStore.edit { prefs ->
            val next = transform(read(prefs))
            if (prefs[stateKey] == null) prefs.clear()
            prefs[stateKey] = json.encodeToString(PersistedRelayData.serializer(), next)
        }
    }
}

class DeliveryLedgerStore(
    private val backend: RelayLedgerBackend,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : LocalEraseListener {
    val snapshot: StateFlow<PersistedRelayData?> = backend.stateFlow.stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun currentData(): PersistedRelayData = backend.stateFlow.first()

    suspend fun saveConnectionToken(accountId: String, rawToken: String) {
        val token = rawToken.trim()
        require(accountId.isNotBlank() && (token.isEmpty() || ConnectionTokenCodec.isValid(token)))
        backend.updateData { data ->
            val current = data.account(accountId)
            val next = if (current.rawConnectionToken == token && current.state == null && !current.requiresReconnect) {
                current.copy(tokenOnboardingCompleted = true)
            } else {
                AccountRelay(
                    rawConnectionToken = token,
                    tokenOnboardingCompleted = true,
                    revision = current.revision + 1,
                    lastAggregatedDays = current.lastAggregatedDays,
                )
            }
            data.copy(accounts = data.accounts + (accountId to next))
        }
    }

    // Local erasure must not become a batch of cloud withdrawals. Keep the sequence watermark.
    override suspend fun beforeLocalErase(accountId: String) {
        backend.updateData { data ->
            val current = data.accounts[accountId] ?: return@updateData data
            val next = current.copy(
                revision = current.revision + 1,
                lastAggregatedDays = 0,
                delivered = emptyMap(),
                pendingDates = emptySet(),
                state = current.state?.copy(
                    attempt = emptyMap(), queuedMetrics = emptyMap(), sentMetrics = emptyMap(),
                    events = emptyMap(), rejected = emptyMap(),
                    splitDates = emptySet(), batchLimit = StateProgress.MAX_DAYS, history = null,
                ),
            )
            data.copy(accounts = data.accounts + (accountId to next))
        }
    }

    suspend fun setUseLegacyUi(useLegacy: Boolean) {
        backend.updateData { it.copy(useLegacyUi = useLegacy) }
    }

    suspend fun setTileAdded(added: Boolean) {
        backend.updateData { it.copy(tileAdded = added) }
    }

    // Check within the DataStore transaction. This also fences A -> B -> A token changes.
    suspend fun updateIfCurrent(
        accountId: String,
        revision: Long,
        transform: (AccountRelay) -> AccountRelay,
    ): Boolean {
        var accepted = false
        backend.updateData { data ->
            val current = data.account(accountId)
            if (current.revision != revision) return@updateData data
            accepted = true
            data.copy(accounts = data.accounts + (accountId to transform(current)))
        }
        return accepted
    }
}
