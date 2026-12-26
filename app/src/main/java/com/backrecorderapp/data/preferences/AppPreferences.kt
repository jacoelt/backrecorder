package com.backrecorderapp.data.preferences

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.backrecorderapp.di.AppPreferencesDataStore
import com.backrecorderapp.util.retryIndefinitely
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

enum class CloudUploadMode {
    OFF, WIFI_ONLY, ALWAYS_ON
}

/**
 * How the last recording ended (#239). Distinct from `wasRecordingBeforeShutdown`, which a failed
 * start clears so crash recovery does not repeat it: that flag says whether to restart, this one
 * says whether the user chose to stop.
 */
enum class RecordingStopReason {
    /** The user stopped it, from the app or the notification. */
    USER,

    /**
     * Anything else. Written when recording starts, so a kill that never reaches a stop path
     * leaves it here too.
     */
    UNEXPECTED
}

@Singleton
class AppPreferences @Inject constructor(
    @AppPreferencesDataStore private val dataStore: DataStore<Preferences>
) {
    companion object {
        private const val TAG = "AppPreferences"
        private val KEY_DISCLAIMER_ACCEPTED = booleanPreferencesKey("disclaimer_accepted")
        private val KEY_CLOUD_UPLOAD_MODE = stringPreferencesKey("cloud_upload_mode")
        private val KEY_WAS_RECORDING_BEFORE_SHUTDOWN = booleanPreferencesKey("was_recording")
        private val KEY_DRIVE_DISCONNECTED = booleanPreferencesKey("drive_disconnected")
        private val KEY_PENDING_RECOVERY_FOLDER = stringPreferencesKey("pending_recovery_folder")
        private val KEY_DRIVE_ACCOUNT_ID = stringPreferencesKey("drive_account_id")
        private val KEY_DRIVE_ACCOUNT_EMAIL = stringPreferencesKey("drive_account_email")
        private val KEY_PRIVACY_CHOICES_MADE = booleanPreferencesKey("privacy_choices_made")
        private val KEY_DIAGNOSTICS_CONSENT = booleanPreferencesKey("diagnostics_consent")
        private val KEY_KEEP_ALIVE_TIP = stringPreferencesKey("keep_alive_tip")
        private val KEY_RECORDING_STOP_REASON = stringPreferencesKey("recording_stop_reason")
        private val KEY_EXPIRY_WARNING_POSTED = booleanPreferencesKey("expiry_warning_posted")
        private const val KEEP_ALIVE_TIP_DUE = "due"
        private const val KEEP_ALIVE_TIP_DONE = "done"
    }

    /**
     * A preference that reads as [fallback] while the file is unreadable, instead of throwing into
     * a view model's or the application scope's launch, which has no handler (#213).
     *
     * Only for a value whose fallback is harmless. The others stay bare on purpose: no Drive
     * account would unpin uploads from theirs, no recovery folder would scatter a move across
     * several, and [ConsentRepository] degrades consent itself.
     *
     * The fallback is skipped once a value has been read: a disclaimer turning "not accepted"
     * mid-session would throw the user out of the screen they are on.
     */
    private fun <T> readOr(fallback: T, transform: (Preferences) -> T): Flow<T> = flow {
        var hasRead = false
        emitAll(
            dataStore.data
                .onEach { hasRead = true }
                .map(transform)
                .retryIndefinitely(
                    retryable = { it is IOException },
                    onPersistentFailure = { e ->
                        Log.e(TAG, "Could not read the app preferences", e)
                        if (!hasRead) emit(fallback)
                    }
                )
        )
    }

    /**
     * The one-time keep-alive tip (#161): raised by the first recording start, until answered.
     * Stored as absent / due / done rather than a boolean: absent and done must stay distinct, or
     * [raiseKeepAliveTipOnce] would re-raise an answered tip on the next start.
     */
    val keepAliveTipVisible: Flow<Boolean> =
        readOr(false) { it[KEY_KEEP_ALIVE_TIP] == KEEP_ALIVE_TIP_DUE }

    suspend fun raiseKeepAliveTipOnce() {
        dataStore.edit {
            if (it[KEY_KEEP_ALIVE_TIP] == null) it[KEY_KEEP_ALIVE_TIP] = KEEP_ALIVE_TIP_DUE
        }
    }

    suspend fun setKeepAliveTipAnswered() {
        dataStore.edit { it[KEY_KEEP_ALIVE_TIP] = KEEP_ALIVE_TIP_DONE }
    }

    val disclaimerAccepted: Flow<Boolean> =
        readOr(false) { it[KEY_DISCLAIMER_ACCEPTED] ?: false }

    val cloudUploadMode: Flow<CloudUploadMode> =
        readOr(CloudUploadMode.OFF) {
            val value = it[KEY_CLOUD_UPLOAD_MODE] ?: CloudUploadMode.OFF.name
            CloudUploadMode.valueOf(value)
        }

    /**
     * Falls back at once rather than through [readOr]: `BootReceiver` blocks the main thread on
     * this, and waiting out the retries there would be an ANR.
     */
    val wasRecordingBeforeShutdown: Flow<Boolean> = dataStore.data
        .map { it[KEY_WAS_RECORDING_BEFORE_SHUTDOWN] ?: false }
        .catch { e ->
            if (e !is IOException) throw e
            Log.e(TAG, "Could not read the crash-recovery flag", e)
            emit(false)
        }

    /**
     * Set when the user explicitly disconnects Drive. The OAuth grant can outlive a
     * disconnect (the revocation is best effort), so without this a silent restoreSession()
     * would reconnect the account on the next launch or the next visit to Settings. An
     * unreadable file reads as disconnected for the same reason.
     */
    val driveDisconnected: Flow<Boolean> =
        readOr(true) { it[KEY_DRIVE_DISCONNECTED] ?: false }

    /**
     * The recovery folder an in-progress move is filling. Survives process death so a resumed
     * move lands in the same folder instead of scattering one session across several.
     */
    val pendingRecoveryFolder: Flow<String?> = dataStore.data
        .map { it[KEY_PENDING_RECOVERY_FOLDER] }

    /**
     * Drive `permissionId` of the account the uploads belong to - the account the grant is
     * pinned to. Stable across email changes, unlike the address, which is why the id and not
     * the address is what a re-authorization is checked against.
     */
    val driveAccountId: Flow<String?> = dataStore.data
        .map { it[KEY_DRIVE_ACCOUNT_ID] }

    /**
     * Address of that same account, used to pin the authorization request so Play Services
     * resolves the original account rather than whichever one it considers current.
     */
    val driveAccountEmail: Flow<String?> = dataStore.data
        .map { it[KEY_DRIVE_ACCOUNT_EMAIL] }

    /** Whether the first-launch privacy step has been answered, either way. */
    val privacyChoicesMade: Flow<Boolean> =
        readOr(false) { it[KEY_PRIVACY_CHOICES_MADE] ?: false }

    val diagnosticsConsent: Flow<Boolean> = dataStore.data
        .map { it[KEY_DIAGNOSTICS_CONSENT] ?: false }

    suspend fun setDisclaimerAccepted(accepted: Boolean) {
        dataStore.edit { it[KEY_DISCLAIMER_ACCEPTED] = accepted }
    }

    /** One edit, so the step is never recorded as answered without the answers themselves. */
    suspend fun setPrivacyChoices(diagnostics: Boolean) {
        dataStore.edit {
            it[KEY_DIAGNOSTICS_CONSENT] = diagnostics
            it[KEY_PRIVACY_CHOICES_MADE] = true
        }
    }

    suspend fun setPrivacyChoicesMade(made: Boolean) {
        dataStore.edit { it[KEY_PRIVACY_CHOICES_MADE] = made }
    }

    suspend fun setDiagnosticsConsent(consent: Boolean) {
        dataStore.edit { it[KEY_DIAGNOSTICS_CONSENT] = consent }
    }

    suspend fun setCloudUploadMode(mode: CloudUploadMode) {
        dataStore.edit { it[KEY_CLOUD_UPLOAD_MODE] = mode.name }
    }

    suspend fun setWasRecordingBeforeShutdown(wasRecording: Boolean) {
        dataStore.edit { it[KEY_WAS_RECORDING_BEFORE_SHUTDOWN] = wasRecording }
    }

    /** Null before the first recording of this install. */
    val recordingStopReason: Flow<RecordingStopReason?> = dataStore.data
        .map { prefs ->
            prefs[KEY_RECORDING_STOP_REASON]?.let { stored ->
                RecordingStopReason.entries.firstOrNull { it.name == stored }
            }
        }

    /** Whether the one expiry warning for the last unexpected stop has gone out. */
    val expiryWarningPosted: Flow<Boolean> = dataStore.data
        .map { it[KEY_EXPIRY_WARNING_POSTED] ?: false }

    /** One edit: a new session is unexpected until a stop says otherwise, and not yet warned about. */
    suspend fun markRecordingStarted() {
        dataStore.edit {
            it[KEY_RECORDING_STOP_REASON] = RecordingStopReason.UNEXPECTED.name
            it[KEY_EXPIRY_WARNING_POSTED] = false
        }
    }

    suspend fun setRecordingStopReason(reason: RecordingStopReason) {
        dataStore.edit { it[KEY_RECORDING_STOP_REASON] = reason.name }
    }

    suspend fun setExpiryWarningPosted() {
        dataStore.edit { it[KEY_EXPIRY_WARNING_POSTED] = true }
    }

    suspend fun setDriveDisconnected(disconnected: Boolean) {
        dataStore.edit { it[KEY_DRIVE_DISCONNECTED] = disconnected }
    }

    /** Records - or, with a null id, forgets - the account Drive uploads are pinned to. */
    suspend fun setDriveAccount(accountId: String?, email: String?) {
        dataStore.edit {
            if (accountId == null) {
                it.remove(KEY_DRIVE_ACCOUNT_ID)
                it.remove(KEY_DRIVE_ACCOUNT_EMAIL)
            } else {
                it[KEY_DRIVE_ACCOUNT_ID] = accountId
                if (email == null) {
                    it.remove(KEY_DRIVE_ACCOUNT_EMAIL)
                } else {
                    it[KEY_DRIVE_ACCOUNT_EMAIL] = email
                }
            }
        }
    }

    suspend fun setPendingRecoveryFolder(name: String?) {
        dataStore.edit {
            if (name == null) {
                it.remove(KEY_PENDING_RECOVERY_FOLDER)
            } else {
                it[KEY_PENDING_RECOVERY_FOLDER] = name
            }
        }
    }
}
