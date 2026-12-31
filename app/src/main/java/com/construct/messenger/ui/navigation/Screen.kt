package com.construct.messenger.ui.navigation

import android.net.Uri

sealed class Screen(val route: String) {
    data object Splash : Screen("splash")
    data object Onboarding : Screen("onboarding")
    /** Sign in to an existing account with its recovery phrase. */
    data object ExistingIdentity : Screen("existing_identity")
    data object Restore : Screen("restore")
    /** Join an existing account as a new device. */
    data object JoinAccount : Screen("join_account")
    /** "Can't connect?" before any account: a VEIL access code, scanned or pasted. */
    data object VeilBootstrap : Screen("veil_bootstrap")
    data object VeilBootstrapScan : Screen("veil_bootstrap/scan")

    /** Post-registration product guide. [fromSettings] = replay (returns back instead of Main). */
    data object Orientation : Screen("orientation?fromSettings={fromSettings}") {
        fun createRoute(fromSettings: Boolean = false) = "orientation?fromSettings=$fromSettings"
    }

    /** [startTab] selects the initial tab (0 = Chats … 1 = Synaps). */
    data object Main : Screen("main?startTab={startTab}") {
        fun createRoute(startTab: Int = 0) = "main?startTab=$startTab"
    }
    data object Chat : Screen("chat/{contactId}") {
        fun createRoute(contactId: String) = "chat/${Uri.encode(contactId)}"
    }
    /** A contact's profile: identity, safety numbers, block / report / remove. */
    data object Contact : Screen("contact/{contactId}?fromChat={fromChat}") {
        fun createRoute(contactId: String, fromChat: Boolean = false) =
            "contact/${Uri.encode(contactId)}?fromChat=$fromChat"
    }
    /** The media of the chat with a contact — photos and videos, files (todo 327). */
    data object ChatMedia : Screen("media/{contactId}") {
        fun createRoute(contactId: String) = "media/${Uri.encode(contactId)}"
    }
    /** The calls with a contact, from their card — the Calls tab gave way on 2026-11-26. */
    data object ContactCalls : Screen("calls/{contactId}") {
        fun createRoute(contactId: String) = "calls/${Uri.encode(contactId)}"
    }
    /** The chat with a contact's past account: handed over to them, or taken from them (todo 466). */
    data object SharedChat : Screen("shared-chat/{contactId}?giving={giving}") {
        const val CONTACT = "contactId"
        const val GIVING = "giving"

        fun give(contactId: String) = "shared-chat/${Uri.encode(contactId)}?giving=true"

        fun take(contactId: String) = "shared-chat/${Uri.encode(contactId)}?giving=false"
    }
    /** Safety numbers with a contact, one per device of theirs. */
    data object SafetyNumbers : Screen("safety/{contactId}") {
        fun createRoute(contactId: String) = "safety/${Uri.encode(contactId)}"
    }
    /** Settings → profile row: alias, fingerprint, account id, sign out. */
    data object Account : Screen("settings/account")
    /** The account's devices: list, revoke, sign out (iOS `DevicesView`). */
    data object Devices : Screen("settings/devices")

    /** A device was lost or stolen, or the account needs a new key (iOS `DeviceLostView`). */
    data object DeviceLost : Screen("settings/devices/lost")
    /** Link a new device to this account. */
    data object DeviceLink : Screen("settings/devices/link")

    /** This device's code, for another device of the account that does not know it (TODO 465). */
    data object DeviceCode : Screen("settings/devices/code")

    /** The account's history to another of its devices, or from one. */
    data object HistoryTransfer : Screen("settings/devices/history?sending={sending}&device={device}&justLinked={justLinked}") {
        const val SENDING = "sending"
        const val DEVICE = "device"
        const val JUST_LINKED = "justLinked"

        /** [deviceId]: the device already chosen, if one is. */
        fun send(deviceId: String = "") = "settings/devices/history?sending=true&device=$deviceId"

        fun receive(justLinked: Boolean = false) = "settings/devices/history?sending=false&justLinked=$justLinked"
    }
    /** The app's switch, the system permission, channels, delivery (iOS `NotificationsSettingsView`). */
    data object Notifications : Screen("settings/notifications")

    data object DataStorage : Screen("settings/storage")
    /** Settings → Transcription: models, language, automatic reading (TODO 116). */
    data object Transcription : Screen("settings/transcription")
    /** Notes on this device, never sent (iOS `NotesView`). */
    data object Notes : Screen("settings/notes")
    data object Note : Screen("settings/notes/{noteId}") {
        fun createRoute(noteId: String) = "settings/notes/${Uri.encode(noteId)}"
    }
    /** Theme, message face and size (iOS `AppearanceSettingsView`). */
    data object Appearance : Screen("settings/appearance")
    data object Security : Screen("settings/security")
    /** Create / change / turn off the app-lock PIN (iOS `PinSetupView`, `PinDisableView`). */
    data object PinSetup : Screen("settings/security/pin/{flow}") {
        fun createRoute(flow: String) = "settings/security/pin/$flow"
    }
    /** Invites this device issued and can still revoke (iOS `IssuedInvitesView`). */
    data object IssuedInvites : Screen("settings/security/invites")
    /** Stream status, server, transport (iOS `NetworkSettingsView`, without VEIL). */
    data object Network : Screen("settings/network")
    /** Logs: share, clear, the last lines. Debug builds only (iOS `DiagnosticsView`). */
    data object Diagnostics : Screen("settings/diagnostics")
    /** The recovery phrase, from the Settings banner; returns when the device knows the address. */
    data object RecoverySetup : Screen("settings/recovery")
    /** My invite: self-refreshing QR + copy link (iOS ContactQRCodeView). */
    data object InviteQr : Screen("invite_qr")
    /** Camera scanner; a scanned invite is redeemed on the Synaps tab. */
    data object ScanQr : Screen("scan_qr")
    /** The recovery phrase, offered once after the first orientation (iOS `RecoveryGateView`). */
    data object RecoveryPrompt : Screen("recovery_prompt")
}