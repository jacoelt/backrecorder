package com.backrecorderapp.ui.keepalive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenFirstAvailableTest {

    private val first = SettingsTarget.Component("com.vendor", "First")
    private val second = SettingsTarget.Component("com.vendor", "Second")

    @Test
    fun opensTheFirstCandidateThatResolvesAndLaunches() {
        val attempted = mutableListOf<SettingsTarget>()

        val opened = openFirstAvailable(
            listOf(first, second),
            canResolve = { true },
            launch = { attempted += it; true }
        )

        assertEquals(first, opened)
        assertEquals(listOf<SettingsTarget>(first), attempted)
    }

    @Test
    fun anUnresolvedVendorScreenIsNeverLaunched() {
        val attempted = mutableListOf<SettingsTarget>()

        val opened = openFirstAvailable(
            listOf(first, second),
            canResolve = { it == second },
            launch = { attempted += it; true }
        )

        assertEquals(second, opened)
        assertEquals(listOf<SettingsTarget>(second), attempted)
    }

    @Test
    fun aVendorScreenThatRefusesToLaunchFallsThroughToTheNext() {
        val opened = openFirstAvailable(
            listOf(first, second),
            canResolve = { true },
            launch = { it != first }
        )

        assertEquals(second, opened)
    }

    @Test
    fun noVendorScreenFallsBackToTheAppDetailsPage() {
        val attempted = mutableListOf<SettingsTarget>()

        val opened = openFirstAvailable(
            listOf(first, second),
            canResolve = { false },
            launch = { attempted += it; true }
        )

        assertEquals(SettingsTarget.AppDetails, opened)
        assertEquals(listOf<SettingsTarget>(SettingsTarget.AppDetails), attempted)
    }

    @Test
    fun anEmptyCandidateListStillOpensTheAppDetailsPage() {
        val opened = openFirstAvailable(emptyList(), canResolve = { true }, launch = { true })

        assertEquals(SettingsTarget.AppDetails, opened)
    }

    @Test
    fun appDetailsMissingFallsBackToTheSettingsApp() {
        val opened = openFirstAvailable(
            listOf(first),
            canResolve = { true },
            launch = { it == SettingsTarget.SystemSettings }
        )

        assertEquals(SettingsTarget.SystemSettings, opened)
    }

    @Test
    fun settingsActionsAreLaunchedWithoutAResolveCheck() {
        val resolved = mutableListOf<SettingsTarget.Component>()

        val opened = openFirstAvailable(
            listOf(SettingsTarget.BatteryOptimizationList),
            canResolve = { resolved += it; false },
            launch = { true }
        )

        assertEquals(SettingsTarget.BatteryOptimizationList, opened)
        assertEquals(emptyList<SettingsTarget.Component>(), resolved)
    }

    @Test
    fun nothingLaunchingReportsNullAndTriesEachTargetOnce() {
        val attempted = mutableListOf<SettingsTarget>()

        val opened = openFirstAvailable(
            listOf(SettingsTarget.BatteryOptimizationList, SettingsTarget.AppDetails),
            canResolve = { true },
            launch = { attempted += it; false }
        )

        assertNull(opened)
        assertEquals(
            listOf(
                SettingsTarget.BatteryOptimizationList,
                SettingsTarget.AppDetails,
                SettingsTarget.SystemSettings
            ),
            attempted
        )
    }
}
