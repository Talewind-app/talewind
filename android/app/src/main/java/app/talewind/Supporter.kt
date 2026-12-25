package app.talewind

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

/**
 * The paid Talewind Supporter app (android/supporter). Having it installed unlocks the extras, so
 * Talewind itself needs no billing library, which would clash with its GPL license.
 */
object Supporter {
    /** The fastest speed without the Supporter app. */
    const val FREE_SPEED = 2f

    private const val PACKAGE = "app.talewind.supporter"

    /** Only an app signed with Talewind's own key counts, so another app can't pose as it. */
    fun installed(context: Context): Boolean =
        context.packageManager.checkSignatures(context.packageName, PACKAGE) == PackageManager.SIGNATURE_MATCH

    fun openStore(context: Context) {
        fun open(address: String) = context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)))
        try {
            open("market://details?id=$PACKAGE")
        } catch (e: ActivityNotFoundException) {
            // No Play Store on this phone. A browser is as good a try as any.
            runCatching { open("https://play.google.com/store/apps/details?id=$PACKAGE") }
        }
    }
}

@Composable
fun SupporterDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Become a supporter") },
        text = {
            Text(
                "Talewind is free, with no ads. Talewind Supporter is a small second app you pay for once. " +
                    "It helps keep Talewind going, and unlocks speeds above 2×, shorter silences, sharing clips, extra colors and extra app icons here for as long as it's installed.",
            )
        },
        confirmButton = { TextButton(onClick = { onDismiss(); Supporter.openStore(context) }) { Text("See it on Google Play") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Not now") } },
    )
}
