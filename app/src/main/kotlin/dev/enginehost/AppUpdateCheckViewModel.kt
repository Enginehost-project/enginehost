package dev.enginehost

import androidx.lifecycle.ViewModel

/** Keeps the Settings app-update check across rotation; holds no screen. */
class AppUpdateCheckViewModel : ViewModel() {
    val model = CheckModel<AppUpdate.Info>()
}
