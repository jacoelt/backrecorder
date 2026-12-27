package com.backrecorderapp.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.espresso.intent.rule.IntentsRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.backrecorderapp.MainActivity
import com.backrecorderapp.R
import com.backrecorderapp.data.billing.FakeBillingRepository
import com.backrecorderapp.data.billing.SubscriptionStatus
import com.backrecorderapp.data.db.SegmentDao
import com.backrecorderapp.data.db.SegmentEntity
import com.backrecorderapp.data.preferences.AppPreferences
import com.backrecorderapp.data.segment.SegmentManager
import com.backrecorderapp.data.waveform.WaveformRepository
import com.backrecorderapp.service.RecordingService
import com.backrecorderapp.service.recorder.FakeAudioRecorder
import com.backrecorderapp.service.recorder.FakeAudioRecorderFactory
import com.backrecorderapp.testing.PreferenceSnapshot
import com.backrecorderapp.testing.appContext
import com.backrecorderapp.testing.awaitRecordingService
import com.backrecorderapp.testing.cleanUpRule
import com.backrecorderapp.testing.clearRecordedState
import com.backrecorderapp.testing.createNotificationChannels
import com.backrecorderapp.testing.stopRecordingAndSettle
import com.backrecorderapp.ui.components.WAVEFORM_CANVAS_TEST_TAG
import com.backrecorderapp.util.TimeUtils
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import javax.inject.Inject

/**
 * The first critical flow of the automated test environment (jacoelt/backrecorder#39): record,
 * select a range on the waveform, save a clip.
 *
 * It drives the real `MainScreen` — the record button, a time-preset chip, real drags on the
 * `WaveformView` handle zones, the save FAB — and only the two things a test process cannot
 * supply are replaced: the microphone (by `FakeAudioRecorderFactory`, which still writes real
 * MPEG-4/AAC) and the system file picker (by an Espresso-Intents stub answering with a file the
 * test can read back).
 *
 * ### What it is built to catch
 *
 * - **Minute snapping on the drag handles.** The start handle floors to a minute boundary and the
 *   end handle ceils. The assertions are on the resulting times, not on "a save happened": the
 *   span label pins the span between the two drags, and the save filename carries
 *   `selectionStartTime` at second resolution. By then the selection follows the live edge and
 *   slides as a window (#197), so the filename pins the floored start plus the slide, which is
 *   seconds where a missing floor would add half a minute.
 * - **The end handle reaching the currently-recording minute.** Dragged to the right edge it
 *   clamps to `bufferEndTime`, which sits inside the live segment — past the last complete one.
 * - **The in-progress segment being flushed and saved.** `SaveRecordingUseCase` asks
 *   `RecordingFlusher` to finalize the open segment. The saved MP4 is then checked against a
 *   length *lower bound* that the completed history alone cannot reach — not a true range
 *   check, but enough to tell a flushed save from one that silently dropped the live segment,
 *   which is the shape "the last minute is not saved" took when it shipped (#22).
 *
 * Preset chips are asserted **not** to snap: `eb92752` (#21) made them select an exact duration
 * from the recording edge, so the "5 min" chip selects exactly five minutes.
 *
 * ### Why the buffer is seeded
 *
 * Minute snapping needs a buffer several minutes wide, and recording one in real time would make
 * this test take a quarter of an hour. The history is therefore written straight to the database
 * as completed one-minute segments backed by real (short) MP4 files, and only the final, live
 * segment comes from the service.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class RecordSelectSaveFlowTest {

    @Inject lateinit var recorderFactory: FakeAudioRecorderFactory
    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var segmentDao: SegmentDao
    @Inject lateinit var billingRepository: FakeBillingRepository
    @Inject lateinit var segmentManager: SegmentManager
    @Inject lateinit var waveformRepository: WaveformRepository

    private val preferences = PreferenceSnapshot()

    /** Start of the seeded buffer: a wall-clock minute boundary, so snapped times are exact. */
    private var bufferStart = 0L

    /**
     * When the service opened the live segment, once it has and the UI has caught up. It is then
     * also a floor for the waveform's right edge, which tightens [bufferRangeBounds].
     */
    private var liveSegmentStart = 0L

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    /** `RECORD_AUDIO` gates the microphone foreground service type, not the hardware. */
    @get:Rule(order = 1)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS
    )

    /**
     * Owns the cleanup, and sits outside the seeding rule so it runs even when seeding throws
     * part-way. `ExternalResource` skips its own `after()` when its `before()` failed, so a rule
     * that both seeds and cleans up would leave segment rows, cache files and a flipped
     * `disclaimerAccepted` behind for whichever test runs next.
     */
    @get:Rule(order = 2)
    val cleanUpAfterwards = cleanUpRule(hiltRule) {
        try {
            // `onDestroy` clears `isRunning` before it finishes finalizing, so clearing the cache
            // underneath a segment still being written would leave its row.
            runBlocking { stopRecordingAndSettle(recorderFactory) }
        } finally {
            recorderFactory.reset()
            clearRecordedState(segmentDao, SAVED_CLIP_NAME)
            runBlocking { preferences.restoreAll() }
        }
    }

    /**
     * Seeds before the compose rule launches the activity. `NavGraph` fixes its start destination
     * from `disclaimerAccepted` on first composition and `MainScreen` reads the segment buffer as
     * soon as it composes, so both have to be in place by now — a `@Before` method runs too late.
     * Preferences go through [AppPreferences] rather than the backing file, which the
     * `preferencesDataStore` delegate caches in-process.
     */
    @get:Rule(order = 3)
    val seedBuffer = object : ExternalResource() {
        override fun before() {
            recorderFactory.reset()
            // The free tier's save window is what this flow runs under, so pin it rather than
            // inherit whatever a sibling test last set on the shared fake.
            billingRepository.setStatus(SubscriptionStatus.FREE)
            clearRecordedState(segmentDao, SAVED_CLIP_NAME)
            createNotificationChannels()
            runBlocking {
                preferences.capture(
                    appPreferences.disclaimerAccepted,
                    appPreferences::setDisclaimerAccepted
                )
                preferences.capture(
                    appPreferences.wasRecordingBeforeShutdown,
                    appPreferences::setWasRecordingBeforeShutdown
                )
                appPreferences.setDisclaimerAccepted(true)
                preferences.capture(appPreferences.privacyChoicesMade, appPreferences::setPrivacyChoicesMade)
                appPreferences.setPrivacyChoicesMade(true)
            }
            bufferStart = seedHistory()
        }
    }

    @get:Rule(order = 4)
    val composeRule = createAndroidComposeRule<MainActivity>()

    /**
     * Innermost, so Espresso is not intercepting while the compose rule launches the activity —
     * it only has to be recording by the time the test body opens the save picker.
     */
    @get:Rule(order = 5)
    val intentsRule = IntentsRule()

    @Test
    fun recordThenSelectOnTheWaveformThenSaveWritesTheSelectedRangeIncludingTheLiveMinute() {
        val savedFile = File(appContext.cacheDir, SAVED_CLIP_NAME).also { it.delete() }
        val expectedStart = bufferStart + SELECTION_START_OFFSET_MS
        val expectedEnd = bufferStart + SELECTION_END_OFFSET_MS

        awaitText(composeRule.activity.getString(R.string.select_time_range))
        composeRule.onNodeWithText(NOT_RECORDING).assertExists()

        // ---- record ---------------------------------------------------------------------------
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.start_recording))
            .performClick()
        awaitText(RECORDING)
        runBlocking {
            awaitRecordingService(running = true)
        }
        // Real AAC in the live segment, long enough that its presence in the saved clip is a
        // measurement rather than a judgement call against the history segments.
        recorderFactory.awaitRecorder(index = 0).feed(LIVE_FEED_MS)
        // The service's own record of when the live segment opened. Taken from the database
        // rather than the clock, because the test only learns that recording started some time
        // after it actually did.
        liveSegmentStart = runBlocking { liveSegmentRows().single().startTime }
        assertTrue(
            "The live segment opened only ${liveSegmentStart - historyEnd()}ms after the seeded " +
                "history ended, which is inside the slack the duration label's truncation costs, " +
                "so the clamp assertion below could not discriminate",
            liveSegmentStart - historyEnd() > LABEL_TRUNCATION_SLACK_MS
        )

        // ---- a time-preset chip -----------------------------------------------------------------
        // Presets select an exact duration from the recording edge (#21) — deliberately not
        // minute-snapped, unlike the handles below.
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.preset_5_min))
            .performClick()
        composeRule.waitForIdle()
        // A preset ends on the live edge and then slides with it as a window of its exact length
        // (#197), so only the label's whole-second truncation separates the reading from five
        // minutes — never the minute a snapped range would add, nor a span that grew.
        val presetDurationMs = selectedDurationMs()
        assertTrue(
            "The 5 min preset must select exactly five minutes, not a snapped or growing range " +
                "(got ${presetDurationMs}ms)",
            presetDurationMs in 5 * MINUTE_MS - LABEL_TRUNCATION_SLACK_MS..5 * MINUTE_MS
        )

        // ---- drag the handles -------------------------------------------------------------------
        // "All" first, so both handles sit at a known edge of the canvas for the drags to start
        // from: the start handle at fraction 0 and the end handle at fraction 1.
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.preset_all))
            .performClick()
        composeRule.waitForIdle()

        // The waveform's right edge must show the live segment, not the end of the seeded
        // history — `MainScreen` passing a stale `bufferEndTime` would otherwise go unnoticed,
        // since the clamp itself lives in the view model. Both preset clicks have moved the
        // selection labels into the current minute, so the stale text can only come from the
        // buffer-end label. It also licenses the tighter bound in `bufferRangeBounds`.
        // Checked first, because "the stale text is gone" would also hold for labels that never
        // composed at all.
        assertTextExists("The waveform never drew its labels", TimeUtils.formatTime(bufferStart))
        composeRule.waitUntil(
            "the waveform's right edge to leave the seeded history behind",
            TIMEOUT_MS
        ) {
            composeRule
                .onAllNodesWithText(TimeUtils.formatTime(historyEnd() - SEGMENT_GAP_MS))
                .fetchSemanticsNodes()
                .isEmpty()
        }

        assertCanvasGeometry()

        // The end first: while it sits on the live edge the selection slides as a window (#197),
        // so a start dragged before it would drift off its minute before the span is read.
        dragHandle(
            isStart = false,
            fromFraction = 1f,
            toFraction = fractionLandingIn(SELECTION_END_OFFSET_MS, snapsUp = true)
        )
        dragHandle(
            isStart = true,
            fromFraction = renderedFraction(selectionStartOffset()),
            toFraction = fractionLandingIn(SELECTION_START_OFFSET_MS, snapsUp = false)
        )
        composeRule.waitForIdle()

        assertEquals(
            "Both handles snap to minute boundaries, so the span must be a whole number of minutes",
            expectedEnd - expectedStart,
            selectedDurationMs()
        )
        assertTextExists(
            "Start handle label should read the floored minute",
            TimeUtils.formatTime(expectedStart)
        )
        assertTextExists(
            "End handle label should read the ceiled minute",
            TimeUtils.formatTime(expectedEnd)
        )

        // ---- the end handle must reach the currently-recording minute ---------------------------
        // Dragged to the right edge the ceil overshoots the buffer, so the clamp to bufferEndTime
        // decides — and bufferEndTime sits inside the live segment, past the last complete minute.
        // Once the end is back on the edge the start slides until the save, eating history audio,
        // so the live segment must already span all its fed audio by then: the save trims it at
        // its own wall-clock length, and only then is the live share a known quantity.
        while (System.currentTimeMillis() - liveSegmentStart < LIVE_FEED_MS + LIVE_SPAN_SLACK_MS) {
            Thread.sleep(100)
        }
        val followSince = System.currentTimeMillis()
        dragHandle(
            isStart = false,
            fromFraction = renderedFraction(SELECTION_END_OFFSET_MS),
            toFraction = 1f
        )
        composeRule.waitForIdle()
        val liveEnd = expectedStart + selectedDurationMs()
        assertTrue(
            "End handle stopped ${liveSegmentStart - liveEnd}ms before the live segment opened, " +
                "so it never reached the currently-recording minute",
            // The duration label truncates to whole seconds, hence the slack — which the guard
            // on the live segment's own offset above keeps smaller than the gap being proven.
            liveEnd + LABEL_TRUNCATION_SLACK_MS >= liveSegmentStart
        )
        assertTrue(
            "Selection ran past the recording edge",
            liveEnd <= System.currentTimeMillis()
        )

        // The selection must really span the tail of the history plus the live segment, or the
        // audio-length bound below would be measuring the wrong thing.
        // The service rotates on its own 60 s timer as well, and a run slow enough to cross one
        // would shift every count below. Snapshot instead of assuming, so an extra rotation is
        // reported as what it is rather than as a missing flush.
        val liveRowsBeforeSave = runBlocking { liveSegmentRows() }
        val openRowBeforeSave = liveRowsBeforeSave.last()
        val finalizedBeforeSave = recorderFactory.finalizedCount()
        val covered = runBlocking {
            segmentManager.getSegmentsInRange(expectedStart, System.currentTimeMillis())
        }
        assertEquals(
            "Unexpected segments under the selection: " + covered.joinToString { segment ->
                "+${(segment.startTime - bufferStart) / 1000}s complete=${segment.isComplete}"
            },
            EXPECTED_COVERED_HISTORY_SEGMENTS + liveRowsBeforeSave.size,
            covered.size
        )

        // ---- save ---------------------------------------------------------------------------------
        Intents.intending(hasAction(Intent.ACTION_CREATE_DOCUMENT)).respondWith(
            Instrumentation.ActivityResult(
                Activity.RESULT_OK,
                Intent().setData(Uri.fromFile(savedFile))
            )
        )
        composeRule.onNodeWithContentDescription(SAVE_FAB).performClick()

        // The picker's requested filename is built from selectionStartTime at second resolution,
        // which is the only exact read of the snapped start that the UI offers.
        composeRule.waitUntil("the save picker to be opened", TIMEOUT_MS) {
            // The gate blocks a selection older than its free-tier window. That only happens here
            // if the run outran the seeded history, and without this it would arrive as a bare
            // timeout on a picker that was never opened.
            check(
                composeRule
                    .onAllNodesWithText(composeRule.activity.getString(R.string.upgrade_save_title))
                    .fetchSemanticsNodes()
                    .isEmpty()
            ) {
                "The save was gated as exceeding the free-tier window — the run took so long " +
                    "that the seeded selection aged out of it"
            }
            createDocumentTitles().isNotEmpty()
        }
        val followedMs = System.currentTimeMillis() - followSince
        assertTrue(
            "The selection followed the live edge for ${followedMs}ms, longer than the audio " +
                "seeded under its start, so the save would trim from past the end of it",
            followedMs < FOLLOWED_START_FEED_MS
        )
        // The end has been back on the live edge since the last drag, so the start has slid
        // along with it for at most that long — where a missing floor would leave it half a
        // minute out.
        val startSlideMs = savedStartFromFilename(createDocumentTitles().last()) - expectedStart
        assertTrue(
            "Save filename must carry the floored start of the selection, slid only by how long " +
                "the selection followed the live edge (slid ${startSlideMs}ms in ${followedMs}ms)",
            startSlideMs in 0..followedMs + LABEL_TRUNCATION_SLACK_MS
        )

        assertEquals("The save reported a failure", SAVE_SUCCESS, awaitSaveOutcome())

        // ---- what the flush did ---------------------------------------------------------------------
        // Identify the flushed segment by id rather than by counting. The service's 60s timer can
        // also fire inside the save window, and an exact count would read that as a flush defect.
        assertTrue(
            "The save finalized no segment at all",
            recorderFactory.finalizedCount() > finalizedBeforeSave
        )
        assertTrue(
            "Flushing rotates rather than stops — the service must still be recording",
            RecordingService.isRunning.value
        )
        val liveRows = runBlocking { liveSegmentRows() }
        val flushedRow = liveRows.single { it.id == openRowBeforeSave.id }
        assertTrue(
            "The segment that was open when the save started was never finalized",
            flushedRow.isComplete
        )
        assertTrue(
            "The flush left no open segment behind, so recording did not continue",
            !liveRows.last().isComplete && liveRows.last().id != flushedRow.id
        )

        // ---- what landed on disk -----------------------------------------------------------------
        assertTrue("Nothing was written to the picked destination", savedFile.length() > 0)
        val savedAudioUs = lastAudioSampleUs(savedFile)
        // The save takes its start when the picker answers, so the slid start trims the first
        // segment from somewhere between the filename's slide and the whole follow time. History
        // alone reaches at most the first; with the live segment the clip reaches at least the
        // second, less a frame per joined file.
        val historyAudioMs = (EXPECTED_COVERED_HISTORY_SEGMENTS - 1) * HISTORY_FEED_MS
        val historyOnlyMaxUs = 1000L * (FOLLOWED_START_FEED_MS - startSlideMs + historyAudioMs)
        val withLiveMinUs = 1000L * (
            FOLLOWED_START_FEED_MS - (followedMs + SAVE_START_LAG_MS) + historyAudioMs +
                LIVE_FEED_MS - CONCATENATION_LOSS_MS
            )
        assertTrue(
            "The run took ${followedMs}ms from the last drag to the picker, too long for the clip " +
                "length to tell a save with the live segment ($withLiveMinUs us at least) from " +
                "one without it ($historyOnlyMaxUs us at most)",
            withLiveMinUs > historyOnlyMaxUs
        )
        assertTrue(
            "Saved clip holds only ${savedAudioUs}us against ${historyOnlyMaxUs}us of history — " +
                "too short to contain the live segment, so the final in-progress minute was not " +
                "flushed into the save",
            savedAudioUs > (historyOnlyMaxUs + withLiveMinUs) / 2
        )

        // ---- and plain stop still works -------------------------------------------------------------
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.stop_recording))
            .performClick()
        awaitText(NOT_RECORDING)
        runBlocking {
            awaitRecordingService(running = false)
        }
    }

    // ---- seeding -----------------------------------------------------------------------------------

    /**
     * Writes [HISTORY_SEGMENTS] completed one-minute segments ending at the last minute boundary,
     * and returns the start of the first — itself a minute boundary, so every snapped time the
     * test expects is an exact offset from it.
     *
     * Each row's `endTime` stops [SEGMENT_GAP_MS] short of the next row's start, as a real
     * finalize does. That also keeps `getSegmentsInRange` from pulling in the segment *before* a
     * selection beginning exactly on a boundary — which would otherwise be trimmed from an offset
     * past the end of its (deliberately short) audio and produce an empty track.
     */
    private fun seedHistory(): Long {
        // The live segment must open well clear of the history's end, which is what makes the
        // end-handle clamp assertion discriminate instead of passing on a coincidence — but under
        // a minute after it, or the two are separate sessions with a pause marker between them
        // (#239) and the drags below, aimed on a straight time axis, land somewhere else. So seed
        // only in the first part of a minute, waiting for the next one when it is too late.
        // The long clip is encoded first: it takes seconds, which would come out of that minute.
        val longClip = File(appContext.cacheDir, "seeded_long_clip.m4a")
        writeShortSegment(longClip, FOLLOWED_START_FEED_MS)
        var now = System.currentTimeMillis()
        if (now % MINUTE_MS !in MIN_LIVE_SEGMENT_GAP_MS..MAX_SEEDING_OFFSET_MS) {
            Thread.sleep((MINUTE_MS - now % MINUTE_MS + MIN_LIVE_SEGMENT_GAP_MS + 500).mod(MINUTE_MS))
            now = System.currentTimeMillis()
        }
        val historyEnd = (now / MINUTE_MS) * MINUTE_MS
        val start = historyEnd - HISTORY_SPAN_MS
        runBlocking {
            for (index in 0 until HISTORY_SEGMENTS) {
                val segmentStart = start + index * MINUTE_MS
                val prepared = segmentManager.prepareSegment(segmentStart)
                val audioFile = prepared.audioFile
                val waveformFile = prepared.waveformFile
                // The selection's first segment carries enough audio for its start to slide into
                // (#197); every other one stays short to keep seeding fast.
                if (index * MINUTE_MS == SELECTION_START_OFFSET_MS) {
                    longClip.copyTo(audioFile)
                    longClip.delete()
                } else {
                    writeShortSegment(audioFile, HISTORY_FEED_MS)
                }
                waveformRepository.saveAmplitudes(waveformFile, List(WAVEFORM_SAMPLES) { 0.5f })
                segmentDao.insert(
                    SegmentEntity(
                        id = prepared.id,
                        filePath = audioFile.absolutePath,
                        waveformPath = waveformFile.absolutePath,
                        startTime = segmentStart,
                        endTime = segmentStart + MINUTE_MS - SEGMENT_GAP_MS,
                        durationMs = MINUTE_MS - SEGMENT_GAP_MS,
                        isComplete = true
                    )
                )
            }
        }
        return start
    }

    /**
     * A real MPEG-4/AAC file, from the same encoder the service's fake recorder uses, so
     * `MediaExtractor` reads the seeded history exactly as it reads a recorded segment. Short on
     * purpose, except where a slid start trims from an offset into one.
     */
    private fun writeShortSegment(file: File, feedMs: Long) {
        val recorder = FakeAudioRecorder()
        recorder.start(file)
        // The fake releases its encoder and muxer only in stop(), so a throw from feed() would
        // otherwise strand native resources for the rest of the instrumentation run.
        try {
            recorder.feed(feedMs)
        } finally {
            recorder.stop()
        }
    }

    /** End of the seeded history — a wall-clock minute boundary. */
    private fun historyEnd(): Long = bufferStart + HISTORY_SPAN_MS

    /** The rows the recording service wrote, in start order — everything past the seeded history. */
    private suspend fun liveSegmentRows(): List<SegmentEntity> =
        segmentDao.getAllSegments().first().filter { it.startTime > bufferStart + HISTORY_SPAN_MS }

    // ---- aiming at the waveform ---------------------------------------------------------------------

    /**
     * What the waveform's time range can currently be, as `[lowest, highest]`.
     *
     * `MainViewModel` sets `bufferEndTime` to the wall clock of whichever emission it last
     * collected, so the right edge is somewhere between the end of the seeded history and now. The
     * test cannot read it, but both bounds are known, and that is enough to aim a drag.
     *
     * Once the buffer-end label has stopped showing the seeded history's end, the live segment
     * must be in the collected list — it is the only row whose end is the wall clock — so the
     * floor tightens to its start, which removes the up-to-a-minute slack of the seeding floor.
     */
    private fun bufferRangeBounds(): Pair<Long, Long> {
        val low = if (liveSegmentStart > 0) {
            liveSegmentStart - bufferStart
        } else {
            HISTORY_SPAN_MS - SEGMENT_GAP_MS
        }
        return low to (System.currentTimeMillis() - bufferStart)
    }

    /**
     * The fraction of the canvas width to drag a handle to so the snap lands on [targetOffsetMs]
     * past [bufferStart], whatever the right edge turns out to be.
     *
     * A floor needs the raw time anywhere in `[target, target + 1min)`, a ceil anywhere in
     * `(target - 1min, target]`; aiming at the middle of that window leaves the widest margin for
     * the unknown right edge. The bounds are asserted, so a machine slow enough to invalidate
     * them says so instead of failing on an off-by-a-minute mystery.
     */
    private fun fractionLandingIn(targetOffsetMs: Long, snapsUp: Boolean): Float {
        val (rangeLow, rangeHigh) = bufferRangeBounds()
        val aim = if (snapsUp) targetOffsetMs - MINUTE_MS / 2 else targetOffsetMs + MINUTE_MS / 2
        val fraction = aim.toFloat() / ((rangeLow + rangeHigh) / 2f)
        val rawLow = fraction * rangeLow
        val rawHigh = fraction * rangeHigh
        val windowLow = if (snapsUp) targetOffsetMs - MINUTE_MS else targetOffsetMs
        val windowHigh = if (snapsUp) targetOffsetMs else targetOffsetMs + MINUTE_MS
        assertTrue(
            "The waveform's right edge has drifted too far (range ${rangeLow}..${rangeHigh}ms) " +
                "for a drag to $targetOffsetMs to be unambiguous: raw lands in " +
                "${rawLow.toLong()}..${rawHigh.toLong()}ms, outside $windowLow..$windowHigh",
            rawLow > windowLow && rawHigh < windowHigh
        )
        return fraction
    }

    /**
     * Where a handle sitting [offsetMs] past [bufferStart] is drawn, so a second drag can grab it.
     *
     * A handle is redrawn at the fraction of its *snapped* time, not of the fraction it was
     * dragged to. The midpoint of the possible fractions is well inside `WaveformView`'s 32.dp hit
     * width for any right edge this test tolerates.
     */
    private fun renderedFraction(offsetMs: Long): Float {
        val (rangeLow, rangeHigh) = bufferRangeBounds()
        return (offsetMs.toFloat() / rangeLow + offsetMs.toFloat() / rangeHigh) / 2f
    }

    /**
     * Drags one waveform handle from [fromFraction] to [toFraction] of the canvas width.
     *
     * `WaveformView` runs a custom `awaitEachGesture` loop in which the start handle owns the top
     * half and the end handle the bottom half, so the press has to land in the right half.
     */
    private fun dragHandle(isStart: Boolean, fromFraction: Float, toFraction: Float) {
        val before = selectedDurationMs()
        injectDrag(isStart, fromFraction, toFraction)
        composeRule.waitForIdle()
        // A press that lands outside both hit zones is returned unconsumed and the drag is
        // silently a no-op, which would otherwise surface several assertions later as a bogus
        // snapping or clamp failure.
        assertTrue(
            "The press at fraction $fromFraction did not grab the " +
                "${if (isStart) "start" else "end"} handle — the selection is unchanged",
            selectedDurationMs() != before
        )
    }

    private fun injectDrag(isStart: Boolean, fromFraction: Float, toFraction: Float) {
        composeRule.onNodeWithTag(WAVEFORM_CANVAS_TEST_TAG).performTouchInput {
            val labelPx = LABEL_ROW_HEIGHT_DP.dp.toPx()
            val zonePx = HANDLE_ZONE_HEIGHT_DP.dp.toPx()
            val y = if (isStart) labelPx + zonePx / 2f else height - labelPx - zonePx / 2f
            val fromX = (fromFraction * width).coerceIn(1f, width - 1f)
            val toX = (toFraction * width).coerceIn(1f, width - 1f)
            down(Offset(fromX, y))
            moveTo(Offset((fromX + toX) / 2f, y))
            moveTo(Offset(toX, y))
            up()
        }
    }

    /**
     * The canvas must be laid out at its full height and fully on screen before any drag.
     * `performTouchInput` works in the node's *visible* box, so a clipped canvas would quietly
     * put the end-handle press on the waveform body instead of the handle zone.
     */
    private fun assertCanvasGeometry() {
        val canvas = composeRule.onNodeWithTag(WAVEFORM_CANVAS_TEST_TAG)
        canvas.performScrollTo()
        canvas.assertIsDisplayed()
        val expectedHeight = with(composeRule.density) {
            (LABEL_ROW_HEIGHT_DP + HANDLE_ZONE_HEIGHT_DP + WAVEFORM_BODY_HEIGHT_DP +
                HANDLE_ZONE_HEIGHT_DP + LABEL_ROW_HEIGHT_DP).dp.roundToPx()
        }
        // `boundsInRoot`, not `size`: the latter is the unclipped layout height, so a canvas the
        // scrolling Column has cut off would pass while `performTouchInput` — which works in the
        // visible box — put the end-handle press on the waveform body instead of its zone.
        val visibleHeight = canvas.fetchSemanticsNode().boundsInRoot.height.roundToInt()
        assertTrue(
            "The waveform canvas is ${visibleHeight}px tall on screen, not ${expectedHeight}px — " +
                "it is clipped, or WaveformView's zone geometry changed and this test's copy of " +
                "it is stale",
            abs(visibleHeight - expectedHeight) <= 1
        )
    }

    // ---- reading the UI back --------------------------------------------------------------------------

    /**
     * The span label, parsed — the UI's own report of the selected span. It reads "Selected: m:ss",
     * or "Last m:ss · following live" while the selection follows the live edge (#197).
     */
    private fun selectedDurationMs(): Long {
        val activity = composeRule.activity
        val selected = activity.getString(R.string.waveform_selection_length, "").trim()
        val following = activity.getString(R.string.waveform_selection_following_live, "")
            .substringAfter("  ").trim()
        val text = composeRule
            .onNode(
                hasText(selected, substring = true) or hasText(following, substring = true),
                useUnmergedTree = true
            )
            .fetchSemanticsNode()
            .config[SemanticsProperties.Text]
            .joinToString("") { it.text }
        val duration = DURATION_PATTERN.find(text)?.value ?: error("No duration in label '$text'")
        val parts = duration.split(":").map { it.toLong() }
        return when (parts.size) {
            2 -> (parts[0] * 60 + parts[1]) * 1000L
            3 -> ((parts[0] * 60 + parts[1]) * 60 + parts[2]) * 1000L
            else -> error("Unparseable selection duration '$text'")
        }
    }

    /** Where the selection started when the picker opened, read back from its suggested name. */
    private fun savedStartFromFilename(title: String): Long {
        val stamp = title.removePrefix("recording_").removeSuffix(".m4a")
        return SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).parse(stamp)?.time
            ?: error("Unparseable save filename '$title'")
    }

    /**
     * Where the start handle sits once the end has been dragged to [SELECTION_END_OFFSET_MS]: a
     * few seconds past the buffer's start, where "All" put it before the window slid.
     */
    private fun selectionStartOffset(): Long = SELECTION_END_OFFSET_MS - selectedDurationMs()

    private fun createDocumentTitles(): List<String> = Intents.getIntents()
        .filter { it.action == Intent.ACTION_CREATE_DOCUMENT }
        .mapNotNull { it.getStringExtra(Intent.EXTRA_TITLE) }

    /**
     * The snackbar the save produced, success or failure. Both are waited for together so a save
     * that errored reports its own message instead of timing out on the success text.
     */
    private fun awaitSaveOutcome(): String {
        var outcome: String? = null
        composeRule.waitUntil("the save to report an outcome", SAVE_TIMEOUT_MS) {
            outcome = SAVE_OUTCOME_TEXTS.firstNotNullOfOrNull { candidate ->
                composeRule
                    .onAllNodesWithText(candidate, substring = true)
                    .fetchSemanticsNodes()
                    .firstOrNull()
                    ?.config
                    ?.get(SemanticsProperties.Text)
                    ?.joinToString("") { it.text }
            }
            outcome != null
        }
        return outcome ?: error("No save outcome was shown")
    }

    private fun awaitText(text: String, timeoutMs: Long = TIMEOUT_MS) {
        composeRule.waitUntil("'$text' to appear", timeoutMs) {
            composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertTextExists(message: String, text: String) {
        assertTrue(
            "$message — no node reads '$text'",
            composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        )
    }

    // ---- reading the saved clip -----------------------------------------------------------------------

    /** Presentation time of the last audio sample, which is how long the saved clip really is. */
    private fun lastAudioSampleUs(file: File): Long {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
                    .orEmpty().startsWith("audio/")
            }
            assertTrue("Saved clip has no audio track", track != null)
            extractor.selectTrack(track!!)

            val buffer = ByteBuffer.allocate(SAMPLE_BUFFER_BYTES)
            var samples = 0
            var lastSampleUs = 0L
            // MediaExtractor signals end of stream with -1; a legitimately zero-size sample
            // would end the scan early under a `> 0` bound and under-report the clip.
            while (extractor.readSampleData(buffer, 0) >= 0) {
                samples++
                lastSampleUs = extractor.sampleTime
                extractor.advance()
            }
            assertTrue("Saved clip holds no readable samples", samples > 0)
            return lastSampleUs
        } finally {
            extractor.release()
        }
    }

    private companion object {
        const val MINUTE_MS = 60_000L

        /**
         * Twelve minutes of history. Wide enough that a drag aimed at the middle of a minute still
         * lands in it however far the live edge has moved on, and recent enough that the selection
         * below stays inside the free tier's 15-minute save limit.
         */
        const val HISTORY_SEGMENTS = 12
        const val HISTORY_SPAN_MS = HISTORY_SEGMENTS * MINUTE_MS

        const val SELECTION_START_OFFSET_MS = 4 * MINUTE_MS
        const val SELECTION_END_OFFSET_MS = 6 * MINUTE_MS

        /** History segments 4..11; the earlier ones end before the selection starts. */
        const val EXPECTED_COVERED_HISTORY_SEGMENTS = 8

        /**
         * How far past the seeded history the live segment must open. The duration label reads
         * whole seconds, so the end-handle clamp is asserted with a second of slack; the gap it
         * proves has to be wider than that slack or the assertion would hold either way.
         */
        const val MIN_LIVE_SEGMENT_GAP_MS = 3_000L

        /** Leaves the app 25 s to start recording before the history and the live audio part (#239). */
        const val MAX_SEEDING_OFFSET_MS = 35_000L
        const val LABEL_TRUNCATION_SLACK_MS = 1_000L

        /** Mirrors `WaveformView`'s private zone geometry, so a press lands on a handle tab. */
        const val LABEL_ROW_HEIGHT_DP = 20
        const val HANDLE_ZONE_HEIGHT_DP = 32
        const val WAVEFORM_BODY_HEIGHT_DP = 150

        const val HISTORY_FEED_MS = 400L
        const val LIVE_FEED_MS = 10_000L

        /** Clear of the live segment's fed audio before the last drag, so the save keeps all of it. */
        const val LIVE_SPAN_SLACK_MS = 1_000L

        /** How much later than the picker's launch the save can take its start. */
        const val SAVE_START_LAG_MS = 1_000L

        /** About one AAC frame (≤64 ms) lost per joined file, plus the trim's boundary frames. */
        const val CONCATENATION_LOSS_MS = 1_000L

        /**
         * Audio under the selection's first segment, for its start to slide into while the
         * selection follows the live edge before the save; short of the row's whole minute.
         */
        const val FOLLOWED_START_FEED_MS = 50_000L
        const val WAVEFORM_SAMPLES = 50

        /** A real finalize never lands exactly on the next segment's start either. */
        const val SEGMENT_GAP_MS = 100L

        const val SAVED_CLIP_NAME = "e2e_saved_recording.m4a"
        const val NOT_RECORDING = "Not recording"
        const val RECORDING = "Recording"
        val DURATION_PATTERN = Regex("""\d+(:\d{2}){1,2}""")
        const val SAVE_FAB = "Save Recording"
        const val SAVE_SUCCESS = "Recording saved successfully"

        /**
         * Matched as substrings, so a failed save reports its own snackbar rather than timing out
         * on the success text. Since jacoelt/backrecorder#47 a flush that never completes is
         * bounded too: it surfaces as the timeout snackbar below rather than hanging the save.
         */
        val SAVE_OUTCOME_TEXTS = listOf(
            SAVE_SUCCESS,
            "No recorded data found",
            "Failed to finalize in-progress recording",
            "Timed out waiting for the in-progress recording"
        )

        const val SAMPLE_BUFFER_BYTES = 64 * 1024
        const val TIMEOUT_MS = 30_000L
        const val SAVE_TIMEOUT_MS = 60_000L
    }
}
