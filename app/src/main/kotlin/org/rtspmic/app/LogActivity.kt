package org.rtspmic.app

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.widget.TextView

/** Diagnostics viewer with export (save to a file the user picks, or share as text). Nothing is uploaded anywhere. */
class LogActivity : BaseActivity() {
    private lateinit var text: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.title_log)
        show(ui.screen(
            title = getString(R.string.title_log),
            onBack = { finish() },
            actions = listOf(
                HeaderAction(R.drawable.ic_refresh, "Refresh") { reload() },
                HeaderAction(R.drawable.ic_save, "Save to file") { saveToFile() },
                HeaderAction(R.drawable.ic_share, "Share") { share() }
            )
        ) {
            with(ui) {
                help("Kept in private app storage on this phone (about 500 KB, newest events last). Passwords are never logged.")
                card(well = true) { text = logText() }
                button("Clear log", Tone.DANGER) { confirmClear() }
            }
        })
        reload()
    }

    private fun reload() {
        val t = AppRuntime.log.recent(500).joinToString("\n") { it.format() }
        text.text = t.ifEmpty { "(empty)" }
    }

    private fun full(): String = AppRuntime.log.readAll().ifEmpty { AppRuntime.log.recent(600).joinToString("\n") { it.format() } }

    private fun share() {
        // Intent extras are limited to ~1 MB, so share the most recent part as text; "Save to file" exports everything.
        val t = full().takeLast(60_000)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "RTSPmic diagnostics").putExtra(Intent.EXTRA_TEXT, t), "Share diagnostics"))
    }

    private fun saveToFile() {
        // Storage Access Framework: the user picks the destination, no storage permission needed.
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain")
            .putExtra(Intent.EXTRA_TITLE, "rtspmic-diagnostics.txt")
        startActivityForResult(i, REQ_SAVE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SAVE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(full().toByteArray(Charsets.UTF_8)) }
            toast("Diagnostics saved")
        } catch (e: Exception) {
            toast("Could not save: ${e.message}")
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this).setMessage("Delete the diagnostic log?")
            .setPositiveButton("Delete") { _, _ -> AppRuntime.log.clear(); reload() }.setNegativeButton("Cancel", null).show()
    }

    companion object { private const val REQ_SAVE = 10 }
}
