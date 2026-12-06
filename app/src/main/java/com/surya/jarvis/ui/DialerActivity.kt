package com.surya.jarvis.ui

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.surya.jarvis.security.TelIntentSanitizer

/**
 * Handles ACTION_DIAL and ACTION_VIEW (tel:) intents for ROLE_DIALER compliance.
 */
class DialerActivity : AppCompatActivity() {

    private var fragment: DialerFragment? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val containerId = android.view.View.generateViewId()
        val container = FrameLayout(this).apply { id = containerId }
        setContentView(container)

        val number = extractTelNumber(intent)
        val f = DialerFragment.newInstance(number)
        fragment = f
        supportFragmentManager.beginTransaction()
            .replace(containerId, f)
            .commit()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val number = extractTelNumber(intent)
        if (number.isNotBlank()) {
            fragment?.setPrefilledNumber(number)
        }
    }

    private fun extractTelNumber(intent: Intent?): String {
        val data = intent?.data ?: return ""
        val sanitized = TelIntentSanitizer.sanitize(data.scheme, data.schemeSpecificPart)
        if (sanitized.rejectedReason != null) {
            Log.w(TAG, sanitized.rejectedReason)
            Toast.makeText(this, "Blocked unsafe dial URI", Toast.LENGTH_SHORT).show()
        }
        return sanitized.number
    }

    companion object {
        private const val TAG = "JarvisDialerActivity"
    }
}
