package app.talewind.supporter

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.TextView

/** All this app does is say thanks and open Talewind, which looks for it to unlock the extras. */
class SupporterActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.supporter)
    }

    override fun onResume() {
        super.onResume()
        val talewind = packageManager.getLaunchIntentForPackage(TALEWIND)
        findViewById<TextView>(R.id.about).setText(if (talewind != null) R.string.about else R.string.about_missing)
        findViewById<Button>(R.id.open).apply {
            setText(if (talewind != null) R.string.open else R.string.get)
            setOnClickListener { if (talewind != null) startActivity(talewind) else openStore() }
        }
    }

    private fun openStore() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$TALEWIND")))
        } catch (e: ActivityNotFoundException) {
            // Neither the Play Store nor a browser: nothing to open.
        }
    }

    private companion object { const val TALEWIND = "app.talewind" }
}
