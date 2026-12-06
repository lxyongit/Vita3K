package org.vita3k.emulator.data

import android.content.Context
import android.content.Intent
import java.io.File

internal object AppStorage {
    private const val PREFS_NAME = "vita3k_app"
    private const val KEY_INITIAL_SETUP_COMPLETED = "initial_setup_completed"
    private const val DEFAULT_EMULATOR_STORAGE_PATH = "/storage/emulated/0/rwEmulator/psv"
    const val EXTRA_ROOT = "root"

    // This is a launch override, not a saved preference. A normal launch uses the default.
    private var launchRoot: String? = null

    fun acceptLaunchRoot(intent: Intent?) {
        launchRoot = rootFromIntent(intent)
    }

    private fun rootFromIntent(intent: Intent?): String? =
        intent?.getStringExtra(EXTRA_ROOT)?.trim()?.takeIf { it.isNotEmpty() && File(it).isAbsolute }

    fun emulatorPathForIntent(intent: Intent?): String =
        rootFromIntent(intent)?.let { File(it, "psv").absolutePath } ?: DEFAULT_EMULATOR_STORAGE_PATH

    fun forwardLaunchRoot(intent: Intent) {
        launchRoot?.let { intent.putExtra(EXTRA_ROOT, it) }
    }

    fun storageRootPath(context: Context): String {
        return (context.getExternalFilesDir(null) ?: context.filesDir ?: File(context.cacheDir, "files")).absolutePath
    }

    fun defaultStoragePath(@Suppress("UNUSED_PARAMETER") context: Context): String =
        launchRoot?.let { File(it, "psv").absolutePath } ?: DEFAULT_EMULATOR_STORAGE_PATH

    fun isInitialSetupCompleted(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_INITIAL_SETUP_COMPLETED, false)

    fun setInitialSetupCompleted(context: Context, completed: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_INITIAL_SETUP_COMPLETED, completed)
            .apply()
    }

}
