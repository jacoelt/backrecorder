package com.backrecorderapp.ui.main

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.backrecorderapp.data.billing.BillingRepository
import com.backrecorderapp.data.cloud.CloudSyncManager
import com.backrecorderapp.data.cloud.SavedRecordingUploader
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.preferences.RecordingStopReason
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.data.waveform.WaveformRepository
import com.backrecorderapp.di.IoDispatcher
import com.backrecorderapp.diagnostics.CrashReporter
import com.backrecorderapp.domain.BlockReason
import com.backrecorderapp.domain.GateResult
import com.backrecorderapp.domain.RecordedTimeline
import com.backrecorderapp.domain.SaveClaim
import com.backrecorderapp.domain.SaveCoordinator
import com.backrecorderapp.domain.SaveOutcome
import com.backrecorderapp.domain.SubscriptionGate
import com.backrecorderapp.data.billing.PlanQuery
import com.backrecorderapp.data.billing.PurchaseFailure
import com.backrecorderapp.data.billing.SubscriptionPlan
import com.backrecorderapp.data.billing.SubscriptionPlans
import com.backrecorderapp.data.waveform.WaveformRepository.Companion.SAMPLE_INTERVAL_MS
import com.backrecorderapp.retention.ExpiringAudio
import com.backrecorderapp.retention.ExpiringAudioRequest
import com.backrecorderapp.retention.RetentionPlan
import com.backrecorderapp.service.LiveSegmentWaveform
import com.backrecorderapp.service.LiveWaveform
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.service.ResumeRecordingRequest
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

private const val MINUTE_MS = 60_000L
private const val DEFAULT_SELECTION_MS = 5 * MINUTE_MS
private const val TAG = "MainViewModel"

private const val EXPIRY_REFRESH_MS = MINUTE_MS
private const val MAX_SEGMENT_SAMPLES = 2 * SegmentManager.SEGMENT_DURATION_MS / SAMPLE_INTERVAL_MS

private data class WaveformFrame(
    val segments: List<SegmentEntity>,
    val isRecording: Boolean,
    val liveSegmentOpen: Boolean,
    val now: Long,
    val waveformData: FloatArray
)

/**
 * A failed Drive upload, carrying an id purely so the UI can tell two of them apart.
 *
 * Without it the screen keys its snackbar on the message text, and two failures for the same
 * recording name are indistinguishable: the dismissal and the next message both land before
 * Compose recomposes, the effect never re-runs, and the collector waiting on that dismissal
 * parks forever - withholding every later failure. That is the conflation the uploader's
 * channel exists to avoid, reappearing one layer up.
 */
data class UploadError(val id: Long, val text: String)

data class MainUiState(
    val isRecording: Boolean = false,
    val segments: List<SegmentEntity> = emptyList(),
    val waveformData: FloatArray = floatArrayOf(),
    val bufferStartTime: Long = 0L,
    val bufferEndTime: Long = 0L,
    val timeline: RecordedTimeline = RecordedTimeline.EMPTY,
    val expiringAudio: ExpiringAudio? = null,
    val selectionStartTime: Long = 0L,
    val selectionEndTime: Long = 0L,
    val selectionFollowsLive: Boolean = false,
    val saveInProgress: Boolean = false,
    val launchSavePicker: Boolean = false,
    val showUpgradeDialog: Boolean = false,
    val upgradeReason: BlockReason? = null,
    val plansLoading: Boolean = false,
    val purchaseInFlight: Boolean = false,
    val subscriptionPlans: SubscriptionPlans? = null,
    val purchaseError: PurchaseFailure? = null,
    val errorMessage: String? = null,
    val successMessage: String? = null,
    val recoveryMessage: String? = null,
    val cloudUploadError: UploadError? = null,
    val showKeepAliveTip: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MainUiState) return false
        return isRecording == other.isRecording &&
            segments == other.segments &&
            waveformData.contentEquals(other.waveformData) &&
            bufferStartTime == other.bufferStartTime &&
            bufferEndTime == other.bufferEndTime &&
            timeline == other.timeline &&
            expiringAudio == other.expiringAudio &&
            selectionStartTime == other.selectionStartTime &&
            selectionEndTime == other.selectionEndTime &&
            selectionFollowsLive == other.selectionFollowsLive &&
            saveInProgress == other.saveInProgress &&
            launchSavePicker == other.launchSavePicker &&
            showUpgradeDialog == other.showUpgradeDialog &&
            upgradeReason == other.upgradeReason &&
            plansLoading == other.plansLoading &&
            purchaseInFlight == other.purchaseInFlight &&
            subscriptionPlans == other.subscriptionPlans &&
            purchaseError == other.purchaseError &&
            errorMessage == other.errorMessage &&
            successMessage == other.successMessage &&
            recoveryMessage == other.recoveryMessage &&
            cloudUploadError == other.cloudUploadError &&
            showKeepAliveTip == other.showKeepAliveTip
    }

    override fun hashCode(): Int {
        var result = isRecording.hashCode()
        result = 31 * result + segments.hashCode()
        result = 31 * result + waveformData.contentHashCode()
        result = 31 * result + bufferStartTime.hashCode()
        result = 31 * result + bufferEndTime.hashCode()
        result = 31 * result + timeline.hashCode()
        result = 31 * result + (expiringAudio?.hashCode() ?: 0)
        result = 31 * result + selectionStartTime.hashCode()
        result = 31 * result + selectionEndTime.hashCode()
        result = 31 * result + selectionFollowsLive.hashCode()
        result = 31 * result + saveInProgress.hashCode()
        result = 31 * result + launchSavePicker.hashCode()
        result = 31 * result + showUpgradeDialog.hashCode()
        result = 31 * result + (upgradeReason?.hashCode() ?: 0)
        result = 31 * result + plansLoading.hashCode()
        result = 31 * result + purchaseInFlight.hashCode()
        result = 31 * result + (subscriptionPlans?.hashCode() ?: 0)
        result = 31 * result + (purchaseError?.hashCode() ?: 0)
        result = 31 * result + (errorMessage?.hashCode() ?: 0)
        result = 31 * result + (successMessage?.hashCode() ?: 0)
        result = 31 * result + (recoveryMessage?.hashCode() ?: 0)
        result = 31 * result + (cloudUploadError?.hashCode() ?: 0)
        result = 31 * result + showKeepAliveTip.hashCode()
        return result
    }
}

@HiltViewModel
class MainViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val segmentManager: SegmentManager,
    private val waveformRepository: WaveformRepository,
    private val saveCoordinator: SaveCoordinator,
    private val appPreferences: AppPreferences,
    private val cloudSyncManager: CloudSyncManager,
    private val savedRecordingUploader: SavedRecordingUploader,
    private val billingRepository: BillingRepository,
    private val subscriptionGate: SubscriptionGate,
    private val crashReporter: CrashReporter,
    private val liveWaveform: LiveWaveform,
    private val expiringAudioRequest: ExpiringAudioRequest,
    private val resumeRecordingRequest: ResumeRecordingRequest,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : ViewModel() {

    /**
     * Bumped whenever the user abandons something they started; an answer carrying a stale value
     * is dropped instead of written.
     *
     * A generation decides only whether an answer is **published**. It never frees a busy flag:
     * the call is still running, and that flag is the only thing stopping a second one from
     * starting alongside it. So abandoning leaves `plansLoading` / `purchaseInFlight` set and
     * each `finally` clears its own unconditionally - which also means two operations of the
     * same kind can never be in flight at once *in this view model*, nor share an `issued` value.
     *
     * Only in this view model, though: settings holds its own flags over the same singleton
     * repository, so a hand-off started here and one started there are **serialized** by the
     * repository's mutex rather than prevented, and the user would see the second sheet behind
     * the first. Closing that needs the in-flight state to live in the repository; issue #118.
     *
     * Nothing else may write these flags. Anything that reads the whole state, suspends, then
     * writes `state.copy(...)` back puts a cleared flag to true again *permanently*, since the
     * `finally` that owned it has already run - see [requestSave], which did exactly that.
     *
     * Plain `Int`s, read and written without synchronization, because every mutator here runs on
     * the main thread: each is called from a Compose lambda or from a `viewModelScope` body, and
     * `viewModelScope` is `Dispatchers.Main.immediate`. The same confinement is what makes the
     * `_uiState.value = _uiState.value.copy(...)` read-modify-writes below safe. Calling any of
     * them from another dispatcher would break both at once.
     *
     * The load and the hand-off count **separately**, which is the point: dismissing the upgrade
     * offer abandons the load that offer started, but a purchase already on its way to Play is
     * none of its business - one counter for both meant Cancel on a re-raised offer dialog threw
     * away a live purchase's answer and freed the guard that stops a second one.
     *
     * Abandonment is deliberately *not* implemented by cancelling the coroutine. The call it is
     * waiting on is `PlayBillingRepository`'s, which shares one connection attempt across every
     * caller: a cancelled caller's cleanup completes that shared attempt with a failure,
     * answering the launch-time resolve ladder - the thing `statusResolved`, and so cloud sync
     * for a paying subscriber, depends on - with a refusal nobody asked for. (View-model
     * teardown still cancels it; nothing is watching by then.)
     */
    private var planLoadGeneration = 0

    private var purchaseGeneration = 0

    /**
     * The claim [requestSave] took for a picker that has not answered yet. Held across the picker
     * so a second tap - here or on a relaunched screen - cannot open another, and handed to the
     * coordinator when the picker returns a destination.
     */
    private var pendingSaveClaim: SaveClaim? = null

    private val shownLiveWaveform = MutableStateFlow<LiveSegmentWaveform?>(null)

    /** Main-thread only, like the generation counters above. */
    private var retiredLiveWaveform: LiveSegmentWaveform? = null

    /** Whether the last emitted buffer edge was the live recording's; main-thread only. */
    private var edgeWasLive = false

    /**
     * The length the user asked for, which a following selection grows to before it slides
     * (#197): a "15 min" tapped three minutes into a session is clamped to the buffer's start,
     * and sliding at that clamped length would save only those three minutes forever. Set with
     * every selection change; main-thread only. In **recorded** time (#239), so a window sliding
     * across a pause keeps the audio it holds rather than the clock span.
     */
    private var requestedSelectionLength = 0L

    private val _uiState = MutableStateFlow(MainUiState(isRecording = RecordingService.isRunning.value))
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        observeSegments()
        observeRecoveryMessages()
        observeKeepAliveTip()
        observeCloudUploadFailures()
        observeSave()
        observeExpiringAudioRequests()
    }

    /** A tap on the expiry warning, applied once the buffer it refers to has been loaded. */
    private fun observeExpiringAudioRequests() {
        viewModelScope.launch {
            combine(expiringAudioRequest.pending, uiState.map { it.segments.isNotEmpty() }) { pending, loaded ->
                pending && loaded
            }.collect { ready ->
                if (ready) {
                    expiringAudioRequest.consume()
                    selectExpiringAudio()
                }
            }
        }
    }

    private fun observeSave() {
        viewModelScope.launch {
            saveCoordinator.saving.collect { saving ->
                _uiState.value = _uiState.value.copy(saveInProgress = saving)
            }
        }
    }

    /**
     * Called by the screen only while it is STARTED, never from `viewModelScope`: the coordinator
     * notifies a failure when nothing is collecting, and this view model stays alive behind Home
     * and under Settings, where a snackbar cannot be seen. Collecting for the view model's life
     * would make those - the commonest ways of leaving mid-save - the silent ones (#111).
     */
    suspend fun collectSaveOutcomes() {
        saveCoordinator.outcomes.collect { outcome ->
            _uiState.value = when (outcome) {
                SaveOutcome.Saved -> _uiState.value.copy(
                    successMessage = "Recording saved successfully"
                )
                is SaveOutcome.UpgradeRequired -> _uiState.value.copy(
                    showUpgradeDialog = true,
                    upgradeReason = outcome.reason
                )
                is SaveOutcome.Failed -> _uiState.value.copy(errorMessage = outcome.message)
            }
        }
    }

    /**
     * Files are read only on a segment emission, never on a live tick: a full buffer is ~1440 of
     * them, and the live waveform publishes five times a second. The first emission goes out
     * before its files are read, drawn as silence, so a reopened screen is usable meanwhile (#178).
     *
     * Only a complete segment's non-empty file is kept, and not read again: an open segment's file
     * is not written yet, or only partly, and one that could not be read is tried again.
     */
    private fun segmentsWithWaveforms(): Flow<Pair<List<SegmentEntity>, List<FloatArray>>> = flow {
        var finalWaveforms = emptyMap<String, FloatArray>()
        var firstEmission = true
        segmentManager.getAllSegments().collect { segments ->
            if (firstEmission) {
                firstEmission = false
                emit(segments to segments.map { floatArrayOf() })
            }
            val waveforms = segments.map {
                finalWaveforms[it.id] ?: waveformRepository.loadAmplitudes(File(it.waveformPath))
            }
            finalWaveforms = segments.zip(waveforms)
                .filter { (segment, waveform) -> segment.isComplete && waveform.isNotEmpty() }
                .associate { (segment, waveform) -> segment.id to waveform }
            emit(segments to waveforms)
        }
    }.flowOn(ioDispatcher)

    private fun observeSegments() {
        viewModelScope.launch {
            combine(
                segmentsWithWaveforms(),
                RecordingService.isRunning,
                shownLiveWaveform
            ) { (segments, fileWaveforms), isRecording, live ->
                val liveSegmentOpen = live != null &&
                    segments.any { it.id == live.segmentId && !it.isComplete }
                val now = System.currentTimeMillis()
                WaveformFrame(
                    segments,
                    isRecording,
                    liveSegmentOpen,
                    now,
                    assembleWaveform(segments, fileWaveforms, live, now)
                )
            }.collect { (segments, isRecording, liveSegmentOpen, now, waveformData) ->
                val bufferStart = segments.minOfOrNull { it.startTime } ?: now
                val bufferEnd = segments.maxOfOrNull { it.endTime.takeIf { e -> e > 0 } ?: now } ?: now
                val previous = _uiState.value
                // The right edge moves with every live tick, so a selection ending on it has to
                // move along with it — or the save, which reads an end at the edge as "up to now",
                // would stop doing so one tick after the user put it there. Only an edge that was
                // live: a selection left at a stopped buffer's end must not be dragged into the
                // next session when recording restarts.
                // Never across a restart: a live row left open by a failed close would otherwise
                // carry the follow into the new session.
                val sessionStarted = isRecording && !previous.isRecording
                val selectionFollowsLiveEdge = edgeWasLive && !sessionStarted &&
                    previous.selectionEndTime != 0L &&
                    previous.selectionEndTime >= previous.bufferEndTime
                val bufferEndIsClock = segments.isEmpty() || segments.any { it.endTime <= 0 }
                // Once live, it stays live through a rotation's in-between emission (old row
                // complete, new one not yet inserted) and, after a stop, until the emission that
                // finalizes the live row — which snaps a following selection to its real end.
                val edgeIsLive = (isRecording && bufferEndIsClock) ||
                    (edgeWasLive && (isRecording || liveSegmentOpen))
                edgeWasLive = edgeIsLive

                val unfittedEnd = when {
                    // Both ends wait for the first segment: an end set on an empty buffer would sit
                    // before the start the first segment gives, an inverted selection.
                    previous.selectionEndTime == 0L -> if (segments.isEmpty()) 0L else bufferEnd
                    // Snapped, not maxOf: the finalized end is stamped on another thread and
                    // can land a few ms before the last clock-based edge.
                    selectionFollowsLiveEdge && !edgeIsLive -> bufferEnd
                    selectionFollowsLiveEdge -> maxOf(previous.selectionEndTime, bufferEnd)
                    else -> previous.selectionEndTime
                }
                // A following selection slides as a window (#197): the free gate checks the start
                // against now, so an end that grew alone turned a free "15 min" into an upgrade
                // prompt about a minute later.
                val timeline = RecordedTimeline.of(segments, bufferEnd)
                val unfittedStart = when {
                    previous.selectionStartTime == 0L -> defaultSelectionStart(timeline, bufferEnd)
                    selectionFollowsLiveEdge -> windowStart(unfittedEnd, timeline, previous)
                    else -> previous.selectionStartTime
                }
                // Not while the picker is open: the save reads the selection back, and a prune in
                // that window must fail it rather than save audio the user never picked.
                val (selectionStart, selectionEnd) = if (segments.isEmpty() || pendingSaveClaim != null) {
                    unfittedStart to unfittedEnd
                } else {
                    val endIsLive = isRecording || edgeIsLive
                    fitSelectionToBuffer(unfittedStart, unfittedEnd, bufferStart, bufferEnd, timeline, endIsLive)
                }

                _uiState.value = previous.copy(
                    isRecording = isRecording,
                    segments = segments,
                    waveformData = waveformData,
                    bufferStartTime = bufferStart,
                    bufferEndTime = bufferEnd,
                    timeline = timeline,
                    expiringAudio = expiringAudioOf(segments, isRecording, now),
                    selectionStartTime = selectionStart,
                    selectionEndTime = selectionEnd,
                    selectionFollowsLive = isRecording && edgeIsLive && selectionEnd >= bufferEnd
                )
            }
        }
    }

    /**
     * A segment discarded or pruned moves the buffer's start forward under a selection the
     * emission otherwise keeps as it was (#243). A selection ending before the new start
     * inverted the start handle's clamp range, which crashed the drag; one only starting
     * before it drew its handle off the waveform. The tidy discarding an orphan whose end was
     * drawn as "now" (#195) does the same to a stopped buffer's end, mirrored. A live end is left
     * alone: while recording it sits on the wall clock (the follow snap or a preset), past
     * `bufferEnd`.
     *
     * A selection whose audio is wholly gone falls back to the default, and resets
     * [requestedSelectionLength] with it as the first emission's default does.
     */
    private fun fitSelectionToBuffer(
        start: Long,
        end: Long,
        bufferStart: Long,
        bufferEnd: Long,
        timeline: RecordedTimeline,
        endIsLive: Boolean
    ): Pair<Long, Long> = when {
        end == 0L -> start to end // 0 = no selection yet (set while the buffer was empty); nothing to fit
        end <= bufferStart || (!endIsLive && start >= bufferEnd) ->
            defaultSelectionStart(timeline, bufferEnd) to bufferEnd
        else -> maxOf(start, bufferStart) to if (endIsLive) end else minOf(end, bufferEnd)
    }

    private fun expiringAudioOf(segments: List<SegmentEntity>, isRecording: Boolean, now: Long): ExpiringAudio? =
        if (isRecording) null else RetentionPlan.expiringAudio(segments.filter { it.isComplete }, now)

    /**
     * Re-reads the expiry banner once a minute while the screen is STARTED: nothing else changes
     * a stopped buffer, so without a clock the banner would only appear when Room next emitted.
     */
    suspend fun collectExpiryClock() {
        while (true) {
            val state = _uiState.value
            val expiring = expiringAudioOf(state.segments, state.isRecording, System.currentTimeMillis())
            if (expiring != state.expiringAudio) {
                _uiState.value = _uiState.value.copy(expiringAudio = expiring)
            }
            delay(EXPIRY_REFRESH_MS)
        }
    }

    /** The banner's "Select it" and the expiry warning's tap: select exactly what is about to go. */
    fun selectExpiringAudio() {
        val state = _uiState.value
        val expiring = expiringAudioOf(state.segments, state.isRecording, System.currentTimeMillis()) ?: return
        requestedSelectionLength = recordedLength(state, expiring.start, expiring.end)
        _uiState.value = state.copy(
            selectionStartTime = expiring.start,
            selectionEndTime = expiring.end,
            selectionFollowsLive = false
        )
    }

    private fun observeRecoveryMessages() {
        viewModelScope.launch {
            cloudSyncManager.recoveryMessage.collect { message ->
                _uiState.value = _uiState.value.copy(recoveryMessage = message)
            }
        }
    }

    private fun observeKeepAliveTip() {
        viewModelScope.launch {
            appPreferences.keepAliveTipVisible.collect { visible ->
                _uiState.value = _uiState.value.copy(showKeepAliveTip = visible)
            }
        }
    }

    /** Opening the guide and dismissing the tip both answer it: it is offered once. */
    fun answerKeepAliveTip() {
        viewModelScope.launch { writePreference("keep-alive tip") { appPreferences.setKeepAliveTipAnswered() } }
    }

    /**
     * Shows one upload failure at a time, waiting for each to be dismissed before taking the
     * next off the channel. Writing them straight into the state would let a second failure
     * overwrite a snackbar the user had not read yet, which is the same "told about only one of
     * them" defect the channel replaced the conflating flow to avoid.
     */
    private fun observeCloudUploadFailures() {
        viewModelScope.launch {
            var id = 0L
            savedRecordingUploader.uploadFailures.collect { message ->
                _uiState.value = _uiState.value.copy(
                    cloudUploadError = UploadError(++id, message)
                )
                uiState.first { it.cloudUploadError == null }
            }
        }
    }

    /**
     * Follows the service's live waveform only while the screen is STARTED, the way
     * [collectSaveOutcomes] is collected. The view model outlives its screen (Home, Settings),
     * and a background recording lasts hours: collecting from `viewModelScope` rebuilt the whole
     * waveform on the main thread five times a second for nobody (#173).
     */
    suspend fun collectLiveWaveform() {
        liveWaveform.current.collect { live ->
            val shown = shownLiveWaveform.value
            if (shown != null && shown.segmentId != live?.segmentId) retiredLiveWaveform = shown
            shownLiveWaveform.value = live
        }
    }

    /**
     * The open segment has no waveform file until it is rotated or closed, so its live amplitudes
     * stand in for that file — substituted by id, never appended, so a rotation cannot count the
     * same minute twice (#173).
     *
     * The service publishes the next segment's id before Room re-emits the list with the closed
     * segment's file, and until it does that segment's loaded file is still the empty one it had
     * while open — so [retiredLiveWaveform] covers it, or the last minute blinks out at every
     * rotation.
     */
    private fun assembleWaveform(
        segments: List<SegmentEntity>,
        fileWaveforms: List<FloatArray>,
        live: LiveSegmentWaveform?,
        now: Long
    ): FloatArray {
        val retired = retiredLiveWaveform
        var previousEnd: Long? = null
        val parts = segments.mapIndexed { index, segment ->
            val file = fileWaveforms[index]
            val amplitudes = when {
                segment.id == live?.segmentId -> live.amplitudes
                segment.id == retired?.segmentId && file.isEmpty() -> retired.amplitudes
                else -> file
            }
            // Each segment gets the width of the audio it holds (#239): the handles map a position
            // to a time through recorded duration, so the drawing has to use the same axis. A
            // repaired orphan has no waveform file at all (#195) and would otherwise take none.
            val end = if (segment.isComplete && segment.endTime > 0) segment.endTime else now
            // Capped: an orphan the tidy has not reached yet still ends at "now" (#195), however
            // many days ago it started.
            val samples = ((end - segment.startTime) / SAMPLE_INTERVAL_MS).coerceIn(0L, MAX_SEGMENT_SAMPLES)
            // A hole too short to be a pause belongs to its span and is counted as recorded time,
            // so it is drawn, as the silence it is, rather than letting the bars after it drift.
            val hole = previousEnd?.let { segment.startTime - it }
                ?.takeIf { it in 1..RecordedTimeline.GAP_THRESHOLD_MS } ?: 0L
            previousEnd = maxOf(previousEnd ?: end, end)
            val resampled = resample(amplitudes, samples.toInt())
            if (hole == 0L) resampled else FloatArray((hole / SAMPLE_INTERVAL_MS).toInt()) + resampled
        }
        val result = FloatArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            part.copyInto(result, offset)
            offset += part.size
        }
        return result
    }

    /**
     * [time] is the moment under the start handle, which the view reads off the same
     * gap-collapsed axis it draws (#239). A handle released over a gap marker arrives on one of
     * its two edges, and the minute snap can still push it into the gap; it is moved out again
     * here, to the start of the span after it.
     *
     * The handles keep at least a minute of **recorded** audio between them (#264): a minute of
     * clock time can be all pause.
     */
    fun updateSelectionStart(time: Long) {
        val state = _uiState.value
        if (state.bufferEndTime <= state.bufferStartTime) return
        // Floor to previous minute so the start always rounds outward (earlier),
        // preserving any audio the user dragged near.
        val snapped = (time / MINUTE_MS) * MINUTE_MS
        val audioBeforeEnd = recordedLength(state, state.bufferStartTime, state.selectionEndTime)
        // A selection under a minute ("Select it" on a short session) has no room to move.
        if (audioBeforeEnd < MINUTE_MS) return
        val latest = state.timeline.timeAt(audioBeforeEnd - MINUTE_MS, RecordedTimeline.Side.AFTER)
        val bounded = snapped.coerceIn(state.timeline.start, latest)
        val clamped = state.timeline.clampToRecorded(bounded, RecordedTimeline.Side.AFTER)
        requestedSelectionLength = recordedLength(state, clamped, state.selectionEndTime)
        _uiState.value = state.copy(selectionStartTime = clamped)
    }

    /** The end handle's counterpart of [updateSelectionStart]; out of a gap means back to the span before it. */
    fun updateSelectionEnd(time: Long) {
        val state = _uiState.value
        if (state.bufferEndTime <= state.bufferStartTime) return
        // Ceil to next minute so the end always rounds outward (later). The
        // clamp to the buffer's end then lets the user reach the currently-recording
        // minute even when that end is not on a minute boundary (issue #7).
        val snapped = ((time + MINUTE_MS - 1) / MINUTE_MS) * MINUTE_MS
        val audioToEarliest = state.timeline.offsetOf(state.selectionStartTime) + MINUTE_MS
        if (audioToEarliest > state.timeline.recordedMs) return
        val earliest = state.timeline.timeAt(audioToEarliest, RecordedTimeline.Side.BEFORE)
        val bounded = snapped.coerceIn(earliest, state.timeline.end)
        val clamped = state.timeline.clampToRecorded(bounded, RecordedTimeline.Side.BEFORE)
        requestedSelectionLength = recordedLength(state, state.selectionStartTime, clamped)
        _uiState.value = state.copy(
            selectionEndTime = clamped,
            selectionFollowsLive = followsLiveEdge(state, clamped)
        )
    }

    /**
     * Presets count **recorded** minutes (#239): "Last 5 min" is the last five minutes of audio,
     * reaching back across a pause if it has to.
     */
    fun selectLastDuration(durationMs: Long) {
        val state = _uiState.value
        if (state.bufferEndTime <= state.bufferStartTime) return

        // Presets select an exact duration — no minute-snapping (that's for drag
        // handles only). While recording, end at the wall clock: bufferEndTime trails
        // it by up to one amplitude sample (WaveformRepository.SAMPLE_INTERVAL_MS).
        val end = if (state.isRecording) System.currentTimeMillis() else state.bufferEndTime
        val start = state.timeline.timeBefore(end, durationMs).coerceAtLeast(state.bufferStartTime)
        requestedSelectionLength = durationMs

        _uiState.value = state.copy(
            selectionStartTime = start,
            selectionEndTime = end,
            selectionFollowsLive = followsLiveEdge(state, end)
        )
    }

    fun selectWholeBuffer() {
        val state = _uiState.value
        if (state.bufferEndTime <= state.bufferStartTime) return
        val end = if (state.isRecording) System.currentTimeMillis() else state.bufferEndTime
        requestedSelectionLength = recordedLength(state, state.bufferStartTime, end)
        _uiState.value = state.copy(
            selectionStartTime = state.bufferStartTime,
            selectionEndTime = end,
            selectionFollowsLive = followsLiveEdge(state, end)
        )
    }

    /**
     * Where a following selection starts once its end is [selectionEnd]: pinned to the buffer's
     * start while shorter than [requestedSelectionLength], sliding at that length after. The
     * length is recorded audio, so a start sliding into a pause jumps to the start of the session
     * after it rather than stopping in the gap (#239).
     */
    private fun windowStart(selectionEnd: Long, timeline: RecordedTimeline, previous: MainUiState): Long {
        // At least a minute once the buffer is: the drag handlers clamp the end to start + 1 min
        // and throw on a narrower window, which a Select all tapped in the buffer's first minute
        // would otherwise keep for the session. A buffer still younger than a minute clamps the
        // window to bufferStart, and a drag there does nothing.
        val length = (
            requestedSelectionLength.takeIf { it > 0 }
                ?: (previous.selectionEndTime - previous.selectionStartTime)
            ).coerceAtLeast(MINUTE_MS)
        return timeline.timeBefore(selectionEnd, length)
    }

    /**
     * Recorded audio from [start] to [end]. An end past the buffer's edge is the wall clock while
     * recording, ahead of the last tick, and that stretch is audio too.
     */
    private fun recordedLength(state: MainUiState, start: Long, end: Long): Long =
        state.timeline.recordedBetween(start, end) + (end - maxOf(state.bufferEndTime, start)).coerceAtLeast(0)

    private fun followsLiveEdge(state: MainUiState, selectionEnd: Long): Boolean =
        state.isRecording && edgeWasLive && selectionEnd >= state.bufferEndTime

    /** A "Resume recording" tap after a reboot (#244), for the screen to run its own start path. */
    val resumeRecordingRequested: StateFlow<Boolean> = resumeRecordingRequest.pending

    fun consumeResumeRecordingRequest() = resumeRecordingRequest.consume()

    fun toggleRecording() {
        viewModelScope.launch {
            val isCurrentlyRecording = _uiState.value.isRecording
            if (isCurrentlyRecording) {
                // Before the stop, so the retention job the stop schedules reads it (#239).
                writePreference("stop reason") { appPreferences.setRecordingStopReason(RecordingStopReason.USER) }
                RecordingService.stop(context)
                writePreference("recovery flag") { appPreferences.setWasRecordingBeforeShutdown(false) }
            } else {
                writePreference("recovery flag") { appPreferences.setWasRecordingBeforeShutdown(true) }
                RecordingService.start(context)
                writePreference("keep-alive tip") { appPreferences.raiseKeepAliveTipOnce() }
            }
        }
    }

    /**
     * These writes reach DataStore from a bare `viewModelScope.launch`, which installs no handler,
     * so a throw killed the app (#192). Each is caught on its own rather than around the whole
     * toggle: the recovery flag is written *before* `RecordingService.start`, and a failure there
     * would otherwise cost the user the recording they had just asked for - losing crash-recovery
     * restart for one session is the smaller harm. On Stop the opposite failure leaves the flag
     * set, so `BootReceiver` restarts recording once at the next boot; that is accepted too. No
     * message is shown, since the recording itself did what the tap asked; the non-fatal is what
     * keeps either failure visible, because catching it takes it out of Crashlytics' fatals.
     */
    private suspend fun writePreference(what: String, write: suspend () -> Unit) {
        try {
            write()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Could not store the $what", e)
            crashReporter.recordNonFatal(e, "preference_write_failed")
        }
    }

    /**
     * The claim is taken here, synchronously, before anything suspends: the picker creates its
     * 0-byte file the moment it returns a URI, so refusing after that point leaves exactly the
     * empty recording #23 exists to prevent, and a claim taken only once the picker answered let
     * a double tap put two coroutines past the guard and open two pickers back to back (#111).
     * It is process-wide, so a save left running by an earlier instance of this screen refuses
     * too.
     */
    fun requestSave() {
        if (pendingSaveClaim != null) return
        val claim = saveCoordinator.tryClaim() ?: return
        pendingSaveClaim = claim
        viewModelScope.launch {
            var pickerRequested = false
            try {
                // Read once for the *inputs* below, but never written back wholesale: the calls in
                // this function suspend, and `state.copy(...)` would restore every field as of this
                // line - undoing anything that changed meanwhile. That is how a billing flag got
                // stuck: an upgrade's `finally` cleared `plansLoading` while this coroutine was in
                // the segment query, and the write below put it back to true for the life of the
                // view model, leaving the Upgrade button a permanently disabled spinner. Every
                // write here goes through the *current* value instead.
                val state = _uiState.value

                // Preflight: never launch the SAF picker if the selection has no
                // recorded data — SAF creates a 0-byte file as soon as the picker
                // returns a URI, and the save would then fail on an empty selection
                // leaving that empty file behind (issue #23).
                val (startTime, endTime) = saveRange(state)
                val segments = segmentManager.getSegmentsInRange(startTime, endTime)
                if (segments.isEmpty()) {
                    _uiState.value = _uiState.value.copy(
                        errorMessage = "No recorded data found for the selected time range"
                    )
                    return@launch
                }

                val gateResult = subscriptionGate.checkSaveAccess(startTime, endTime)
                when (gateResult) {
                    is GateResult.Allowed -> {
                        pickerRequested = true
                        _uiState.value = _uiState.value.copy(launchSavePicker = true)
                    }
                    is GateResult.Blocked -> {
                        _uiState.value = _uiState.value.copy(
                            showUpgradeDialog = true,
                            upgradeReason = gateResult.reason
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The two calls above reach Room and DataStore, and this is a bare `launch`:
                // `viewModelScope` installs no handler, so an escaping throw went to the thread's
                // uncaught-exception handler and killed the app before the picker was ever asked
                // for (#137). Raw SQLite or DataStore text means nothing to the person reading
                // the message, so this is the same wording a throw one step later - out of the
                // same two calls, inside the coordinator - already shows.
                //
                // The non-fatal is not decoration: catching this throw takes it out of
                // Crashlytics, which saw it as a fatal while it crashed the app, so logging
                // alone would leave a preflight that starts failing in the field invisible.
                Log.e(TAG, "Save preflight failed", e)
                crashReporter.recordNonFatal(e, "save_failed")
                _uiState.value = _uiState.value.copy(
                    errorMessage = SaveCoordinator.UNEXPECTED_FAILURE
                )
            } finally {
                if (!pickerRequested) releasePendingSaveClaim()
            }
        }
    }

    fun onSavePickerLaunched() {
        _uiState.value = _uiState.value.copy(launchSavePicker = false)
    }

    fun onSavePickerCancelled() {
        releasePendingSaveClaim()
    }

    /**
     * The picker could not be opened at all: a device with no document provider answers
     * `CreateDocument` with `ActivityNotFoundException`, which crashed the process before #138.
     * No picker result will ever arrive to give the claim back, so it is released here, and
     * `launchSavePicker` is cleared as [onSavePickerLaunched] would have done - left set, the
     * flag never changes again, so no later tap can re-arm the launch effect.
     */
    fun onSavePickerUnavailable() {
        releasePendingSaveClaim()
        _uiState.value = _uiState.value.copy(
            launchSavePicker = false,
            errorMessage = "No app on this device can choose where to save the recording"
        )
    }

    private fun releasePendingSaveClaim() {
        val claim = pendingSaveClaim ?: return
        saveCoordinator.release(claim)
        pendingSaveClaim = null
        refitSelectionToBuffer()
    }

    /** The default selection's start before [bufferEnd]; also resets [requestedSelectionLength] to its length. */
    private fun defaultSelectionStart(timeline: RecordedTimeline, bufferEnd: Long): Long {
        requestedSelectionLength = DEFAULT_SELECTION_MS
        return timeline.timeBefore(bufferEnd, DEFAULT_SELECTION_MS)
    }

    /**
     * The collector skips the fit while a claim is pending, and a stopped buffer may not emit
     * again for hours, so a prune that landed meanwhile is fitted here once the claim is gone.
     */
    private fun refitSelectionToBuffer() {
        val state = _uiState.value
        if (state.segments.isEmpty()) return
        val (start, end) = fitSelectionToBuffer(
            state.selectionStartTime,
            state.selectionEndTime,
            state.bufferStartTime,
            state.bufferEndTime,
            state.timeline,
            state.isRecording || edgeWasLive
        )
        _uiState.value = state.copy(selectionStartTime = start, selectionEndTime = end)
    }

    /**
     * Hands the picker's destination to [SaveCoordinator], which runs the save on the application
     * scope and owns its outcome; see that class and CLAUDE.md's #111 bullet. With no claim of its
     * own - the picker answered into a fresh view model after a process death - this asks for one,
     * and a refusal deletes the file the picker created rather than leave it empty. That path does
     * not restore the selection: the range saved there is the fresh state's, not the one the user
     * picked (#135).
     */
    fun saveRecording(outputUri: Uri) {
        val claim = pendingSaveClaim ?: saveCoordinator.tryClaim()
        pendingSaveClaim = null
        if (claim == null) {
            saveCoordinator.discardPickerResult(outputUri)
            return
        }
        val state = _uiState.value
        val (startTime, endTime) = saveRange(state)

        _uiState.value = state.copy(errorMessage = null, successMessage = null)
        if (!saveCoordinator.save(claim, startTime, endTime, outputUri)) {
            saveCoordinator.release(claim)
            saveCoordinator.discardPickerResult(outputUri)
        }
        // Only after saveRange has read the selection: the collector skipped the fit while the claim was held.
        refitSelectionToBuffer()
    }

    /**
     * When recording is active and the selection end is at the buffer edge, the end snaps to the
     * wall clock so the in-progress segment is included: bufferEndTime trails the clock by up to
     * one live waveform tick. While the selection follows the live edge, its start is re-derived
     * at that moment too (#197): with the picker open the screen is stopped and the window slides
     * only at rotations, so the stored start can be a minute stale, past the free gate's grace.
     * A selection that does not follow keeps its stored start.
     */
    private fun saveRange(state: MainUiState): Pair<Long, Long> {
        // 0 is no selection yet, on a screen whose segments have not loaded: extending that to the
        // clock would save the whole buffer.
        val noSelection = state.selectionEndTime == 0L
        if (noSelection || !state.isRecording || state.selectionEndTime < state.bufferEndTime) {
            return state.selectionStartTime to state.selectionEndTime
        }
        val now = System.currentTimeMillis()
        val start = if (state.selectionFollowsLive) {
            windowStart(now, RecordedTimeline.of(state.segments, now), state)
        } else {
            state.selectionStartTime
        }
        return start to now
    }

    override fun onCleared() {
        // Only a claim whose picker never answered; a save already running keeps its slot.
        releasePendingSaveClaim()
    }

    /**
     * Loads the plans and opens the chooser. A refusal is reported like a refused hand-off, on
     * this screen only.
     */
    fun showPlanChooser() {
        val current = _uiState.value
        // A purchase already on its way to Play would otherwise be joined by a second chooser
        // opening behind Play's sheet.
        if (current.plansLoading || current.purchaseInFlight) return
        val issued = planLoadGeneration
        _uiState.value = current.copy(plansLoading = true)
        viewModelScope.launch {
            try {
                val query = billingRepository.loadSubscriptionPlans()
                if (issued != planLoadGeneration) return@launch
                _uiState.value = when (query) {
                    // The upgrade dialog stays up until there is something to replace it with,
                    // so the tap is never answered by an empty screen.
                    is PlanQuery.Available -> _uiState.value.copy(
                        showUpgradeDialog = false,
                        upgradeReason = null,
                        subscriptionPlans = query.plans
                    )
                    is PlanQuery.Unavailable -> _uiState.value.copy(
                        showUpgradeDialog = false,
                        upgradeReason = null,
                        purchaseError = query.failure
                    )
                }
            } finally {
                // Cleared whatever happened, and unconditionally: the flag means "a load is in
                // flight", not "someone is still listening". Abandonment deliberately leaves it
                // set, so this is always the load that set it. A flag left set would refuse
                // every later tap, which is the dead button again.
                _uiState.value = _uiState.value.copy(plansLoading = false)
            }
        }
    }

    /**
     * Stops listening to a plan load the user has walked away from.
     *
     * It keeps running - see [planLoadGeneration] for why cancelling it would be worse - but its
     * answer no longer reaches the screen. Without this, a chooser or an error dialog arrives
     * with no tap behind it, seconds or minutes later: the cross-screen latching #72 removed,
     * and it must not return through the chooser.
     *
     * A purchase in flight is deliberately untouched: it is not what the dismissed offer started.
     *
     * The load is not re-adoptable, and deliberately so: every Upgrade affordance renders
     * `plansLoading` and is disabled while it is set, so there is no tap to re-adopt it with. The
     * user sees a spinning, disabled button until the abandoned load returns, then a live one
     * whose next tap starts a fresh load that answers them. Publishing the abandoned load's
     * answer instead would raise a chooser with no tap behind it, which is the #72 defect.
     *
     * `plansLoading` stays **set** until the call itself returns. Clearing it here would free the
     * guard in [showPlanChooser] over a load that still holds the repository's purchase mutex, so
     * the next tap would queue behind a load nobody is waiting for and spend its whole timeout
     * budget on the lock - reporting BILLING_UNAVAILABLE over a connection that is working.
     */
    private fun abandonPendingPlanLoad() {
        planLoadGeneration++
    }

    /**
     * The user has left this screen for good - not merely rotated it.
     *
     * This view model outlives its screen: settings sits on top of it in the back stack, so
     * anything left in state here is rendered again on the way back. A configuration change must
     * *not* reach here - the screen is coming straight back, and discarding the chooser (or the
     * load behind it) would make a rotation silently swallow the tap.
     */
    fun onScreenLeft() {
        abandonPendingPlanLoad()
        // Leaving abandons the purchase too - unlike dismissing the offer, which has no business
        // with one. Its answer would otherwise raise a failure dialog on the way back.
        //
        // `purchaseInFlight` is left set for the same reason the load's flag is: it is the only
        // thing stopping a second hand-off, and the first one has *not* been cancelled. Clearing
        // it here let the user leave, come back (or reach settings' own Upgrade), pick the other
        // plan, and be shown two Play sheets - the first for the plan they had moved on from.
        // That is the arbitrary-plan hazard this issue exists to close, reached through the UI.
        purchaseGeneration++
        _uiState.value = _uiState.value.copy(
            // The offer goes too, for the same reason the chooser does: it was raised by a save
            // the user never answered, and leaving it set meant it was waiting on the screen when
            // they came back - a dialog with no tap behind it, which is the defect this whole
            // area is about. The gate decides again on the next save anyway.
            showUpgradeDialog = false,
            upgradeReason = null,
            subscriptionPlans = null,
            purchaseError = null
        )
    }

    fun dismissPlanChooser() {
        _uiState.value = _uiState.value.copy(subscriptionPlans = null)
    }

    /**
     * Hands off to Play for the plan the user picked, and reports back on this screen only.
     * [activity] is null when the screen could not resolve one, which is itself a failed
     * hand-off - saying nothing would be the dead button again.
     */
    fun launchPurchaseFlow(activity: Activity?, plan: SubscriptionPlan) {
        // Two Continue taps delivered before the dialog leaves composition would otherwise start
        // two hand-offs; the second serializes behind the first and reports a failure over a
        // purchase that is going ahead.
        if (_uiState.value.purchaseInFlight) return
        if (activity == null) {
            _uiState.value = _uiState.value.copy(
                subscriptionPlans = null,
                purchaseError = PurchaseFailure.LAUNCH_FAILED
            )
            return
        }
        val issued = purchaseGeneration
        // The chooser stays up, with Continue busy, until Play's sheet is in front of the user.
        // Closing it here left this screen with no dialog, no spinner and nothing disabled for
        // as long as preparing takes - the same silence as a dead button, with a charge at the
        // end of it. The screens render `purchaseInFlight`; only this keeps it on screen.
        _uiState.value = _uiState.value.copy(purchaseInFlight = true)
        viewModelScope.launch {
            try {
                val failure = billingRepository.launchPurchaseFlow(activity, plan)
                if (issued != purchaseGeneration) return@launch
                failure?.let {
                    _uiState.value = _uiState.value.copy(purchaseError = it)
                }
            } finally {
                // Unconditional, like the load's: nothing else clears this flag, so it is always
                // this hand-off's to drop.
                _uiState.value = _uiState.value.copy(
                    purchaseInFlight = false,
                    subscriptionPlans = null
                )
            }
        }
    }

    fun dismissPurchaseError() {
        _uiState.value = _uiState.value.copy(purchaseError = null)
    }

    fun dismissUpgradeDialog() {
        // The load that dialog's Upgrade button started goes with it: an answer still on its way
        // would raise the chooser, or an error, seconds after the user dismissed the offer.
        abandonPendingPlanLoad()
        _uiState.value = _uiState.value.copy(showUpgradeDialog = false, upgradeReason = null)
    }

    fun dismissError() {
        _uiState.value = _uiState.value.copy(errorMessage = null)
    }

    fun dismissSuccess() {
        _uiState.value = _uiState.value.copy(successMessage = null)
    }

    fun dismissRecoveryMessage() {
        cloudSyncManager.dismissRecoveryMessage()
    }

    /** Clearing the field is what releases the collector above to show the next queued failure. */
    fun dismissCloudUploadError() {
        _uiState.value = _uiState.value.copy(cloudUploadError = null)
    }
}

/** [amplitudes] stretched or squeezed to [size] samples, nearest-neighbour; silence when there are none. */
internal fun resample(amplitudes: FloatArray, size: Int): FloatArray {
    if (size <= 0) return floatArrayOf()
    if (amplitudes.size == size) return amplitudes
    if (amplitudes.isEmpty()) return FloatArray(size)
    return FloatArray(size) { i -> amplitudes[(i.toLong() * amplitudes.size / size).toInt()] }
}
