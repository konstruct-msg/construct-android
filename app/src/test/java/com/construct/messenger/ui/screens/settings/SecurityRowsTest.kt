package com.construct.messenger.ui.screens.settings

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.construct.messenger.R
import com.construct.messenger.data.repository.AppLockState
import com.construct.messenger.ui.theme.KonstructMessengerTheme
import com.construct.messenger.viewmodel.SecurityUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Each switch of Security is its whole row: found by the row's words, it has the switch's role and
 * state, and a tap in its middle reaches the row's own handler.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SecurityRowsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val ui = mutableStateOf(SecurityUiState(hasUsername = true))
    private val lock = mutableStateOf(AppLockState(pinEnabled = true, biometricAvailable = true))
    private val changes = mutableListOf<Pair<String, Boolean>>()

    private fun show() = compose.setContent {
        KonstructMessengerTheme {
            SecurityContent(
                ui = ui.value,
                lock = lock.value,
                onPin = {},
                onBiometric = { changes += "biometric" to it },
                onLockDelay = {},
                onNavigateBack = {},
                onRecovery = {},
                onLockdown = { changes += "lockdown" to it },
                onIssuedInvites = {},
                onDiscoverable = { changes += "search" to it },
                onDeliveryReceipts = { changes += "receipts" to it },
            )
        }
    }

    private fun row(title: Int) = compose.onNodeWithText(compose.activity.getString(title)).performScrollTo()

    @Test
    fun aTapOnTheRowIsATapOnItsSwitch() {
        show()
        val isSwitch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        row(R.string.security_use_biometric).assert(isSwitch).assertIsOff().performClick()
        row(R.string.security_lockdown_title).assert(isSwitch).assertIsOff().performClick()
        row(R.string.searchable_toggle_title).assert(isSwitch).assertIsOff().performClick()
        row(R.string.delivery_receipts_toggle_title).assert(isSwitch).assertIsOn().performClick()
        assertEquals(
            listOf("biometric" to true, "lockdown" to true, "search" to true, "receipts" to false),
            changes,
        )
    }

    /** Without an alias search cannot be switched on, but can be switched off; never while it is changing. */
    @Test
    fun searchIsOfferedOnlyWhenItCanChange() {
        ui.value = SecurityUiState(hasUsername = false)
        show()
        row(R.string.searchable_toggle_title).assertIsNotEnabled()
        ui.value = SecurityUiState(hasUsername = false, discoverable = true)
        row(R.string.searchable_toggle_title).assertIsEnabled().assertIsOn()
        ui.value = SecurityUiState(hasUsername = true, busy = true)
        row(R.string.searchable_toggle_title).assertIsNotEnabled()
    }

    @Test
    fun biometricsNeedTheDevicesConsent() {
        lock.value = AppLockState(pinEnabled = true, biometricAvailable = false)
        show()
        row(R.string.security_use_biometric).assertIsNotEnabled()
    }
}
