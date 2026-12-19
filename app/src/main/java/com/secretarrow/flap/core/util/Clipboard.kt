package com.secretarrow.flap.core.util

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

/**
 * Copies [text] to the system clipboard using the stable platform clipboard
 * service. Returns true on success. Kept free of Compose clipboard APIs so it
 * is usable from ViewModels, workers and JVM tests alike.
 */
fun copyToClipboard(
    context: Context,
    text: String,
): Boolean =
    runCatching {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("FL Toolkit", text))
    }.isSuccess
