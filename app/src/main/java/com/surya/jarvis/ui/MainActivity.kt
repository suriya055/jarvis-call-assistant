package com.surya.jarvis.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.surya.jarvis.R
import com.surya.jarvis.call.CallController
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity(), CallController.Listener {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tabHome.setOnClickListener { openTab(0) }
        binding.tabLogs.setOnClickListener { openTab(1) }
        binding.tabDialer.setOnClickListener { openTab(2) }
        binding.tabSettings.setOnClickListener { openTab(3) }

        binding.btnOpenActiveCall.setOnClickListener {
            startActivity(Intent(this, CallActivity::class.java))
        }

        if (savedInstanceState == null) {
            openTab(0)
        }

        // Request missing runtime permissions proactively if default-permissions XML was not applied yet
        val missing = PermissionAudit.auditAll(this, "MainActivity").missingRuntime
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 101)
        }
    }

    override fun onStart() {
        super.onStart()
        CallController.registerListener(this)
    }

    override fun onStop() {
        CallController.unregisterListener(this)
        super.onStop()
    }

    override fun onCallChanged(snapshot: CallController.UiCallSnapshot) {
        binding.btnOpenActiveCall.visibility = if (snapshot.hasCall) View.VISIBLE else View.GONE
    }

    fun openTab(index: Int) {
        val fragment: Fragment = when (index) {
            0 -> HomeFragment()
            1 -> CallLogsFragment()
            2 -> DialerFragment.newInstance()
            else -> M1SettingsFragment()
        }
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()

        val activeColor = ContextCompat.getColor(this, R.color.accent_teal)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        binding.tabHome.setTextColor(if (index == 0) activeColor else idleColor)
        binding.tabLogs.setTextColor(if (index == 1) activeColor else idleColor)
        binding.tabDialer.setTextColor(if (index == 2) activeColor else idleColor)
        binding.tabSettings.setTextColor(if (index == 3) activeColor else idleColor)
    }
}
