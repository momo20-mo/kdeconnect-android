/*
 * SPDX-FileCopyrightText: 2026 KDE Connect contributors
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.kde.kdeconnect.plugins.clipboard.ClipboardListener
import org.kde.kdeconnect_tp.R

/**
 * Invisible activity used by the received-image notification's "Copy to clipboard" action.
 * It has to be an activity: since Android 10 only a foreground app may write to the clipboard.
 */
class CopyImageToClipboardActivity : AppCompatActivity() {

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_copy_image_to_clipboard)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled || isFinishing) {
            return
        }
        handled = true

        val uri = imageUriFromIntent()
        if (uri == null) {
            finish()
            return
        }
        // Using the clipboard listener also suppresses our own write, so the image is not
        // immediately sent back to connected devices by the clipboard plugin.
        ClipboardListener.instance(applicationContext)
            .setImage(uri, getString(R.string.copy_image_to_clipboard))
        Toast.makeText(this, R.string.image_copied_to_clipboard, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun imageUriFromIntent(): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_IMAGE_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_IMAGE_URI)
        }

    companion object {
        const val EXTRA_IMAGE_URI = "imageUri"

        fun getIntent(context: Context, uri: Uri): Intent = Intent(context, CopyImageToClipboardActivity::class.java).apply {
            putExtra(EXTRA_IMAGE_URI, uri)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
