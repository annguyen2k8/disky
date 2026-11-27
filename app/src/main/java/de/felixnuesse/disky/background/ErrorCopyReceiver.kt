package de.felixnuesse.disky.background

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent

/**
 * Static BroadcastReceiver handling the "Copy Error" action from error notifications
 * without dynamically registering context-bound receivers.
 */
class ErrorCopyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ERROR_COPY_INTENT_ACTION) {
            return
        }
        val content = intent.getStringExtra(EXTRA_STACKTRACE) ?: return
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Error Message", content))
    }

    companion object {
        const val ERROR_COPY_INTENT_ACTION = "de.felixnuesse.disky.background.ACTION_COPY_ERROR"
        const val EXTRA_STACKTRACE = "EXTRA_STACKTRACE"
    }
}
