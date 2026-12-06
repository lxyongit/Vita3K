package org.vita3k.emulator

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import android.util.Log
import java.io.File
import androidx.compose.runtime.snapshotFlow
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import org.vita3k.emulator.data.AppInfo
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.vita3k.emulator.data.AppRepository
import org.vita3k.emulator.data.AppStorage
import org.vita3k.emulator.data.FirmwareInstallState
import org.vita3k.emulator.data.SettingsRepository
import org.vita3k.emulator.ui.navigation.AppNavigation
import org.vita3k.emulator.ui.theme.Vita3KTheme
import org.vita3k.emulator.ui.viewmodel.AppAction
import org.vita3k.emulator.ui.viewmodel.AppsListViewModel
import org.vita3k.emulator.ui.viewmodel.InstallViewModel
import org.vita3k.emulator.ui.viewmodel.SettingsViewModel
import org.vita3k.emulator.ui.viewmodel.UserManagementViewModel

class MainActivity : AppCompatActivity() {
    private val appsListViewModel: AppsListViewModel by viewModels()
    private val installViewModel: InstallViewModel by viewModels()
    private val settingsViewModel: SettingsViewModel by viewModels()
    private val userManagementViewModel: UserManagementViewModel by viewModels()

    private val emulatorLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (appsListViewModel.initialized) {
            appsListViewModel.reloadAppsList()
        }
    }

    private var pendingFolderCallback: ((String?) -> Unit)? = null
    private var pendingFileCallback: ((String?) -> Unit)? = null
    private var pendingArchiveFolderCallback: ((List<String>) -> Unit)? = null
    private var pendingInstallFileExtensions: Set<String>? = null
    private var pendingArchiveFolderExtensions: Set<String>? = null
    private var pendingStorageAction: (() -> Unit)? = null
    private var pendingExternalAction: PendingExternalAction? = null
    private var isStorageRequestInProgress = false
    private var autoInstallPupsStarted = false
    private var emulatorStoragePathApplied = false
    private val storagePathMutex = Mutex()

    private sealed interface PendingExternalAction {
        val storagePath: String
        val requiresInstalledFirmware: Boolean

        data class Install(
            override val storagePath: String,
            val firmwarePaths: List<String>,
            val archivePath: String,
        ) : PendingExternalAction {
            override val requiresInstalledFirmware: Boolean = firmwarePaths.isEmpty()
        }

        data class Launch(
            override val storagePath: String,
            val titleId: String,
            val gameTitle: String,
        ) : PendingExternalAction {
            override val requiresInstalledFirmware: Boolean = true
        }

        data class Delete(
            override val storagePath: String,
            val titleId: String,
            val gameTitle: String,
        ) : PendingExternalAction {
            override val requiresInstalledFirmware: Boolean = false
        }

        data class InstallGpuDriver(
            override val storagePath: String,
            val driverPath: String,
        ) : PendingExternalAction {
            override val requiresInstalledFirmware: Boolean = false
        }
    }
    private val folderPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        isStorageRequestInProgress = false
        if (StorageAccess.hasStorageAccess(this)) {
            launchPendingStorageAction()
            checkAndAutoInstallPups()
        } else {
            cancelPendingStorageRequest()
        }
    }

    private val manageFolderAccessLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        isStorageRequestInProgress = false
        if (StorageAccess.hasStorageAccess(this)) {
            launchPendingStorageAction()
            checkAndAutoInstallPups()
        } else {
            cancelPendingStorageRequest()
        }
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val selectedPath = if (result.resultCode == RESULT_OK) {
            result.data?.data?.let { uri -> StorageAccess.resolveUriToPath(this, uri) }
        } else {
            null
        }
        val validatedPath = selectedPath?.takeIf { path ->
            pendingInstallFileExtensions?.let { allowed ->
                StorageAccess.matchesAllowedExtension(path, allowed)
            } ?: true
        }
        dispatchFileResult(validatedPath)
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (pendingArchiveFolderCallback != null) {
            val selectedPaths = if (result.resultCode == RESULT_OK) {
                result.data?.data?.let { treeUri ->
                    StorageAccess.resolveTreeFilePaths(
                        context = this,
                        treeUri = treeUri,
                        allowedExtensions = pendingArchiveFolderExtensions ?: emptySet()
                    )
                } ?: emptyList()
            } else {
                emptyList()
            }
            dispatchArchiveFolderResult(selectedPaths)
            return@registerForActivityResult
        }

        val selectedPath = if (result.resultCode == RESULT_OK) {
            result.data?.data?.let { uri -> StorageAccess.resolveTreeUriToPath(this, uri) }
        } else {
            null
        }
        dispatchFolderResult(selectedPath)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppStorage.acceptLaunchRoot(intent)

        prepareFrontendRuntime()
        setTheme(R.style.Theme_Vita3K)

        val storagePath = resolveStoragePath()
        val initialRoute = intent.getStringExtra(EXTRA_INITIAL_ROUTE)
        if (isSettingsRoute(initialRoute)) {
            AppStorage.setInitialSetupCompleted(this, true)
        }
        appsListViewModel.initialize(storagePath)

        setContent {
            Vita3KTheme {
                AppNavigation(
                    appsListViewModel = appsListViewModel,
                    installViewModel = installViewModel,
                    settingsViewModel = settingsViewModel,
                    userManagementViewModel = userManagementViewModel,
                    onCreateAppShortcut = { app -> createAppShortcut(app) },
                    initialRoute = initialRoute,
                    onAppLaunch = { app -> launchApp(app.titleId, app.title) }
                )
            }
        }

        observeInitializationState()
        handleExternalIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleExternalIntent(intent)
    }

    fun requestStorageFolderChange(onResult: (String?) -> Unit) {
        requestFolderPath(onResult)
    }

    fun requestFolderPath(onResult: (String?) -> Unit) {
        pendingFolderCallback = onResult
        pendingFileCallback = null
        pendingArchiveFolderCallback = null
        pendingInstallFileExtensions = null
        pendingArchiveFolderExtensions = null
        pendingStorageAction = { launchFolderPicker() }
        ensureStorageAccess()
    }

    fun requestFilePath(mimeTypes: Array<String>, onResult: (String?) -> Unit) {
        pendingFileCallback = onResult
        pendingFolderCallback = null
        pendingArchiveFolderCallback = null
        pendingInstallFileExtensions = null
        pendingArchiveFolderExtensions = null
        pendingStorageAction = { launchFilePicker(mimeTypes) }
        ensureStorageAccess()
    }

    fun requestInstallFilePath(
        allowedExtensions: Set<String>,
        onResult: (String?) -> Unit
    ) {
        pendingFileCallback = onResult
        pendingFolderCallback = null
        pendingArchiveFolderCallback = null
        pendingInstallFileExtensions = allowedExtensions
        pendingArchiveFolderExtensions = null
        pendingStorageAction = { launchInstallFilePicker() }
        ensureStorageAccess()
    }

    fun requestArchiveFolderPaths(
        allowedExtensions: Set<String>,
        onResult: (List<String>) -> Unit
    ) {
        pendingFileCallback = null
        pendingFolderCallback = null
        pendingArchiveFolderCallback = onResult
        pendingInstallFileExtensions = null
        pendingArchiveFolderExtensions = allowedExtensions
        pendingStorageAction = { launchInstallFolderPicker() }
        ensureStorageAccess()
    }

    override fun onResume() {
        super.onResume()
        prepareFrontendRuntime()
        checkAndAutoInstallPups()
    }

    private fun ensureStorageAccess() {
        if (StorageAccess.hasStorageAccess(this)) {
            launchPendingStorageAction()
            return
        }

        if (isStorageRequestInProgress) return
        isStorageRequestInProgress = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            manageFolderAccessLauncher.launch(StorageAccess.createManageAllFilesIntent(this))
            return
        }

        folderPermissionLauncher.launch(StorageAccess.missingStoragePermissions(this))
    }

    private fun launchApp(titleId: String, appTitle: String) {
        pendingExternalAction = PendingExternalAction.Launch(
            storagePath = resolveStoragePath(),
            titleId = titleId,
            gameTitle = appTitle,
        )
        processPendingExternalAction()
    }

    private fun createAppShortcut(app: AppInfo) {
        val created = Emulator.createShortcut(this, app.titleId, app.title, app.iconFile)
        val messageResId = if (created) {
            R.string.shortcut_create_requested
        } else {
            R.string.shortcut_create_unsupported
        }
        Toast.makeText(this, getString(messageResId), Toast.LENGTH_SHORT).show()
    }

    private fun launchFilePicker(mimeTypes: Array<String>) {
        filePickerLauncher.launch(StorageAccess.createFilePickerIntent(mimeTypes))
    }

    private fun launchInstallFilePicker() {
        filePickerLauncher.launch(StorageAccess.createInstallFilePickerIntent())
    }

    private fun launchFolderPicker() {
        folderPickerLauncher.launch(StorageAccess.createFolderPickerIntent())
    }

    private fun launchInstallFolderPicker() {
        folderPickerLauncher.launch(StorageAccess.createInstallFolderPickerIntent())
    }

    private fun launchPendingStorageAction() {
        val action = pendingStorageAction ?: return
        pendingStorageAction = null
        action.invoke()
    }

    private fun cancelPendingStorageRequest() {
        pendingStorageAction = null
        dispatchFileResult(null)
        dispatchFolderResult(null)
        dispatchArchiveFolderResult(emptyList())
    }

    private fun dispatchFolderResult(path: String?) {
        val callback = pendingFolderCallback
        pendingFolderCallback = null
        callback?.invoke(path?.takeIf { it.isNotBlank() })
    }

    private fun dispatchFileResult(path: String?) {
        val callback = pendingFileCallback
        pendingFileCallback = null
        pendingInstallFileExtensions = null
        callback?.invoke(path?.takeIf { it.isNotBlank() })
    }

    private fun dispatchArchiveFolderResult(paths: List<String>) {
        val callback = pendingArchiveFolderCallback
        pendingArchiveFolderCallback = null
        pendingArchiveFolderExtensions = null
        callback?.invoke(paths)
    }

    private fun prepareFrontendRuntime() {
        NativeLib.prepareFrontend()
    }

    private fun resolveStoragePath(): String = AppStorage.storageRootPath(this)

    private fun observeInitializationState() {
        lifecycleScope.launch {
            snapshotFlow {
                ExternalInitializationState(
                    hasStorageAccess = StorageAccess.hasStorageAccess(this@MainActivity),
                    initialized = appsListViewModel.initialized,
                    loading = appsListViewModel.loading,
                    firmwareInstallState = appsListViewModel.firmwareInstallState,
                )
            }.collect { state ->
                if (state.initialized && !emulatorStoragePathApplied) {
                    applyEmulatorStoragePath()
                }
                processPendingExternalAction()
                checkAndAutoInstallPups()
            }
        }
    }

    private suspend fun applyEmulatorStoragePath() = storagePathMutex.withLock {
        val targetPath = AppStorage.defaultStoragePath(this)
        val currentPath = NativeLib.getCurrentEmulatorPath()
        if (File(currentPath).absolutePath == File(targetPath).absolutePath) {
            emulatorStoragePathApplied = true
        } else if (SettingsRepository.setCurrentEmulatorPath(targetPath)) {
            emulatorStoragePathApplied = true
            autoInstallPupsStarted = false
            Log.i(TAG, "Applied emulator storage path: $targetPath")
            appsListViewModel.reloadAppsList()
        } else {
            Log.e(TAG, "Failed to apply emulator storage path: $targetPath")
        }
    }

    private fun handleExternalIntent(intent: Intent?) {
        AppStorage.acceptLaunchRoot(intent)
        emulatorStoragePathApplied = false
        cachePendingExternalAction(intent)
        lifecycleScope.launch {
            if (appsListViewModel.initialized) {
                applyEmulatorStoragePath()
            }
            processPendingExternalAction()
        }
    }

    private fun cachePendingExternalAction(intent: Intent?) {
        val storagePath = resolveStoragePath()

        val driverPath = intent?.getStringExtra("driver_path")
            ?.takeIf { it.isNotBlank() && intent.action == GPU_INSTALL_ACTION }
        if (driverPath != null) {
            intent?.removeExtra("driver_path")
            pendingExternalAction = PendingExternalAction.InstallGpuDriver(
                storagePath = storagePath,
                driverPath = driverPath,
            )
            return
        }

        val firmwarePaths = intent?.getStringArrayListExtra(EXTRA_INSTALL_FIRMWARE_PATHS)
            .orEmpty()
            .filter { it.isNotBlank() }
        val archivePath = intent?.getStringExtra(EXTRA_INSTALL_ARCHIVE_PATH)
            ?.takeIf { it.isNotBlank() }
        if (firmwarePaths.isNotEmpty() || archivePath != null) {
            intent?.removeExtra(EXTRA_INSTALL_FIRMWARE_PATHS)
            intent?.removeExtra(EXTRA_INSTALL_ARCHIVE_PATH)
            pendingExternalAction = PendingExternalAction.Install(
                storagePath = storagePath,
                firmwarePaths = firmwarePaths,
                archivePath = archivePath ?: "",
            )
            return
        }

        val deleteTitleId = intent?.getStringExtra(EXTRA_DELETE_TITLE_ID)
            ?.takeIf { it.isNotBlank() }
        if (deleteTitleId != null) {
            val deleteGameTitle = intent.getStringExtra(EXTRA_DELETE_GAME_TITLE)
                ?.takeIf { it.isNotBlank() }
                ?: deleteTitleId
            intent.removeExtra(EXTRA_DELETE_TITLE_ID)
            intent.removeExtra(EXTRA_DELETE_GAME_TITLE)
            pendingExternalAction = PendingExternalAction.Delete(
                storagePath = storagePath,
                titleId = deleteTitleId,
                gameTitle = deleteGameTitle,
            )
            return
        }

        val titleId = intent?.getStringExtra(Emulator.EXTRA_TITLE_ID)
            ?.takeIf { it.isNotBlank() }
            ?: return
        val gameTitle = intent?.getStringExtra(Emulator.EXTRA_GAME_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?: titleId
        intent?.removeExtra(Emulator.EXTRA_TITLE_ID)
        intent?.removeExtra(Emulator.EXTRA_GAME_TITLE)
        pendingExternalAction = PendingExternalAction.Launch(
            storagePath = storagePath,
            titleId = titleId,
            gameTitle = gameTitle,
        )
    }

    private fun processPendingExternalAction() {
        val action = pendingExternalAction ?: return

        if (!StorageAccess.hasStorageAccess(this)) {
            pendingStorageAction = { processPendingExternalAction() }
            ensureStorageAccess()
            return
        }

        if (!appsListViewModel.initialized) {
            if (!appsListViewModel.loading) {
                appsListViewModel.initialize(action.storagePath)
            }
            return
        }

        if (!emulatorStoragePathApplied || appsListViewModel.loading) return

        if (action.requiresInstalledFirmware && !appsListViewModel.firmwareInstallState.hasRequiredComponents) {
            return
        }

        pendingExternalAction = null
        Log.i(TAG, "Continuing pending external action: ${action.javaClass.simpleName}")
        when (action) {
            is PendingExternalAction.Install -> {
                if (action.archivePath.isNotEmpty()) {
                    if (action.firmwarePaths.isNotEmpty()) {
                        installViewModel.installFirmwareThenArchive(action.firmwarePaths, action.archivePath)
                    } else {
                        installViewModel.installArchive(action.archivePath, forceReinstall = false)
                    }
                } else if (action.firmwarePaths.isNotEmpty()) {
                    installViewModel.installFirmwareList(action.firmwarePaths)
                }
            }

            is PendingExternalAction.Launch -> {
                emulatorLauncher.launch(
                    Emulator.createLaunchIntent(this, action.titleId, action.gameTitle)
                )
            }

            is PendingExternalAction.Delete -> {
                runExternalDelete(action)
            }

            is PendingExternalAction.InstallGpuDriver -> {
                settingsViewModel.installCustomDriver(action.driverPath)
            }
        }
    }

    private fun runExternalDelete(action: PendingExternalAction.Delete) {
        lifecycleScope.launch {
            val deleteResult = runCatching {
                withContext(Dispatchers.IO) {
                    val availableActions = AppRepository.getAvailableAppActions(action.titleId)
                    if (!availableActions.contains(AppAction.DELETE_APPLICATION)) {
                        return@withContext true
                    }

                    if (availableActions.contains(AppAction.DELETE_SAVE_DATA)) {
                        val saveDeleted = NativeLib.performAppAction(
                            action.titleId,
                            AppAction.DELETE_SAVE_DATA.maskBit,
                        )
                        if (!saveDeleted) {
                            return@withContext false
                        }
                    }

                    NativeLib.performAppAction(
                        action.titleId,
                        AppAction.DELETE_APPLICATION.maskBit,
                    )
                }
            }

            val resultIntent = Intent().apply {
                putExtra(EXTRA_DELETE_TITLE_ID, action.titleId)
                putExtra(EXTRA_DELETE_GAME_TITLE, action.gameTitle)
                if (deleteResult.exceptionOrNull() == null && deleteResult.getOrDefault(false).not()) {
                    putExtra(EXTRA_DELETE_ERROR_MESSAGE, "Vita3K delete action returned false")
                }
                deleteResult.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }?.let {
                    putExtra(EXTRA_DELETE_ERROR_MESSAGE, it)
                }
            }

            setResult(
                if (deleteResult.getOrDefault(false)) RESULT_OK else RESULT_CANCELED,
                resultIntent,
            )
            finish()
        }
    }

    private fun checkAndAutoInstallPups() {
        if (autoInstallPupsStarted || !emulatorStoragePathApplied) return
        if (!StorageAccess.hasStorageAccess(this)) return
        if (!appsListViewModel.initialized || appsListViewModel.loading) return
        val pendingInstall = pendingExternalAction as? PendingExternalAction.Install
        if (pendingInstall?.firmwarePaths?.isNotEmpty() == true) return
        if (installViewModel.installing) return
        if (appsListViewModel.firmwareInstallState.hasRequiredComponents) return

        val pupDir = File(AppStorage.defaultStoragePath(this), "pup")
        if (!pupDir.exists() || !pupDir.isDirectory) return

        val components = appsListViewModel.firmwareInstallState.components
        val pupFiles = buildList {
            if (!components.preinstalled) add(File(pupDir, "preinstall.PUP"))
            if (!components.main) add(File(pupDir, "psvupdate.PUP"))
            if (!components.fontPackage) add(File(pupDir, "font.PUP"))
        }
            .filter { it.isFile }
            .map { it.absolutePath }

        if (pupFiles.isNotEmpty()) {
            autoInstallPupsStarted = true
            Log.i(
                TAG,
                "Auto-installing missing firmware files: ${pupFiles.joinToString { File(it).name }}"
            )
            installViewModel.installFirmwareList(pupFiles)
        }
    }

    private data class ExternalInitializationState(
        val hasStorageAccess: Boolean,
        val initialized: Boolean,
        val loading: Boolean,
        val firmwareInstallState: FirmwareInstallState,
    )

    companion object {
        private const val TAG = "Vita3K/MainActivity"
        const val GPU_INSTALL_ACTION = "com.gzhuaiyun.vita3k.GPU_INSTALL"
        const val EXTRA_INITIAL_ROUTE = "org.vita3k.emulator.extra.INITIAL_ROUTE"
        const val EXTRA_STORAGE_PATH = "org.vita3k.emulator.extra.STORAGE_PATH"
        private const val EXTRA_INSTALL_FIRMWARE_PATHS = "org.vita3k.emulator.extra.INSTALL_FIRMWARE_PATHS"
        private const val EXTRA_INSTALL_ARCHIVE_PATH = "org.vita3k.emulator.extra.INSTALL_ARCHIVE_PATH"
        const val EXTRA_DELETE_TITLE_ID = "org.vita3k.emulator.extra.DELETE_TITLE_ID"
        const val EXTRA_DELETE_GAME_TITLE = "org.vita3k.emulator.extra.DELETE_GAME_TITLE"
        const val EXTRA_DELETE_ERROR_MESSAGE = "org.vita3k.emulator.extra.DELETE_ERROR_MESSAGE"

        const val ROUTE_INITIAL_SETUP = "initial_setup"
        const val ROUTE_INITIAL_SETUP_MANUAL = "initial_setup/manual"
        const val ROUTE_APPS_LIST = "apps_list"
        const val ROUTE_SETTINGS = "settings"
        const val ROUTE_USER_MANAGEMENT = "users"
        const val ROUTE_TROPHIES = "trophies"

        fun isCustomSettingsRoute(route: String?): Boolean {
            return route?.startsWith("settings/custom/") == true
        }

        fun isSettingsRoute(route: String?): Boolean {
            return route == ROUTE_SETTINGS || isCustomSettingsRoute(route)
        }
    }
}
