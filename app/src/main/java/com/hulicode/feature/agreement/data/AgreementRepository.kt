package com.hulicode.feature.agreement.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hulicode.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.agreementDataStore by preferencesDataStore(
    name = "agreement_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

// 当前协议版本：条款实质更新时递增，老用户会被重新征求同意。
// 旧版只存布尔，视为已同意版本 1。
private const val CURRENT_AGREEMENT_VERSION = 1
private const val CURRENT_MUST_READ_VERSION = 1

@Singleton
class AgreementRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        val ACCEPTED_KEY = booleanPreferencesKey("agreement_accepted")
        val ACCEPTED_VERSION_KEY = intPreferencesKey("agreement_accepted_version")
        val MUST_READ_ACKNOWLEDGED_KEY = booleanPreferencesKey("must_read_acknowledged")
        val MUST_READ_VERSION_KEY = intPreferencesKey("must_read_acknowledged_version")
    }

    val acceptedFlow: Flow<Boolean> =
        context.agreementDataStore.data.map { prefs ->
            val version = prefs[ACCEPTED_VERSION_KEY]
                ?: if (prefs[ACCEPTED_KEY] == true) 1 else 0
            version >= CURRENT_AGREEMENT_VERSION
        }

    val mustReadAcknowledgedFlow: Flow<Boolean> =
        context.agreementDataStore.data.map { prefs ->
            val version = prefs[MUST_READ_VERSION_KEY]
                ?: if (prefs[MUST_READ_ACKNOWLEDGED_KEY] == true) 1 else 0
            version >= CURRENT_MUST_READ_VERSION
        }

    suspend fun accept() {
        context.agreementDataStore.edit {
            it[ACCEPTED_KEY] = true
            it[ACCEPTED_VERSION_KEY] = CURRENT_AGREEMENT_VERSION
        }
    }

    suspend fun acknowledgeMustRead() {
        context.agreementDataStore.edit {
            it[MUST_READ_ACKNOWLEDGED_KEY] = true
            it[MUST_READ_VERSION_KEY] = CURRENT_MUST_READ_VERSION
        }
    }
}
