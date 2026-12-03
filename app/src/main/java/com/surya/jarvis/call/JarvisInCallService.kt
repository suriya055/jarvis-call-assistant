package com.surya.jarvis.call

import android.content.Intent
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.util.Log
import com.surya.jarvis.ui.CallActivity

/**
 * Bound by Android Telecom when com.surya.jarvis holds ROLE_DIALER.
 */
class JarvisInCallService : InCallService() {

    private val callCallback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            Log.i(TAG, "Call state changed -> $state")
            CallController.onCallStateChanged(applicationContext, call, state)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "JarvisInCallService created")
        CallController.attachInCallService(this)
    }

    override fun onDestroy() {
        CallController.detachInCallService()
        Log.i(TAG, "JarvisInCallService destroyed")
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        call.registerCallback(callCallback)
        CallController.onCallAdded(applicationContext, call)

        val intent = Intent(this, CallActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        call.unregisterCallback(callCallback)
        CallController.onCallRemoved(applicationContext, call)
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        super.onCallAudioStateChanged(audioState)
        CallController.onAudioStateChanged(audioState)
    }

    companion object {
        private const val TAG = "JarvisInCallService"
    }
}
