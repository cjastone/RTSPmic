package org.rtspmic.app

import android.app.Activity
import android.content.res.Configuration
import android.os.Build
import android.view.View
import android.view.WindowInsetsController

/** Shared by every screen: the [Ui] toolkit and status/navigation bar icon contrast that matches the light or dark palette. */
abstract class BaseActivity : Activity() {
    protected val ui by lazy { Ui(this) }

    /** Shows [content] and makes the system bar icons readable against the page background. */
    @Suppress("DEPRECATION") // systemUiVisibility is only used below API 30, where the WindowInsetsController does not exist
    protected fun show(content: View) {
        setContentView(content)
        val light = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (light) mask else 0, mask)
        } else {
            var flags = window.decorView.systemUiVisibility
            var lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (Build.VERSION.SDK_INT >= 26) lightFlags = lightFlags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            flags = if (light) flags or lightFlags else flags and lightFlags.inv()
            window.decorView.systemUiVisibility = flags
        }
    }
}
