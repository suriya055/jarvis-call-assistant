package com.surya.jarvis.ui

import android.content.Intent
import android.graphics.Typeface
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
        binding.tabContacts.setOnClickListener { openTab(3) }
        binding.tabSettings.setOnClickListener { openTab(4) }

        binding.btnOpenActiveCall.setOnClickListener {
            startActivity(Intent(this, CallActivity::class.java))
        }

        binding.btnThemeToggle.setOnClickListener {
            val prefs = com.surya.jarvis.data.M1Prefs(this)
            val next = if (prefs.appThemeMode == com.surya.jarvis.data.AppThemeMode.DARK) {
                com.surya.jarvis.data.AppThemeMode.LIGHT
            } else {
                com.surya.jarvis.data.AppThemeMode.DARK
            }
            prefs.appThemeMode = next
            com.surya.jarvis.JarvisApp.applyThemeMode(next)
            recreate()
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

    fun openDialerWithNumber(number: String) {
        val fragment = DialerFragment.newInstance(number)
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
        updateTabVisuals(2)
    }

    fun openTab(index: Int) {
        val fragment: Fragment = when (index) {
            0 -> HomeFragment()
            1 -> CallLogsFragment()
            2 -> DialerFragment.newInstance()
            3 -> ContactsFragment()
            else -> M1SettingsFragment()
        }
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
        updateTabVisuals(index)
    }

    private fun updateTabVisuals(selectedIndex: Int) {
        val activeColor = ContextCompat.getColor(this, R.color.accent_teal)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        val tabs = listOf(
            Triple(binding.tabHome, binding.ivTabHome, binding.tvTabHome),
            Triple(binding.tabLogs, binding.ivTabLogs, binding.tvTabLogs),
            Triple(binding.tabDialer, binding.ivTabDialer, binding.tvTabDialer),
            Triple(binding.tabContacts, binding.ivTabContacts, binding.tvTabContacts),
            Triple(binding.tabSettings, binding.ivTabSettings, binding.tvTabSettings)
        )
        tabs.forEachIndexed { idx, (container, icon, label) ->
            val selected = idx == selectedIndex
            if (selected) {
                container.setBackgroundResource(R.drawable.bg_pill_nav_active)
            } else {
                container.background = null
            }
            icon.setColorFilter(if (selected) activeColor else idleColor)
            label.setTextColor(if (selected) activeColor else idleColor)
            label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
    }
}
