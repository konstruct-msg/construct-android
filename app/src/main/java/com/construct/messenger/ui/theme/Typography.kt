package com.construct.messenger.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontWeight

/**
 * Material's type roles, all in OpenMono. Step 1 of the Material 3 move: the roles a screen
 * already reads keep today's values (a `Text` without a style is `bodyLarge`), and the ones nothing
 * set — display and headline — take Material's sizes in our face instead of Roboto. A role is
 * matched to its CT counterpart when the component that reads it is swapped (step 2), where the
 * screenshot diff shows it: the dialog's (`headlineSmall`, `bodyMedium`, `labelLarge`) and the text field's (`bodyLarge`)
 * so far.
 *
 * In a file of its own: beside [CTFontFamily] it and [CTFont] initialized each other, and the styles
 * read here were null when a screen read [CTFont] first.
 */
private val materialDefaults = Typography()

val Typography = Typography(
    displayLarge = materialDefaults.displayLarge.copy(fontFamily = CTFontFamily),
    displayMedium = materialDefaults.displayMedium.copy(fontFamily = CTFontFamily),
    displaySmall = materialDefaults.displaySmall.copy(fontFamily = CTFontFamily),
    headlineLarge = materialDefaults.headlineLarge.copy(fontFamily = CTFontFamily),
    headlineMedium = materialDefaults.headlineMedium.copy(fontFamily = CTFontFamily),
    // A dialog's title (AlertDialog). 15 bold, as CT dialogs have always set it by hand.
    headlineSmall = CTFont.ui(15, FontWeight.Bold),
    // A text field's input and placeholder (OutlinedTextField), and any Text given no style.
    // 14, as CT fields were: at 16 the onboarding alias placeholder no longer fits a phone.
    bodyLarge = CTFont.ui(14),
    // A dialog's text, a list item's supporting line.
    bodyMedium = CTFont.body,
    bodySmall = CTFont.secondary,
    titleLarge = CTFont.ui(22, FontWeight.Bold),
    titleMedium = CTFont.title,
    titleSmall = CTFont.headline,
    // Buttons: TextButton, Button, a dialog's actions.
    labelLarge = CTFont.bodyEmphasis,
    labelMedium = CTFont.secondary,
    labelSmall = CTFont.micro,
)
