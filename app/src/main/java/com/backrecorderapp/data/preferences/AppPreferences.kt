package com.backrecorderapp.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "app_preferences")

enum class CloudUploadMode {
    OFF, WIFI_ONLY, ALWAYS_ON
}

/**
 * What analytics reports as a first occurrence (#130). Kept here rather than derived from the
 * database, which a `pm clear` or a reinstall empties.
 */
enum class Milestone(internal val key: Preferences.Key<Boolean>) {
    RECORDING_STARTED(booleanPreferencesKey("milestone_recording_started")),
    RECORDING_SAVED(booleanPreferencesKey("milestone_recording_saved")),
    DRIVE_CONNECTED(booleanPreferencesKey("milestone_drive_connected"))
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
    @ApplicationContext private val context: Context
) {
    companion object {
        private val KEY_DISCLAIMER_ACCEPTED = booleanPreferencesKey("disclaimer_accepted")
        private val KEY_CLOUD_UPLOAD_MODE = stringPreferencesKey("cloud_upload_mode")
        private val KEY_WAS_RECORDING_BEFORE_SHUTDOWN = booleanPreferencesKey("was_recording")
        private val KEY_DRIVE_DISCONNECTED = booleanPreferencesKey("drive_disconnected")
        private val KEY_PENDING_RECOVERY_FOLDER = stringPreferencesKey("pending_recovery_folder")
        private val KEY_DRIVE_ACCOUNT_ID = stringPreferencesKey("drive_account_id")
        private val KEY_DRIVE_ACCOUNT_EMAIL = stringPreferencesKey("drive_account_email")
        private val KEY_PRIVACY_CHOICES_MADE = booleanPreferencesKey("privacy_choices_made")
        private val KEY_DIAGNOSTICS_CONSENT = booleanPreferencesKey("diagnostics_consent")
        private val KEY_MARKETING_CONSENT = booleanPreferencesKey("marketing_consent")
        private val KEY_KEEP_ALIVE_TIP = stringPreferencesKey("keep_alive_tip")
        private val KEY_RECORDING_STOP_REASON = stringPreferencesKey("recording_stop_reason")
        private val KEY_EXPIRY_WARNING_POSTED = booleanPreferencesKey("expiry_warning_posted")
        private const val KEEP_ALIVE_TIP_DUE = "due"
        private const val KEEP_ALIVE_TIP_DONE = "done"
    }

    /**
     * The one-time keep-alive tip (#161): raised by the first recording start, until answered.
     * Stored as absent / due / done rather than a boolean: absent and done must stay distinct, or
     * [raiseKeepAliveTipOnce] would re-raise an answered tip on the next start.
     */
    val keepAliveTipVisible: Flow<Boolean> = context.dataStore.data
        .map { it[KEY_KEEP_ALIVE_TIP] == KEEP_ALIVE_TIP_DUE }

    suspend fun raiseKeepAliveTipOnce() {
        context.dataStore.edit {
            if (it[KEY_KEEP_ALIVE_TIP] == null) it[KEY_KEEP_ALIVE_TIP] = KEEP_ALIVE_TIP_DUE
        }
    }

    suspend fun setKeepAliveTipAnswered() {
        context.dataStore.edit { it[KEY_KEEP_ALIVE_TIP] = KEEP_ALIVE_TIP_DONE }
    }

    val disclaimerAccepted: Flow<Boolean> = context.dataStore.data
        .map { it[KEY_DISCLAIMER_ACCEPTED] ?: false }

    val cloudUploadMode: Flow<CloudUploadMode> = context.dataStore.data
        .map {
            val value = it[KEY_CLOUD_UPLOAD_MODE] ?: CloudUploadMode.OFF.name
            CloudUploadMode.valueOf(value)
        }

    val wasRecordingBeforeShutdown: Flow<Boolean> = context.dataStore.data
        .map { it[KEY_WAS_RECORDING_BEFORE_SHUTDOWN] ?: false }

    /**
     * Set when the user explicitly disconnects Drive. The OAuth grant outlives sign-out, so
     * without this a silent restoreSession() would reconnect the account on the next launch or
     * the next visit to Settings.
     */
    val driveDisconnected: Flow<Boolean> = context.dataStore.data
        .map { it[KEY_DRIVE_DISCONNECTED] ?: false }

    /**
     * The recovery folder an in-progress move is filling. Survives process death so a resumed
     * move lands in the same folder instead of scattering one session across several.
     */
    val pendingRecoveryFolder: Flow<String?> = context.dataStore.data
        .map { it[KEY_PENDING_RECOVERY_FOLDER] }

    /**
     * Drive `permissionId` of the account the uploads belong to - the account the grant is
     * pinned to. Stable across email changes, unlike the address, which is why the id and not
     * the address is what a re-authorization is checked against.
     */
    val driveAccountId: Flow<String?> = context.dataStore.data
        .map { it[KEY_DRIVE_ACCOUNT_ID] }

    /**
     * Address of that same account, used to pin the authorization request so Play Services
     * resolves the original account rather than whichever one it considers current.
     */
    val driveAccountEmail: Flow<String?> = context.dataStore.data
        .map { it[KEY_DRIVE_ACCOUNT_EMAIL] }

    /** Whether the first-launch privacy step has been answered, either way. */
    val privacyChoicesMade: Flow<Boolean> = context.dataStore.data
        .map { it[KEY_PRIVACY_CHOICES_MADE] ?: false }

    val diagnosticsConsent: Flow<Boolean> = context.dataStore.data
        .map { it[KEY_DIAGNOSTICS_CONSENT] ?: false }

    val marketingConsent: Flow<Boolean> = context.dataStore.data
        .map { it[KEY_MARKETING_CONSENT] ?: false }

    suspend fun setDisclaimerAccepted(accepted: Boolean) {
        context.dataStore.edit { it[KEY_DISCLAIMER_ACCEPTED] = accepted }
    }

    /** One edit, so the step is never recorded as answered without the answers themselves. */
    suspend fun setPrivacyChoices(diagnostics: Boolean, marketing: Boolean) {
        context.dataStore.edit {
            it[KEY_DIAGNOSTICS_CONSENT] = diagnostics
            it[KEY_MARKETING_CONSENT] = marketing
            it[KEY_PRIVACY_CHOICES_MADE] = true
        }
    }

    suspend fun setPrivacyChoicesMade(made: Boolean) {
        context.dataStore.edit { it[KEY_PRIVACY_CHOICES_MADE] = made }
    }

    suspend fun setDiagnosticsConsent(consent: Boolean) {
        context.dataStore.edit { it[KEY_DIAGNOSTICS_CONSENT] = consent }
    }

    suspend fun setMarketingConsent(consent: Boolean) {
        context.dataStore.edit { it[KEY_MARKETING_CONSENT] = consent }
    }

    /** True exactly once per install for each [milestone]: the read and the write are one edit. */
    suspend fun claimMilestone(milestone: Milestone): Boolean {
        var first = false
        context.dataStore.edit {
            first = it[milestone.key] != true
            it[milestone.key] = true
        }
        return first
    }

    suspend fun setCloudUploadMode(mode: CloudUploadMode) {
        context.dataStore.edit { it[KEY_CLOUD_UPLOAD_MODE] = mode.name }
    }

    suspend fun setWasRecordingBeforeShutdown(wasRecording: Boolean) {
        context.dataStore.edit { it[KEY_WAS_RECORDING_BEFORE_SHUTDOWN] = wasRecording }
    }

    /** Null before the first recording of this install. */
    val recordingStopReason: Flow<RecordingStopReason?> = context.dataStore.data
        .map { prefs ->
            prefs[KEY_RECORDING_STOP_REASON]?.let { stored ->
                RecordingStopReason.entries.firstOrNull { it.name == stored }
            }
        }

    /** Whether the one expiry warning for the last unexpected stop has gone out. */
    val expiryWarningPosted: Flow<Boolean> = context.dataStore.data
        .map { it[KEY_EXPIRY_WARNING_POSTED] ?: false }

    /** One edit: a new session is unexpected until a stop says otherwise, and not yet warned about. */
    suspend fun markRecordingStarted() {
        context.dataStore.edit {
            it[KEY_RECORDING_STOP_REASON] = RecordingStopReason.UNEXPECTED.name
            it[KEY_EXPIRY_WARNING_POSTED] = false
        }
    }

    suspend fun setRecordingStopReason(reason: RecordingStopReason) {
        context.dataStore.edit { it[KEY_RECORDING_STOP_REASON] = reason.name }
    }

    suspend fun setExpiryWarningPosted() {
        context.dataStore.edit { it[KEY_EXPIRY_WARNING_POSTED] = true }
    }

    suspend fun setDriveDisconnected(disconnected: Boolean) {
        context.dataStore.edit { it[KEY_DRIVE_DISCONNECTED] = disconnected }
    }

    /** Records - or, with a null id, forgets - the account Drive uploads are pinned to. */
    suspend fun setDriveAccount(accountId: String?, email: String?) {
        context.dataStore.edit {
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
        context.dataStore.edit {
            if (name == null) {
                it.remove(KEY_PENDING_RECOVERY_FOLDER)
            } else {
                it[KEY_PENDING_RECOVERY_FOLDER] = name
            }
        }
    }
}
