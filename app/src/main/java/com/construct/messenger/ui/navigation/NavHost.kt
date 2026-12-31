package com.construct.messenger.ui.navigation

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.currentBackStackEntryAsState
import com.construct.messenger.viewmodel.PendingChatViewModel
import androidx.compose.runtime.Composable
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.construct.messenger.ui.screens.chat.ChatScreen
import com.construct.messenger.ui.screens.chat.SafetyNumberScreen
import com.construct.messenger.ui.screens.onboarding.RestoreAccountScreen
import com.construct.messenger.ui.screens.media.ChatMediaGalleryScreen
import com.construct.messenger.ui.screens.notes.NoteScreen
import com.construct.messenger.ui.screens.notes.NotesRoute
import com.construct.messenger.ui.screens.synaps.ContactProfileScreen
import com.construct.messenger.ui.screens.invite.ContactQrScreen
import com.construct.messenger.ui.screens.invite.QrScannerScreen
import androidx.hilt.navigation.compose.hiltViewModel
import com.construct.messenger.recovery.RecoveryKeyLaunchViewModel
import com.construct.messenger.ui.screens.recovery.RecoveryGated
import com.construct.messenger.ui.screens.recovery.RecoveryPromptScreen
import com.construct.messenger.ui.screens.recovery.RecoverySetupScreen
import com.construct.messenger.ui.screens.main.MainTabView
import com.construct.messenger.ui.screens.onboarding.ExistingIdentityScreen
import com.construct.messenger.ui.screens.onboarding.OnboardingScreen
import com.construct.messenger.ui.screens.orientation.OrientationScreen
import com.construct.messenger.ui.screens.security.PinFlow
import com.construct.messenger.ui.screens.security.PinSetupScreen
import com.construct.messenger.ui.screens.settings.AccountScreen
import com.construct.messenger.ui.screens.settings.AppearanceRoute
import com.construct.messenger.ui.screens.settings.DeviceLostRoute
import com.construct.messenger.ui.screens.settings.DevicesRoute
import com.construct.messenger.ui.screens.settings.DataStorageRoute
import com.construct.messenger.ui.screens.settings.IssuedInvitesRoute
import com.construct.messenger.ui.screens.settings.DiagnosticsScreen
import com.construct.messenger.ui.screens.settings.NetworkScreen
import com.construct.messenger.ui.screens.settings.NotificationsRoute
import com.construct.messenger.ui.screens.settings.SecurityScreen
import com.construct.messenger.ui.screens.settings.SettingsNavigation
import com.construct.messenger.ui.screens.splash.SplashScreen

/** Tab index Orientation lands on when finished (Synaps — "start in Synaps"). */
private const val TAB_SYNAPS = 1

@Composable
fun KonstructNavHost(
    navController: NavHostController,
    startDestination: String = Screen.Splash.route
) {
    OpenTappedChat(navController)
    NavHost(
        navController = navController,
        startDestination = startDestination
    ) {
        composable(Screen.Splash.route) {
            SplashScreen(
                onNavigateToOnboarding = {
                    navController.navigate(Screen.Onboarding.route) {
                        popUpTo(Screen.Splash.route) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                onNavigateToOrientation = {
                    navController.navigate(Screen.Orientation.createRoute()) {
                        popUpTo(Screen.Splash.route) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                onNavigateToMain = {
                    navController.navigate(Screen.Main.createRoute()) {
                        popUpTo(Screen.Splash.route) { inclusive = true }
                        launchSingleTop = true
                    }
                }
            )
        }
        composable(Screen.Onboarding.route) {
            OnboardingScreen(
                onInitialized = {
                    // First run: registration flows straight into the product guide.
                    navController.navigate(Screen.Orientation.createRoute()) {
                        popUpTo(Screen.Onboarding.route) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                onExistingIdentity = {
                    navController.navigate(Screen.ExistingIdentity.route) { launchSingleTop = true }
                },
                onCantConnect = { navController.navigate(Screen.VeilBootstrap.route) { launchSingleTop = true } },
            )
        }
        composable(Screen.VeilBootstrap.route) {
            com.construct.messenger.ui.screens.onboarding.VeilBootstrapScreen(
                onBack = { navController.popBackStack() },
                onScan = { navController.navigate(Screen.VeilBootstrapScan.route) { launchSingleTop = true } },
            )
        }
        // The scanner the invites use: it knows a configuration code and redeems it. No recovery
        // gate here — there is no account yet.
        composable(Screen.VeilBootstrapScan.route) {
            QrScannerScreen(
                onNavigateBack = { navController.popBackStack() },
                onScanned = { navController.popBackStack() },
            )
        }
        composable(Screen.ExistingIdentity.route) {
            ExistingIdentityScreen(
                onBack = { navController.popBackStack() },
                onRestore = { navController.navigate(Screen.Restore.route) { launchSingleTop = true } },
                onLinkThisDevice = { navController.navigate(Screen.JoinAccount.route) { launchSingleTop = true } },
            )
        }
        composable(Screen.JoinAccount.route) {
            com.construct.messenger.ui.screens.onboarding.JoinAccountRoute(
                onBack = { navController.popBackStack() },
                onLinked = {
                    // An existing account, as after a restore: its chats, and over them the offer
                    // to bring its history from the other device.
                    navController.navigate(Screen.Main.createRoute()) {
                        popUpTo(Screen.Onboarding.route) { inclusive = true }
                        launchSingleTop = true
                    }
                    navController.navigate(Screen.HistoryTransfer.receive(justLinked = true))
                },
            )
        }
        composable(Screen.Restore.route) {
            RestoreAccountScreen(
                onBack = { navController.popBackStack() },
                onRestored = {
                    // An existing account: no product guide, straight to its chats.
                    navController.navigate(Screen.Main.createRoute()) {
                        popUpTo(Screen.Onboarding.route) { inclusive = true }
                        launchSingleTop = true
                    }
                },
            )
        }
        composable(
            route = Screen.Orientation.route,
            arguments = listOf(
                navArgument("fromSettings") {
                    type = NavType.BoolType
                    defaultValue = false
                }
            )
        ) { backStackEntry ->
            val fromSettings = backStackEntry.arguments?.getBoolean("fromSettings") ?: false
            OrientationScreen(
                onFinished = {
                    if (fromSettings) {
                        navController.popBackStack()
                    } else {
                        // Registration stays one step. The recovery key is made here without a
                        // screen; the setup shows only when it could not be (no screen lock).
                        navController.navigate(Screen.RecoveryPrompt.route) {
                            popUpTo(Screen.Orientation.route) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                }
            )
        }
        composable(
            route = Screen.Main.route,
            arguments = listOf(
                navArgument("startTab") {
                    type = NavType.IntType
                    defaultValue = 0
                }
            )
        ) { backStackEntry ->
            // Every launch of a signed-in account makes the recovery key if it is missing.
            hiltViewModel<RecoveryKeyLaunchViewModel>()
            MainTabView(
                startTab = backStackEntry.arguments?.getInt("startTab") ?: 0,
                onNavigateToChat = { contactId ->
                    navController.navigate(Screen.Chat.createRoute(contactId)) {
                        launchSingleTop = true
                    }
                },
                onOpenContact = { contactId ->
                    navController.navigate(Screen.Contact.createRoute(contactId)) { launchSingleTop = true }
                },
                onScanQr = { navController.navigate(Screen.ScanQr.route) { launchSingleTop = true } },
                onShowMyQr = { navController.navigate(Screen.InviteQr.route) { launchSingleTop = true } },
                settingsNavigation = SettingsNavigation(
                    onAccount = { navController.navigate(Screen.Account.route) { launchSingleTop = true } },
                    onInvite = { navController.navigate(Screen.InviteQr.route) { launchSingleTop = true } },
                    onDevices = { navController.navigate(Screen.Devices.route) { launchSingleTop = true } },
                    onAppearance = { navController.navigate(Screen.Appearance.route) { launchSingleTop = true } },
                    onSecurity = { navController.navigate(Screen.Security.route) { launchSingleTop = true } },
                    onDataStorage = { navController.navigate(Screen.DataStorage.route) { launchSingleTop = true } },
                    onTranscription = { navController.navigate(Screen.Transcription.route) { launchSingleTop = true } },
                    onNotifications = { navController.navigate(Screen.Notifications.route) { launchSingleTop = true } },
                    onNotes = { navController.navigate(Screen.Notes.route) { launchSingleTop = true } },
                    onNetwork = { navController.navigate(Screen.Network.route) { launchSingleTop = true } },
                    onDiagnostics = { navController.navigate(Screen.Diagnostics.route) { launchSingleTop = true } },
                    onRecoverySetup = { navController.navigate(Screen.RecoverySetup.route) { launchSingleTop = true } },
                    onOrientation = {
                        navController.navigate(Screen.Orientation.createRoute(fromSettings = true)) {
                            launchSingleTop = true
                        }
                    },
                ),
            )
        }
        composable(Screen.RecoveryPrompt.route) {
            RecoveryPromptScreen(
                onDone = {
                    navController.navigate(Screen.Main.createRoute(startTab = TAB_SYNAPS)) {
                        popUpTo(Screen.RecoveryPrompt.route) { inclusive = true }
                        launchSingleTop = true
                    }
                },
            )
        }
        // Both invite surfaces need the account's address. Since the silent key (2026-10-04) the
        // device usually knows it already; the gate stays for one that does not — no screen lock
        // at registration, or a key set on another device.
        composable(Screen.InviteQr.route) {
            RecoveryGated(onBack = { navController.popBackStack() }) {
                ContactQrScreen(onNavigateBack = { navController.popBackStack() })
            }
        }
        composable(Screen.ScanQr.route) {
            RecoveryGated(onBack = { navController.popBackStack() }) {
                QrScannerScreen(
                    onNavigateBack = { navController.popBackStack() },
                    // The invite is waiting in PendingInviteStore; the Synaps tab redeems it and
                    // shows the result, as for a tapped konstruct://add link.
                    onScanned = {
                        navController.navigate(Screen.Main.createRoute(startTab = TAB_SYNAPS)) {
                            popUpTo(Screen.Main.route) { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                )
            }
        }
        composable(
            route = Screen.Chat.route,
            arguments = listOf(navArgument("contactId") { type = NavType.StringType })
        ) { backStackEntry ->
            ChatScreen(
                onNavigateBack = { navController.popBackStack() },
                onOpenSafetyNumbers = {
                    backStackEntry.arguments?.getString("contactId")?.let {
                        navController.navigate(Screen.SafetyNumbers.createRoute(it))
                    }
                },
                onOpenProfile = {
                    backStackEntry.arguments?.getString("contactId")?.let {
                        navController.navigate(Screen.Contact.createRoute(it, fromChat = true)) { launchSingleTop = true }
                    }
                },
                onOpenChat = { contactId -> navController.navigate(Screen.Chat.createRoute(contactId)) },
                onChatContinued = { contactId ->
                    navController.navigate(Screen.Chat.createRoute(contactId)) { popUpTo(Screen.Chat.route) { inclusive = true } }
                },
            )
        }
        composable(
            route = Screen.Contact.route,
            arguments = listOf(
                navArgument("contactId") { type = NavType.StringType },
                navArgument("fromChat") { type = NavType.BoolType; defaultValue = false },
            ),
        ) { entry ->
            ContactProfileScreen(
                onNavigateBack = { navController.popBackStack() },
                onOpenChat = { contactId ->
                    navController.navigate(Screen.Chat.createRoute(contactId)) { launchSingleTop = true }
                },
                onOpenSafetyNumbers = { contactId ->
                    navController.navigate(Screen.SafetyNumbers.createRoute(contactId))
                },
                onOpenMedia = { contactId -> navController.navigate(Screen.ChatMedia.createRoute(contactId)) },
                onOpenCalls = { contactId -> navController.navigate(Screen.ContactCalls.createRoute(contactId)) },
                onChatContinued = { contactId ->
                    // The chat under the card gives way to the new account's by itself.
                    if (entry.arguments?.getBoolean("fromChat") == true) {
                        navController.popBackStack()
                    } else {
                        navController.navigate(Screen.Chat.createRoute(contactId)) { popUpTo(Screen.Contact.route) { inclusive = true } }
                    }
                },
                onShareChat = { contactId -> navController.navigate(Screen.SharedChat.give(contactId)) { launchSingleTop = true } },
                onTakeChat = { contactId -> navController.navigate(Screen.SharedChat.take(contactId)) { launchSingleTop = true } },
            )
        }
        composable(
            route = Screen.SharedChat.route,
            arguments = listOf(
                navArgument(Screen.SharedChat.CONTACT) { type = NavType.StringType },
                navArgument(Screen.SharedChat.GIVING) { type = NavType.BoolType; defaultValue = false },
            ),
        ) {
            com.construct.messenger.ui.screens.settings.SharedChatRoute(onLeave = { navController.popBackStack() })
        }
        composable(
            route = Screen.ChatMedia.route,
            arguments = listOf(navArgument("contactId") { type = NavType.StringType }),
        ) {
            ChatMediaGalleryScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable(
            route = Screen.ContactCalls.route,
            arguments = listOf(navArgument("contactId") { type = NavType.StringType }),
        ) { entry ->
            com.construct.messenger.ui.screens.calls.CallsScreen(
                peerUserId = entry.arguments?.getString("contactId"),
                onNavigateBack = { navController.popBackStack() },
            )
        }
        composable(
            route = Screen.SafetyNumbers.route,
            arguments = listOf(navArgument("contactId") { type = NavType.StringType }),
        ) {
            SafetyNumberScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable(Screen.Account.route) {
            AccountScreen(
                onNavigateBack = { navController.popBackStack() },
                onDevices = { navController.navigate(Screen.Devices.route) { launchSingleTop = true } },
                onRecoverySetup = { navController.navigate(Screen.RecoverySetup.route) { launchSingleTop = true } },
                onSignedOut = {
                    navController.navigate(Screen.Onboarding.route) {
                        popUpTo(Screen.Main.route) { inclusive = true }
                        launchSingleTop = true
                    }
                },
            )
        }
        composable(Screen.DeviceLink.route) {
            com.construct.messenger.ui.screens.settings.DeviceLinkRoute(
                onNavigateBack = { navController.popBackStack() },
                onSendHistory = { deviceId -> navController.navigate(Screen.HistoryTransfer.send(deviceId)) { launchSingleTop = true } },
            )
        }
        composable(
            route = Screen.HistoryTransfer.route,
            arguments = listOf(
                navArgument(Screen.HistoryTransfer.SENDING) { type = NavType.BoolType; defaultValue = false },
                navArgument(Screen.HistoryTransfer.DEVICE) { type = NavType.StringType; defaultValue = "" },
                navArgument(Screen.HistoryTransfer.JUST_LINKED) { type = NavType.BoolType; defaultValue = false },
            ),
        ) {
            com.construct.messenger.ui.screens.settings.HistoryTransferRoute(
                onLeave = { navController.popBackStack() },
                onShowCode = { navController.navigate(Screen.DeviceCode.route) { launchSingleTop = true } },
            )
        }
        composable(Screen.DeviceCode.route) {
            com.construct.messenger.ui.screens.settings.DeviceCodeRoute(onNavigateBack = { navController.popBackStack() })
        }
        composable(Screen.DeviceLost.route) {
            DeviceLostRoute(
                onNavigateBack = { navController.popBackStack() },
                onSetUpPhrase = { navController.navigate(Screen.RecoverySetup.route) { launchSingleTop = true } },
            )
        }
        composable(Screen.Devices.route) {
            DevicesRoute(
                onLost = { navController.navigate(Screen.DeviceLost.route) { launchSingleTop = true } },
                onNavigateBack = { navController.popBackStack() },
                onLinkDevice = { navController.navigate(Screen.DeviceLink.route) },
                onSendHistory = { navController.navigate(Screen.HistoryTransfer.send()) { launchSingleTop = true } },
                onReceiveHistory = { navController.navigate(Screen.HistoryTransfer.receive()) { launchSingleTop = true } },
                onShowCode = { navController.navigate(Screen.DeviceCode.route) { launchSingleTop = true } },
                onSignedOut = {
                    navController.navigate(Screen.Onboarding.route) {
                        popUpTo(Screen.Main.route) { inclusive = true }
                        launchSingleTop = true
                    }
                },
            )
        }
        composable(Screen.Transcription.route) {
            com.construct.messenger.ui.screens.settings.TranscriptionRoute(onNavigateBack = { navController.popBackStack() })
        }
        composable(Screen.DataStorage.route) {
            DataStorageRoute(onNavigateBack = { navController.popBackStack() })
        }
        composable(Screen.Notifications.route) {
            NotificationsRoute(onNavigateBack = { navController.popBackStack() })
        }
        composable(Screen.Notes.route) {
            NotesRoute(
                onNavigateBack = { navController.popBackStack() },
                onOpen = { noteId -> navController.navigate(Screen.Note.createRoute(noteId)) },
            )
        }
        composable(
            route = Screen.Note.route,
            arguments = listOf(navArgument("noteId") { type = NavType.StringType }),
        ) {
            NoteScreen(
                onNavigateBack = { navController.popBackStack() },
                onOpenChat = { contactId -> navController.navigate(Screen.Chat.createRoute(contactId)) },
            )
        }
        composable(Screen.Appearance.route) {
            AppearanceRoute(onNavigateBack = { navController.popBackStack() })
        }
        composable(Screen.Security.route) {
            SecurityScreen(
                onNavigateBack = { navController.popBackStack() },
                onRecovery = { navController.navigate(Screen.RecoverySetup.route) { launchSingleTop = true } },
                onIssuedInvites = { navController.navigate(Screen.IssuedInvites.route) { launchSingleTop = true } },
                onPin = { flow -> navController.navigate(Screen.PinSetup.createRoute(flow.name)) { launchSingleTop = true } },
            )
        }
        composable(
            route = Screen.PinSetup.route,
            arguments = listOf(navArgument("flow") { type = NavType.StringType }),
        ) { backStackEntry ->
            val flow = PinFlow.valueOf(backStackEntry.arguments?.getString("flow") ?: PinFlow.CREATE.name)
            PinSetupScreen(flow = flow, onDone = { navController.popBackStack() })
        }
        composable(Screen.IssuedInvites.route) {
            IssuedInvitesRoute(onNavigateBack = { navController.popBackStack() })
        }
        composable(Screen.Network.route) {
            NetworkScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable(Screen.Diagnostics.route) {
            DiagnosticsScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable(Screen.RecoverySetup.route) {
            // The copy of a silently made key, or the gate's own flow when there is none.
            RecoverySetupScreen(onDone = { navController.popBackStack() })
        }
    }
}

/**
 * A tapped message notification opens its chat from wherever the app was — another chat, a
 * setting, the list — with the list under it, so back leads there. Until 2026-10-06 only the tabs
 * took the chat, and the tabs are not composed while another screen is up: the tap opened the app
 * where it had been left, and the chat came only on the way back to the list. Waits while the
 * account is not signed in (no Main in the back stack: onboarding, the splash).
 */
@Composable
private fun OpenTappedChat(navController: NavHostController, pendingChats: PendingChatViewModel = hiltViewModel()) {
    val pending by pendingChats.pending.collectAsStateWithLifecycle()
    val current by navController.currentBackStackEntryAsState()
    LaunchedEffect(pending, current) {
        if (pending == null) return@LaunchedEffect
        val signedIn = runCatching { navController.getBackStackEntry(Screen.Main.route) }.isSuccess
        if (!signedIn) return@LaunchedEffect
        val contactId = pendingChats.take() ?: return@LaunchedEffect
        navController.navigate(Screen.Chat.createRoute(contactId)) {
            popUpTo(Screen.Main.route)
            launchSingleTop = true
        }
    }
}
