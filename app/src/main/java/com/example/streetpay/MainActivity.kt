package com.example.streetpay

import android.Manifest
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import com.example.streetpay.ui.screens.actions.ActionFormScreen
import com.example.streetpay.ui.screens.actions.ActionHistoryScreen
import com.example.streetpay.ui.screens.actions.ActionRunScreen
import com.example.streetpay.ui.screens.actions.ActionsScreen
import com.example.streetpay.ui.screens.actions.AuthorizationDialog
import com.example.streetpay.ui.screens.actions.ContactsScreen
import com.example.streetpay.ui.viewmodel.ActionsViewModel
import com.example.streetpay.ui.viewmodel.SafetyViewModel
import com.example.streetpay.ui.viewmodel.LearnWarnViewModel
import com.example.streetpay.learnwarn.LearnWarnRules
import com.example.streetpay.ui.screens.learnwarn.LearnScreen
import com.example.streetpay.ui.screens.learnwarn.LessonScreen
import com.example.streetpay.ui.screens.learnwarn.WarnScreen
import com.example.streetpay.ui.screens.settings.TrusteesScreen
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.streetpay.data.AppMode
import com.example.streetpay.data.AppPrefs
import com.example.streetpay.gesture.GestureRecognizerHelper
import com.example.streetpay.mode.AppModeController
import com.example.streetpay.mode.KioskManager
import com.example.streetpay.alerts.NewPaymentAlerts
import com.example.streetpay.sms.SmsScanner
import com.example.streetpay.util.SoundManager
import com.example.streetpay.ui.screens.AnalyticsScreen
import com.example.streetpay.ui.screens.PairingApprovalDialog
import com.example.streetpay.ui.screens.QrScanScreen
import com.example.streetpay.ui.screens.SettingsScreen
import com.example.streetpay.ui.screens.TransactionListScreen
import com.example.streetpay.ui.theme.StreetPayTheme
import com.example.streetpay.ui.viewmodel.TransactionViewModel
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

// FragmentActivity (a ComponentActivity) so BiometricPrompt can unlock the saved MoMo PIN.
class MainActivity : androidx.fragment.app.FragmentActivity(), GestureRecognizerHelper.GestureRecognizerListener {
    private var smsObserver: ContentObserver? = null
    private lateinit var cameraExecutor: ExecutorService
    private var gestureHelper: GestureRecognizerHelper? = null
    private var viewModel: TransactionViewModel? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        cameraExecutor = Executors.newSingleThreadExecutor()

        // Create an observer to watch the SMS inbox for changes while app is open
        smsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                lifecycleScope.launch {
                    // Quick scan of last 5 messages when a change is detected
                    val added = SmsScanner.scanInbox(this@MainActivity, limit = 5)
                    // Alerts are de-duplicated, so a payment the SMS receiver already handled stays quiet.
                    added.forEach { NewPaymentAlerts.onNewTransaction(this@MainActivity, it, wakeScreen = false) }
                }
            }
        }

        // Register the observer
        contentResolver.registerContentObserver(
            Telephony.Sms.CONTENT_URI,
            true,
            smsObserver!!
        )

        val requestPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { permissions ->
            if (permissions[Manifest.permission.READ_SMS] == true) {
                lifecycleScope.launch {
                    SmsScanner.scanInbox(this@MainActivity)
                }
            }
            if (permissions[Manifest.permission.CAMERA] == true) {
                startCamera()
            }
        }

        setContent {
          StreetPayTheme {
            val navController = rememberNavController()
            val vm: TransactionViewModel = viewModel()
            viewModel = vm

            val isGestureEnabled by vm.isGestureEnabled.collectAsState()
            val isShowOverLockScreen by vm.isShowOverLockScreenEnabled.collectAsState()
            val isKeepScreenOn by vm.isKeepScreenOnEnabled.collectAsState()
            val appMode by vm.appMode.collectAsState()
            val previousMode = remember { mutableStateOf<AppMode?>(null) }

            // Start/stop per-mode behaviour on launch and whenever the mode changes.
            LaunchedEffect(appMode) {
                AppModeController.applyBackground(this@MainActivity, appMode)
                if (appMode == AppMode.KIOSK) {
                    KioskManager.enter(this@MainActivity)
                } else if (previousMode.value == AppMode.KIOSK || KioskManager.isInLockTask(this@MainActivity)) {
                    KioskManager.exit(this@MainActivity, keepScreenOn = vm.isKeepScreenOnEnabled.value)
                }
                previousMode.value = appMode
            }

            LaunchedEffect(isShowOverLockScreen) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    setShowWhenLocked(isShowOverLockScreen)
                    setTurnScreenOn(isShowOverLockScreen)
                } else {
                    @Suppress("DEPRECATION")
                    if (isShowOverLockScreen) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
                    }
                }
            }

            LaunchedEffect(isKeepScreenOn, appMode) {
                if (isKeepScreenOn || appMode == AppMode.KIOSK) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            LaunchedEffect(isGestureEnabled) {
                if (isGestureEnabled) {
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        startCamera()
                    }
                } else {
                    stopCamera()
                }
            }

            LaunchedEffect(Unit) {
                requestPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.READ_SMS, 
                        Manifest.permission.RECEIVE_SMS,
                        Manifest.permission.CAMERA
                    )
                )
                // Also scan on startup in case permissions were already granted
                // Startup import of older messages: one sound at most, never spoken.
                val found = SmsScanner.scanInbox(this@MainActivity)
                if (found.any { !it.suspicious } && vm.isSoundEnabled.value) {
                    SoundManager.playNotificationSound(this@MainActivity, vm.notificationSoundUri.value)
                }
            }

            // Server mode: another phone asked to pair (needs the admin PIN to allow).
            PairingApprovalDialog(vm)

            // Approval for actions (local, Kiosk PIN, or a request from the paired Server phone).
            AuthorizationDialog()
            // Paired phone: give the PIN for a balance check running on the Server phone.
            com.example.streetpay.ui.screens.RemotePinDialog()

            val actionsVm: ActionsViewModel = viewModel()
            val safetyVm: SafetyViewModel = viewModel()
            val learnWarnVm: LearnWarnViewModel = viewModel()
            val backStack by navController.currentBackStackEntryAsState()
            val route = backStack?.destination?.route
            val topLevel = listOf(
                Triple("transactions", "Transactions", Icons.AutoMirrored.Filled.ReceiptLong),
                Triple("actions", "Actions", Icons.Default.SwapHoriz),
                Triple("analytics", "Analytics", Icons.AutoMirrored.Filled.TrendingUp)
            )
            fun openTab(target: String) {
                navController.navigate(target) {
                    popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
            }

            Scaffold(
                contentWindowInsets = WindowInsets(0),
                bottomBar = {
                    if (route in topLevel.map { it.first }) {
                        NavigationBar {
                            topLevel.forEach { (target, label, icon) ->
                                NavigationBarItem(
                                    selected = route == target,
                                    onClick = { openTab(target) },
                                    icon = { Icon(icon, contentDescription = null) },
                                    label = { Text(label) }
                                )
                            }
                        }
                    }
                }
            ) { inner ->
            NavHost(
                navController = navController,
                startDestination = "transactions",
                modifier = Modifier.padding(inner).consumeWindowInsets(inner)
            ) {
                composable("transactions") {
                    // In Kiosk mode Back on the main screen must not close the app.
                    BackHandler(enabled = appMode == AppMode.KIOSK) {}
                    TransactionListScreen(
                        viewModel = vm,
                        onNavigateToAnalytics = { openTab("analytics") },
                        onNavigateToSettings = { navController.navigate("settings") }
                    )
                }
                composable("analytics") {
                    AnalyticsScreen(viewModel = vm, onBack = null)
                }
                composable("actions") {
                    ActionsScreen(
                        onOpenAction = { navController.navigate("action/$it") },
                        onOpenContacts = { navController.navigate("contacts") },
                        onOpenHistory = { navController.navigate("history") },
                        showLearnWarn = LearnWarnRules.isAvailable(appMode),
                        onOpenLearn = { navController.navigate("learn") },
                        onOpenWarn = { navController.navigate("warn") }
                    )
                }
                // Learn & Warn: not in Server mode (nobody uses that phone); leaves if the mode changes.
                composable("learn") {
                    if (!LearnWarnRules.isAvailable(appMode)) { LaunchedEffect(Unit) { navController.popBackStack() }; return@composable }
                    LearnScreen(
                        viewModel = learnWarnVm,
                        onBack = { navController.popBackStack() },
                        onOpenLesson = { navController.navigate("lesson/$it") }
                    )
                }
                composable("lesson/{id}") { entry ->
                    if (!LearnWarnRules.isAvailable(appMode)) { LaunchedEffect(Unit) { navController.popBackStack() }; return@composable }
                    LessonScreen(
                        lessonId = entry.arguments?.getString("id").orEmpty(),
                        viewModel = learnWarnVm,
                        onBack = { navController.popBackStack() }
                    )
                }
                composable("warn") {
                    if (!LearnWarnRules.isAvailable(appMode)) { LaunchedEffect(Unit) { navController.popBackStack() }; return@composable }
                    WarnScreen(viewModel = learnWarnVm, onBack = { navController.popBackStack() })
                }
                composable("action/{id}") { entry ->
                    ActionFormScreen(
                        actionId = entry.arguments?.getString("id").orEmpty(),
                        viewModel = actionsVm,
                        onBack = { navController.popBackStack() },
                        onStarted = { runId ->
                            navController.navigate("run/$runId") { popUpTo("actions") }
                        }
                    )
                }
                composable("run/{id}") { entry ->
                    ActionRunScreen(
                        runId = entry.arguments?.getString("id").orEmpty(),
                        viewModel = actionsVm,
                        safetyViewModel = safetyVm,
                        onDone = { navController.popBackStack() }
                    )
                }
                composable("history") {
                    ActionHistoryScreen(
                        viewModel = actionsVm,
                        safetyViewModel = safetyVm,
                        onBack = { navController.popBackStack() },
                        onOpenRun = { navController.navigate("run/$it") }
                    )
                }
                composable("contacts") {
                    ContactsScreen(viewModel = actionsVm, onBack = { navController.popBackStack() })
                }
                composable("settings") {
                    SettingsScreen(
                        viewModel = vm,
                        onBack = { navController.popBackStack() },
                        onScanPairingCode = { navController.navigate("pair-scan") },
                        safetyViewModel = safetyVm,
                        onOpenTrustees = { navController.navigate("trustees") }
                    )
                }
                composable("trustees") {
                    TrusteesScreen(viewModel = safetyVm, onBack = { navController.popBackStack() })
                }
                composable("pair-scan") {
                    QrScanScreen(
                        onScanned = { code ->
                            navController.popBackStack()
                            vm.startPairing(code)
                        },
                        onBack = { navController.popBackStack() },
                        onCameraReleased = { restartGestureCameraIfEnabled() }
                    )
                }
            }
            }
          }
        }
    }

    override fun onResume() {
        super.onResume()
        // A device owner can re-lock silently (e.g. after the screen was unpinned another way).
        if (AppPrefs.appMode(this) == AppMode.KIOSK &&
            KioskManager.isDeviceOwner(this) &&
            !KioskManager.isInLockTask(this)
        ) {
            KioskManager.enter(this)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && AppPrefs.appMode(this) == AppMode.KIOSK) {
            KioskManager.hideSystemBars(this)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        // Stop watching for SMS changes when app is closed to save battery
        smsObserver?.let {
            contentResolver.unregisterContentObserver(it)
        }
    }

    override fun onError(error: String) {
        Log.e("MainActivity", "Gesture Error: $error")
    }

    override fun onResults(action: String) {
        if (viewModel?.isGestureEnabled?.value == true) {
            viewModel?.handleExternalCommand(action)
        }
    }

    /** The QR scanner borrows the camera; give it back to hand-gesture control afterwards. */
    private fun restartGestureCameraIfEnabled() {
        if (viewModel?.isGestureEnabled?.value == true &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            if (viewModel?.isGestureEnabled?.value == false) return@addListener // Safety check

            if (gestureHelper == null) {
                gestureHelper = GestureRecognizerHelper(this, this)
            }

            val cameraProvider = cameraProviderFuture.get()

            val imageAnalyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor) { imageProxy ->
                        processImageProxy(imageProxy)
                    }
                }

            val cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, cameraSelector, imageAnalyzer)
            } catch (e: Exception) {
                Log.e("MainActivity", "Use case binding failed", e)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            cameraProvider.unbindAll()
            Log.d("MainActivity", "Camera stopped to save battery")
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processImageProxy(imageProxy: ImageProxy) {
        val bitmap = imageProxy.toBitmap()
        // Front camera image is often mirrored, and we might need to rotate it
        val matrix = Matrix().apply {
            postRotate(imageProxy.imageInfo.rotationDegrees.toFloat())
            postScale(-1f, 1f, bitmap.width / 2f, bitmap.height / 2f)
        }
        val rotatedBitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        
        gestureHelper?.recognizeLiveStream(rotatedBitmap)
        imageProxy.close()
    }
}
