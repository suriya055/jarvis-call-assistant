package com.surya.jarvis.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.surya.jarvis.R
import com.surya.jarvis.call.CallActionHelper
import kotlin.math.abs

object AvatarHelper {

    private val palette = intArrayOf(
        Color.parseColor("#0D9488"), // Teal
        Color.parseColor("#2563EB"), // Blue
        Color.parseColor("#7C3AED"), // Violet
        Color.parseColor("#059669"), // Emerald
        Color.parseColor("#D97706"), // Amber
        Color.parseColor("#DB2777"), // Pink
        Color.parseColor("#0284C7"), // Sky
        Color.parseColor("#4F46E5")  // Indigo
    )

    fun colorForKey(key: String): Int {
        val clean = key.trim().ifBlank { "Jarvis" }
        val idx = abs(clean.hashCode()) % palette.size
        return palette[idx]
    }

    fun bind(
        tvInitials: TextView,
        ivPhoto: ImageView?,
        name: String,
        number: String,
        photoUri: String? = null,
        isScam: Boolean = false
    ) {
        val ctx = tvInitials.context
        if (!isScam && !photoUri.isNullOrBlank() && ivPhoto != null) {
            try {
                ivPhoto.setImageURI(Uri.parse(photoUri))
                if (ivPhoto.drawable != null) {
                    ivPhoto.visibility = View.VISIBLE
                    tvInitials.visibility = View.GONE
                    return
                }
            } catch (_: Exception) {
            }
        }
        ivPhoto?.visibility = View.GONE
        tvInitials.visibility = View.VISIBLE
        tvInitials.text = if (isScam) "!" else CallActionHelper.initialsFor(name, number)
        val bgColor = if (isScam) {
            ContextCompat.getColor(ctx, R.color.scam_red)
        } else {
            colorForKey(name.ifBlank { number })
        }
        tvInitials.backgroundTintList = ColorStateList.valueOf(bgColor)
        tvInitials.setTextColor(Color.WHITE)
    }
}
