package com.construct.messenger.ui.components

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.construct.messenger.R
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.ui.theme.CornerRadius

/**
 * Where the message field was, while the account is suspended (`SuspendedAccount`): what is closed,
 * what is not, and where to write. **Canon:** iOS `SuspendedAccountBar`.
 */
@Composable
fun SuspendedAccountBar(deviceId: String?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(CornerRadius.small)
    val title = stringResource(R.string.account_suspended_title)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = CTLayout.edgePad, vertical = CTSpace.s)
            .background(CTColor.bgMsg, shape)
            .border(0.5.dp, CTColor.noise, shape)
            .padding(start = CTSpace.m, end = CTSpace.m, top = CTSpace.m),
        verticalArrangement = Arrangement.spacedBy(CTSpace.xs),
    ) {
        Text(title, style = CTFont.body, color = CTColor.text)
        Text(stringResource(R.string.account_suspended_body), style = CTFont.caption, color = CTColor.textDim)
        Text(
            SuspendedAccountMail.ADDRESS,
            style = CTFont.caption,
            color = CTColor.accent,
            modifier = Modifier
                .clickable {
                    try {
                        context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse(SuspendedAccountMail.uri(title, deviceId))))
                    } catch (_: ActivityNotFoundException) {
                        // No mail app: the address is on the screen; say it stays there to be typed.
                        Toast.makeText(context, SuspendedAccountMail.ADDRESS, Toast.LENGTH_LONG).show()
                    }
                }
                .heightIn(min = CTLayout.hitTarget)
                .wrapContentHeight(Alignment.CenterVertically),
        )
    }
}

/**
 * The letter names the device: the server knows no name or address to find the account by. The
 * person sees the text before sending it.
 */
internal object SuspendedAccountMail {
    const val ADDRESS = "support@konstruct.cc"

    fun uri(subject: String, deviceId: String?): String {
        val body = deviceId?.takeIf { it.isNotEmpty() }?.let { "&body=" + encoded("ID: $it") }.orEmpty()
        return "mailto:$ADDRESS?subject=" + encoded(subject) + body
    }

    /** Form encoding with the spaces of a mailto: a mail app shows "+" as a plus. */
    private fun encoded(text: String): String = java.net.URLEncoder.encode(text, "UTF-8").replace("+", "%20")
}

@Preview(widthDp = 360)
@Composable
private fun SuspendedAccountBarPreview() {
    SuspendedAccountBar(deviceId = "00112233445566778899aabbccddeeff")
}
