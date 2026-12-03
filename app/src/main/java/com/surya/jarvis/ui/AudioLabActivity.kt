package com.surya.jarvis.ui

import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity

/**
 * Lockscreen-friendly host so Audio Lab can be opened directly from CallActivity during a live call.
 */
class AudioLabActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)

        val containerId = View.generateViewId()
        setContentView(FrameLayout(this).apply { id = containerId })

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(containerId, AudioLabFragment())
                .commit()
        }
    }
}
