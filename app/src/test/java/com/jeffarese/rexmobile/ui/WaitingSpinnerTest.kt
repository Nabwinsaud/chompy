package com.jeffarese.rexmobile.ui

import android.provider.Settings
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The spinner of a host being waited on turns in steps, so an unreachable host doesn't keep the display at full rate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WaitingSpinnerTest {
    @get:Rule val rule = createComposeRule()

    private val resolver = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver

    @After
    fun tearDown() {
        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }

    /** How many times something on screen changed over a second, after the spinner has settled in. */
    private fun changesInASecond(): Int {
        rule.mainClock.autoAdvance = false
        rule.setContent { WaitingSpinner() }
        rule.mainClock.advanceTimeBy(1_000)
        var changes = 0
        val observer = Snapshot.registerApplyObserver { changed, _ -> if (changed.isNotEmpty()) changes++ }
        try {
            rule.mainClock.advanceTimeBy(1_000)
        } finally {
            observer.dispose()
        }
        return changes
    }

    @Test
    fun itTurnsSevenOrSoStepsASecondRatherThanEveryFrame() {
        val changes = changesInASecond()
        assertTrue("$changes changes", changes in 6..8)
    }

    @Test
    fun itStandsStillWithAnimationsOff() {
        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        assertEquals(0, changesInASecond())
    }

    @Test
    fun aScreenReaderHearsWaitingRatherThanThreeQuartersDone() {
        rule.setContent { WaitingSpinner() }
        val indeterminate = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)
        rule.onNode(indeterminate).assertExists()
        val determinate = SemanticsMatcher("has a determinate progress") {
            it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.let { info -> info != ProgressBarRangeInfo.Indeterminate } == true
        }
        rule.onAllNodes(determinate).assertCountEquals(0)
    }
}
