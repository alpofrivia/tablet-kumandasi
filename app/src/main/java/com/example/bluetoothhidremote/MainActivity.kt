package com.example.bluetoothhidremote

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import kotlin.math.abs
import kotlin.math.hypot

class MainActivity : AppCompatActivity() {

    private enum class RemoteTab(val index: Int) {
        BOOK(0),
        MEDIA(1),
        TRACKPAD(2);

        companion object {
            fun fromIndex(index: Int): RemoteTab = entries.firstOrNull { it.index == index } ?: BOOK
        }
    }

    // Üst durum çubuğu
    private lateinit var viewStatusDot: View
    private lateinit var tvDeviceStatus: TextView
    private lateinit var connectButton: Button
    private lateinit var reconnectButton: Button

    // Sekmeler ve paneller
    private lateinit var tabBook: Button
    private lateinit var tabMedia: Button
    private lateinit var tabTrackpad: Button
    private lateinit var panelBook: View
    private lateinit var panelMedia: View
    private lateinit var panelTrackpad: View

    // Medya 10 sn mod butonu
    private lateinit var btnSeekModeToggle: Button

    private lateinit var prefs: SharedPreferences
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var hidDevice: BluetoothHidDevice? = null
    private var connectedDevice: BluetoothDevice? = null
    private var pendingDevice: BluetoothDevice? = null

    private var isAppRegistered = false
    private var isConnectingState = false
    private var openPickerAfterSetup = false
    private var shouldAutoConnect = false
    private var useJLForSeek = false

    private var activeMouseButtons = 0
    private var lastHintToastTime = 0L

    // Trackpad durum değişkenleri
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastScrollY = 0f
    private var downTime = 0L
    private var maxPointerCount = 0
    private var movedBeyondTapSlop = false
    private var remX = 0f
    private var remY = 0f
    private var remScroll = 0f
    private var touchSlop = 16f
    private var scrollStepPx = 28f

    private val releaseTapClickRunnable = Runnable {
        activeMouseButtons = activeMouseButtons and MOUSE_BTN_LEFT.inv()
        sendMouseReport(activeMouseButtons, 0, 0, 0)
    }

    private val requiredPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            emptyArray()
        }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            ensureBluetoothAndProxy()
        } else {
            openPickerAfterSetup = false
            shouldAutoConnect = false
            Toast.makeText(
                this,
                R.string.permission_required_message,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (bluetoothAdapter?.isEnabled == true) {
            initHidProxy()
            if (openPickerAfterSetup) {
                openPickerAfterSetup = false
                showConnectDialog()
            } else if (shouldAutoConnect && isAppRegistered) {
                shouldAutoConnect = false
                attemptAutoConnect()
            }
        } else {
            openPickerAfterSetup = false
            shouldAutoConnect = false
            Toast.makeText(this, R.string.bluetooth_enable_required, Toast.LENGTH_SHORT).show()
        }
    }

    private val profileServiceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hidDevice = proxy as BluetoothHidDevice
                registerHidApp()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hidDevice = null
                isAppRegistered = false
                connectedDevice = null
                isConnectingState = false
                updateConnectionUi()
            }
        }
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        @SuppressLint("MissingPermission")
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            isAppRegistered = registered
            if (registered) {
                val target = pendingDevice
                pendingDevice = null
                if (target != null && hasBluetoothPermissions()) {
                    connectToDevice(target)
                } else if (pluggedDevice != null && hasBluetoothPermissions()) {
                    val state = hidDevice?.getConnectionState(pluggedDevice)
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        connectedDevice = pluggedDevice
                        isConnectingState = false
                        saveLastDevice(pluggedDevice)
                        shouldAutoConnect = false
                    } else if (shouldAutoConnect) {
                        shouldAutoConnect = false
                        attemptAutoConnect()
                    }
                } else if (shouldAutoConnect) {
                    shouldAutoConnect = false
                    attemptAutoConnect()
                }
            } else {
                connectedDevice = null
                isConnectingState = false
            }
            updateConnectionUi()
        }

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedDevice = device
                    isConnectingState = false
                    shouldAutoConnect = false
                    if (device != null) {
                        saveLastDevice(device)
                    }
                    updateConnectionUi()
                    val name = if (hasBluetoothPermissions()) device?.name else null
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.connected_toast, name ?: getString(R.string.unknown_device)),
                        Toast.LENGTH_SHORT
                    ).show()
                }

                BluetoothProfile.STATE_CONNECTING -> {
                    isConnectingState = true
                    updateConnectionUi()
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    val wasConnected = connectedDevice != null
                    if (device == null || connectedDevice == null || device.address == connectedDevice?.address) {
                        connectedDevice = null
                    }
                    isConnectingState = false
                    activeMouseButtons = 0
                    updateConnectionUi()
                    if (wasConnected) {
                        Toast.makeText(
                            this@MainActivity,
                            R.string.disconnected_toast,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            if (device == null || !hasBluetoothPermissions()) return
            val emptyReport = when (id) {
                REPORT_ID_CONSUMER -> ByteArray(CONSUMER_REPORT_SIZE)
                REPORT_ID_KEYBOARD -> ByteArray(KEYBOARD_REPORT_SIZE)
                REPORT_ID_MOUSE -> ByteArray(MOUSE_REPORT_SIZE)
                else -> ByteArray(KEYBOARD_REPORT_SIZE)
            }
            hidDevice?.replyReport(device, type, id, emptyReport)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        shouldAutoConnect = getSavedDeviceAddress() != null
        useJLForSeek = prefs.getBoolean(KEY_USE_JL_SEEK, false)

        val density = resources.displayMetrics.density
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        scrollStepPx = (18f * density).coerceAtLeast(16f)

        val bluetoothManager = getSystemService(BluetoothManager::class.java)
        bluetoothAdapter = bluetoothManager?.adapter

        bindViews()
        setupTabs()
        setupBookControls()
        setupMediaControls()
        setupTrackpadControls()

        val initialTab = RemoteTab.fromIndex(prefs.getInt(KEY_LAST_TAB, RemoteTab.BOOK.index))
        selectTab(initialTab, vibrate = false)
        updateSeekModeLabel()
        updateConnectionUi()

        if (bluetoothAdapter == null) {
            Toast.makeText(this, R.string.bluetooth_not_supported, Toast.LENGTH_LONG).show()
            connectButton.isEnabled = false
            reconnectButton.visibility = View.GONE
        } else if (hasBluetoothPermissions() && bluetoothAdapter?.isEnabled == true) {
            initHidProxy()
        }
    }

    override fun onPause() {
        super.onPause()
        releaseAllInputs()
    }

    @SuppressLint("MissingPermission")
    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
        if (hasBluetoothPermissions()) {
            if (isAppRegistered) {
                hidDevice?.unregisterApp()
            }
            hidDevice?.let {
                bluetoothAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it)
            }
        }
        hidDevice = null
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (event?.repeatCount == 0) {
                    window.decorView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (connectedDevice != null) {
                        sendConsumerReport(CONSUMER_VOL_UP)
                    } else {
                        showNotConnectedToast()
                    }
                }
                true
            }

            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event?.repeatCount == 0) {
                    window.decorView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (connectedDevice != null) {
                        sendConsumerReport(CONSUMER_VOL_DOWN)
                    } else {
                        showNotConnectedToast()
                    }
                }
                true
            }

            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (connectedDevice != null) {
                    sendConsumerReport(0)
                }
                true
            }

            else -> super.onKeyUp(keyCode, event)
        }
    }

    private fun bindViews() {
        viewStatusDot = findViewById(R.id.viewStatusDot)
        tvDeviceStatus = findViewById(R.id.tvDeviceStatus)
        connectButton = findViewById(R.id.btnConnect)
        reconnectButton = findViewById(R.id.btnReconnect)

        tabBook = findViewById(R.id.tabBook)
        tabMedia = findViewById(R.id.tabMedia)
        tabTrackpad = findViewById(R.id.tabTrackpad)

        panelBook = findViewById(R.id.panelBook)
        panelMedia = findViewById(R.id.panelMedia)
        panelTrackpad = findViewById(R.id.panelTrackpad)

        btnSeekModeToggle = findViewById(R.id.btnSeekModeToggle)

        connectButton.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onConnectClicked()
        }

        reconnectButton.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onReconnectClicked()
        }
    }

    private fun setupTabs() {
        tabBook.setOnClickListener { selectTab(RemoteTab.BOOK, vibrate = true) }
        tabMedia.setOnClickListener { selectTab(RemoteTab.MEDIA, vibrate = true) }
        tabTrackpad.setOnClickListener { selectTab(RemoteTab.TRACKPAD, vibrate = true) }
    }

    private fun selectTab(tab: RemoteTab, vibrate: Boolean) {
        if (vibrate) {
            window.decorView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        releaseAllInputs()

        tabBook.isSelected = tab == RemoteTab.BOOK
        tabMedia.isSelected = tab == RemoteTab.MEDIA
        tabTrackpad.isSelected = tab == RemoteTab.TRACKPAD

        panelBook.visibility = if (tab == RemoteTab.BOOK) View.VISIBLE else View.GONE
        panelMedia.visibility = if (tab == RemoteTab.MEDIA) View.VISIBLE else View.GONE
        panelTrackpad.visibility = if (tab == RemoteTab.TRACKPAD) View.VISIBLE else View.GONE

        prefs.edit().putInt(KEY_LAST_TAB, tab.index).apply()
    }

    private fun setupBookControls() {
        bindConsumerHoldButton(findViewById(R.id.bookLeftTouchArea), CONSUMER_VOL_DOWN)
        bindConsumerHoldButton(findViewById(R.id.bookRightTouchArea), CONSUMER_VOL_UP)
        bindConsumerHoldButton(findViewById(R.id.btnBookBrightnessDown), CONSUMER_BRIGHTNESS_DOWN)
        bindConsumerHoldButton(findViewById(R.id.btnBookBrightnessUp), CONSUMER_BRIGHTNESS_UP)
        bindConsumerHoldButton(findViewById(R.id.btnBookBack), CONSUMER_AC_BACK)
    }

    private fun setupMediaControls() {
        btnSeekModeToggle.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            useJLForSeek = !useJLForSeek
            prefs.edit().putBoolean(KEY_USE_JL_SEEK, useJLForSeek).apply()
            updateSeekModeLabel()
        }

        bindKeyboardHoldButton(findViewById(R.id.btnMediaSeekBack)) {
            if (useJLForSeek) HID_KEY_J else HID_KEY_LEFT_ARROW
        }
        bindKeyboardHoldButton(findViewById(R.id.btnMediaSeekForward)) {
            if (useJLForSeek) HID_KEY_L else HID_KEY_RIGHT_ARROW
        }

        bindConsumerHoldButton(findViewById(R.id.btnMediaPlayPause), CONSUMER_PLAY_PAUSE)
        bindConsumerHoldButton(findViewById(R.id.btnMediaPrevTrack), CONSUMER_SCAN_PREV)
        bindConsumerHoldButton(findViewById(R.id.btnMediaRewind), CONSUMER_REWIND)
        bindConsumerHoldButton(findViewById(R.id.btnMediaFastForward), CONSUMER_FAST_FORWARD)
        bindConsumerHoldButton(findViewById(R.id.btnMediaNextTrack), CONSUMER_SCAN_NEXT)
        bindConsumerHoldButton(findViewById(R.id.btnMediaVolDown), CONSUMER_VOL_DOWN)
        bindConsumerHoldButton(findViewById(R.id.btnMediaMute), CONSUMER_MUTE)
        bindConsumerHoldButton(findViewById(R.id.btnMediaVolUp), CONSUMER_VOL_UP)
        bindConsumerHoldButton(findViewById(R.id.btnMediaBrightnessDown), CONSUMER_BRIGHTNESS_DOWN)
        bindConsumerHoldButton(findViewById(R.id.btnMediaBrightnessUp), CONSUMER_BRIGHTNESS_UP)
        bindConsumerHoldButton(findViewById(R.id.btnMediaLock), CONSUMER_POWER)
        bindConsumerHoldButton(findViewById(R.id.btnMediaBack), CONSUMER_AC_BACK)
        bindConsumerHoldButton(findViewById(R.id.btnMediaHome), CONSUMER_AC_HOME)
    }

    private fun setupTrackpadControls() {
        val surface = findViewById<View>(R.id.trackpadSurface)
        surface.setOnTouchListener { v, event ->
            handleTrackpadTouch(v, event)
        }

        bindMouseButton(findViewById(R.id.btnMouseLeft), MOUSE_BTN_LEFT)
        bindMouseButton(findViewById(R.id.btnMouseRight), MOUSE_BTN_RIGHT)
        bindConsumerHoldButton(findViewById(R.id.btnTrackpadBack), CONSUMER_AC_BACK)
        bindConsumerHoldButton(findViewById(R.id.btnTrackpadHome), CONSUMER_AC_HOME)
    }

    private fun handleTrackpadTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                downX = event.getX(0)
                downY = event.getY(0)
                lastX = downX
                lastY = downY
                downTime = event.eventTime
                maxPointerCount = 1
                movedBeyondTapSlop = false
                remX = 0f
                remY = 0f
                remScroll = 0f
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointerCount = maxOf(maxPointerCount, event.pointerCount)
                if (event.pointerCount >= 2) {
                    lastScrollY = (event.getY(0) + event.getY(1)) * 0.5f
                    remScroll = 0f
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val avgY = (event.getY(0) + event.getY(1)) * 0.5f
                    val dy = avgY - lastScrollY
                    lastScrollY = avgY

                    if (abs(dy) > 1f) {
                        movedBeyondTapSlop = true
                    }

                    if (connectedDevice != null) {
                        val scaled = (dy / scrollStepPx) + remScroll
                        val wheelSteps = scaled.toInt().coerceIn(-127, 127)
                        if (wheelSteps != 0) {
                            remScroll = scaled - wheelSteps
                            sendMouseReport(activeMouseButtons, 0, 0, wheelSteps)
                        }
                    }
                } else {
                    var idx = event.findPointerIndex(activePointerId)
                    if (idx < 0) {
                        activePointerId = event.getPointerId(0)
                        lastX = event.getX(0)
                        lastY = event.getY(0)
                        return true
                    }

                    val x = event.getX(idx)
                    val y = event.getY(idx)

                    if (!movedBeyondTapSlop && hypot(x - downX, y - downY) > touchSlop) {
                        movedBeyondTapSlop = true
                    }

                    if (movedBeyondTapSlop && maxPointerCount == 1) {
                        val rawDx = x - lastX
                        val rawDy = y - lastY

                        if (connectedDevice != null) {
                            val speed = hypot(rawDx, rawDy)
                            val gain = (1.45f + speed * 0.04f).coerceAtMost(3.2f)
                            val scaledDx = rawDx * gain + remX
                            val scaledDy = rawDy * gain + remY

                            val sendDx = scaledDx.toInt().coerceIn(-127, 127)
                            val sendDy = scaledDy.toInt().coerceIn(-127, 127)
                            remX = scaledDx - sendDx
                            remY = scaledDy - sendDy

                            if (sendDx != 0 || sendDy != 0) {
                                sendMouseReport(activeMouseButtons, sendDx, sendDy, 0)
                            }
                        }
                    }

                    lastX = x
                    lastY = y
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val upIdx = event.actionIndex
                if (event.pointerCount == 2) {
                    val remIdx = if (upIdx == 0) 1 else 0
                    activePointerId = event.getPointerId(remIdx)
                    lastX = event.getX(remIdx)
                    lastY = event.getY(remIdx)
                    remX = 0f
                    remY = 0f
                } else if (event.pointerCount > 2) {
                    var sumY = 0f
                    var count = 0
                    for (i in 0 until event.pointerCount) {
                        if (i != upIdx && count < 2) {
                            sumY += event.getY(i)
                            count++
                        }
                    }
                    if (count == 2) {
                        lastScrollY = sumY * 0.5f
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                view.performClick()
                val elapsed = event.eventTime - downTime
                if (maxPointerCount == 1 && !movedBeyondTapSlop && elapsed <= TAP_TIMEOUT_MS) {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (connectedDevice == null) {
                        showNotConnectedToast()
                    } else {
                        performTrackpadTapClick()
                    }
                }
                activePointerId = MotionEvent.INVALID_POINTER_ID
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                return true
            }

            else -> return false
        }
    }

    private fun performTrackpadTapClick() {
        mainHandler.removeCallbacks(releaseTapClickRunnable)
        activeMouseButtons = activeMouseButtons or MOUSE_BTN_LEFT
        sendMouseReport(activeMouseButtons, 0, 0, 0)
        mainHandler.postDelayed(releaseTapClickRunnable, 30L)
    }

    private fun bindConsumerHoldButton(view: View, usageBitMask: Int) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (connectedDevice == null) {
                        showNotConnectedToast()
                    } else {
                        sendConsumerReport(usageBitMask)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    v.performClick()
                    sendConsumerReport(0)
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    sendConsumerReport(0)
                    true
                }

                else -> false
            }
        }
    }

    private fun bindKeyboardHoldButton(view: View, keyCodeProvider: () -> Byte) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (connectedDevice == null) {
                        showNotConnectedToast()
                    } else {
                        sendKeyboardReport(keyCodeProvider())
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    v.performClick()
                    sendKeyboardReport(0x00)
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    sendKeyboardReport(0x00)
                    true
                }

                else -> false
            }
        }
    }

    private fun bindMouseButton(view: View, buttonMask: Int) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (connectedDevice == null) {
                        showNotConnectedToast()
                    } else {
                        mainHandler.removeCallbacks(releaseTapClickRunnable)
                        activeMouseButtons = activeMouseButtons or buttonMask
                        sendMouseReport(activeMouseButtons, 0, 0, 0)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    v.performClick()
                    activeMouseButtons = activeMouseButtons and buttonMask.inv()
                    sendMouseReport(activeMouseButtons, 0, 0, 0)
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    activeMouseButtons = activeMouseButtons and buttonMask.inv()
                    sendMouseReport(activeMouseButtons, 0, 0, 0)
                    true
                }

                else -> false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendConsumerReport(bitMask: Int) {
        val device = connectedDevice ?: return
        val proxy = hidDevice ?: return
        if (!hasBluetoothPermissions()) return

        val lowByte = (bitMask and 0xFF).toByte()
        val highByte = ((bitMask ushr 8) and 0xFF).toByte()
        proxy.sendReport(device, REPORT_ID_CONSUMER.toInt(), byteArrayOf(lowByte, highByte))
    }

    @SuppressLint("MissingPermission")
    private fun sendKeyboardReport(keyCode: Byte, modifier: Byte = 0x00) {
        val device = connectedDevice ?: return
        val proxy = hidDevice ?: return
        if (!hasBluetoothPermissions()) return

        val report = byteArrayOf(modifier, 0x00, keyCode, 0x00, 0x00, 0x00, 0x00, 0x00)
        proxy.sendReport(device, REPORT_ID_KEYBOARD.toInt(), report)
    }

    @SuppressLint("MissingPermission")
    private fun sendMouseReport(buttons: Int, dx: Int, dy: Int, wheel: Int) {
        val device = connectedDevice ?: return
        val proxy = hidDevice ?: return
        if (!hasBluetoothPermissions()) return

        val report = byteArrayOf(
            (buttons and 0x07).toByte(),
            dx.coerceIn(-127, 127).toByte(),
            dy.coerceIn(-127, 127).toByte(),
            wheel.coerceIn(-127, 127).toByte()
        )
        proxy.sendReport(device, REPORT_ID_MOUSE.toInt(), report)
    }

    private fun releaseAllInputs() {
        mainHandler.removeCallbacks(releaseTapClickRunnable)
        activeMouseButtons = 0
        if (connectedDevice != null) {
            sendConsumerReport(0)
            sendKeyboardReport(0x00)
            sendMouseReport(0, 0, 0, 0)
        }
    }

    private fun updateSeekModeLabel() {
        btnSeekModeToggle.setText(
            if (useJLForSeek) R.string.seek_mode_jl else R.string.seek_mode_arrows
        )
    }

    private fun showNotConnectedToast() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastHintToastTime > 1800L) {
            lastHintToastTime = now
            Toast.makeText(this, R.string.not_connected_hint, Toast.LENGTH_SHORT).show()
        }
    }

    private fun hasBluetoothPermissions(): Boolean {
        return requiredPermissions.all { permission ->
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun onConnectClicked() {
        val adapter = bluetoothAdapter ?: return
        if (!hasBluetoothPermissions()) {
            openPickerAfterSetup = true
            permissionLauncher.launch(requiredPermissions)
            return
        }
        if (!adapter.isEnabled) {
            openPickerAfterSetup = true
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        if (hidDevice == null) {
            initHidProxy()
        }
        showConnectDialog()
    }

    private fun onReconnectClicked() {
        val adapter = bluetoothAdapter ?: return
        if (!hasBluetoothPermissions()) {
            shouldAutoConnect = true
            permissionLauncher.launch(requiredPermissions)
            return
        }
        if (!adapter.isEnabled) {
            shouldAutoConnect = true
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }

        val savedDevice = getSavedDevice()
        if (savedDevice == null) {
            Toast.makeText(this, R.string.saved_device_not_found, Toast.LENGTH_SHORT).show()
            showConnectDialog()
            return
        }
        connectToDevice(savedDevice)
    }

    @SuppressLint("MissingPermission")
    private fun attemptAutoConnect() {
        if (connectedDevice != null) return
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled || !hasBluetoothPermissions()) return
        val savedDevice = getSavedDevice() ?: return
        connectToDevice(savedDevice)
    }

    @SuppressLint("MissingPermission")
    private fun saveLastDevice(device: BluetoothDevice) {
        val name = if (hasBluetoothPermissions()) device.name else null
        prefs.edit()
            .putString(KEY_LAST_DEVICE_MAC, device.address)
            .putString(KEY_LAST_DEVICE_NAME, name)
            .apply()
    }

    private fun getSavedDeviceAddress(): String? {
        return prefs.getString(KEY_LAST_DEVICE_MAC, null)
    }

    @SuppressLint("MissingPermission")
    private fun getSavedDevice(): BluetoothDevice? {
        val mac = getSavedDeviceAddress() ?: return null
        if (!hasBluetoothPermissions()) return null
        val adapter = bluetoothAdapter ?: return null
        return adapter.bondedDevices?.firstOrNull { it.address == mac }
            ?: runCatching { adapter.getRemoteDevice(mac) }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun ensureBluetoothAndProxy() {
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        initHidProxy()
        if (openPickerAfterSetup) {
            openPickerAfterSetup = false
            showConnectDialog()
        } else if (shouldAutoConnect && isAppRegistered) {
            shouldAutoConnect = false
            attemptAutoConnect()
        }
    }

    private fun initHidProxy() {
        if (hidDevice != null) return
        bluetoothAdapter?.getProfileProxy(this, profileServiceListener, BluetoothProfile.HID_DEVICE)
    }

    @SuppressLint("MissingPermission")
    private fun registerHidApp() {
        val device = hidDevice ?: return
        if (!hasBluetoothPermissions() || isAppRegistered) return

        val sdpSettings = BluetoothHidDeviceAppSdpSettings(
            "Kitap & Medya Kumanda",
            "Composite Book, Media and Trackpad HID Remote",
            "Android",
            BluetoothHidDevice.SUBCLASS1_COMBO,
            HID_REPORT_DESCRIPTOR
        )

        device.registerApp(
            sdpSettings,
            null,
            null,
            ContextCompat.getMainExecutor(this),
            hidCallback
        )
    }

    @SuppressLint("MissingPermission")
    private fun showConnectDialog() {
        val adapter = bluetoothAdapter ?: return
        if (!hasBluetoothPermissions()) return

        val pairedDevices = adapter.bondedDevices
            ?.sortedBy { it.name?.lowercase() ?: it.address }
            ?: emptyList()

        if (pairedDevices.isEmpty()) {
            AlertDialog.Builder(this, R.style.Theme_BluetoothHidRemote_Dialog)
                .setTitle(R.string.select_device_title)
                .setMessage(R.string.no_paired_devices)
                .setPositiveButton(R.string.open_bluetooth_settings) { _, _ ->
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }

        val items = pairedDevices.map { device ->
            val name = device.name ?: getString(R.string.unknown_device)
            val isCurrent = connectedDevice?.address == device.address
            if (isCurrent) "$name (${getString(R.string.connected_suffix)})" else name
        }.toTypedArray()

        val builder = AlertDialog.Builder(this, R.style.Theme_BluetoothHidRemote_Dialog)
            .setTitle(R.string.select_device_title)
            .setItems(items) { _, which ->
                connectToDevice(pairedDevices[which])
            }
            .setNeutralButton(R.string.open_bluetooth_settings) { _, _ ->
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            }

        val activeDevice = connectedDevice
        if (activeDevice != null) {
            builder.setNegativeButton(R.string.disconnect) { _, _ ->
                hidDevice?.disconnect(activeDevice)
            }
        } else {
            builder.setNegativeButton(android.R.string.cancel, null)
        }

        builder.show()
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        if (!hasBluetoothPermissions()) return
        val proxy = hidDevice
        if (proxy == null || !isAppRegistered) {
            pendingDevice = device
            isConnectingState = true
            initHidProxy()
            updateConnectionUi()
            return
        }

        val current = connectedDevice
        if (current != null && current.address != device.address) {
            proxy.disconnect(current)
        }
        isConnectingState = true
        updateConnectionUi()
        val initiated = proxy.connect(device)
        if (!initiated) {
            isConnectingState = false
            updateConnectionUi()
            Toast.makeText(this, R.string.reconnect_failed, Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("MissingPermission")
    private fun updateConnectionUi() {
        val device = connectedDevice
        val savedMac = getSavedDeviceAddress()
        val savedName = prefs.getString(KEY_LAST_DEVICE_NAME, null)

        val dotColorRes = when {
            device != null -> R.color.status_connected
            isConnectingState -> R.color.status_connecting
            else -> R.color.status_disconnected
        }
        ViewCompat.setBackgroundTintList(
            viewStatusDot,
            ColorStateList.valueOf(ContextCompat.getColor(this, dotColorRes))
        )

        tvDeviceStatus.text = when {
            isConnectingState -> getString(R.string.connecting)
            device != null -> {
                val name = if (hasBluetoothPermissions()) device.name else null
                getString(R.string.status_connected_device, name ?: getString(R.string.connected_suffix))
            }
            !savedName.isNullOrBlank() -> getString(R.string.status_saved_device, savedName)
            !savedMac.isNullOrBlank() -> getString(R.string.status_saved_device, savedMac)
            else -> getString(R.string.status_not_connected)
        }

        connectButton.text = if (device != null) {
            getString(R.string.devices_button)
        } else {
            getString(R.string.connect)
        }

        if (device == null && savedMac != null && bluetoothAdapter != null) {
            reconnectButton.visibility = View.VISIBLE
            reconnectButton.isEnabled = !isConnectingState
            reconnectButton.text = if (isConnectingState) {
                getString(R.string.connecting)
            } else {
                getString(R.string.reconnect)
            }
        } else {
            reconnectButton.visibility = View.GONE
        }
    }

    companion object {
        private const val PREFS_NAME = "bluetooth_hid_remote_prefs"
        private const val KEY_LAST_DEVICE_MAC = "last_device_mac"
        private const val KEY_LAST_DEVICE_NAME = "last_device_name"
        private const val KEY_LAST_TAB = "last_selected_tab"
        private const val KEY_USE_JL_SEEK = "use_jl_seek"

        private const val TAP_TIMEOUT_MS = 220L

        // HID Report IDs
        private const val REPORT_ID_CONSUMER: Byte = 0x01
        private const val REPORT_ID_KEYBOARD: Byte = 0x02
        private const val REPORT_ID_MOUSE: Byte = 0x03

        private const val CONSUMER_REPORT_SIZE = 2
        private const val KEYBOARD_REPORT_SIZE = 8
        private const val MOUSE_REPORT_SIZE = 4

        // Report ID 1: Consumer Control bitmasks (16-bit report)
        private const val CONSUMER_VOL_UP = 1 shl 0          // 0x00E9
        private const val CONSUMER_VOL_DOWN = 1 shl 1        // 0x00EA
        private const val CONSUMER_MUTE = 1 shl 2            // 0x00E2
        private const val CONSUMER_PLAY_PAUSE = 1 shl 3      // 0x00CD
        private const val CONSUMER_SCAN_NEXT = 1 shl 4       // 0x00B5
        private const val CONSUMER_SCAN_PREV = 1 shl 5       // 0x00B6
        private const val CONSUMER_FAST_FORWARD = 1 shl 6    // 0x00B3
        private const val CONSUMER_REWIND = 1 shl 7          // 0x00B4
        private const val CONSUMER_BRIGHTNESS_UP = 1 shl 8   // 0x006F
        private const val CONSUMER_BRIGHTNESS_DOWN = 1 shl 9 // 0x0070
        private const val CONSUMER_AC_HOME = 1 shl 10        // 0x0223
        private const val CONSUMER_AC_BACK = 1 shl 11        // 0x0224
        private const val CONSUMER_POWER = 1 shl 12          // 0x0030

        // Report ID 2: Keyboard HID Usage IDs
        private const val HID_KEY_J: Byte = 0x0D
        private const val HID_KEY_L: Byte = 0x0F
        private const val HID_KEY_RIGHT_ARROW: Byte = 0x4F
        private const val HID_KEY_LEFT_ARROW: Byte = 0x50

        // Report ID 3: Mouse button bitmasks
        private const val MOUSE_BTN_LEFT = 1 shl 0
        private const val MOUSE_BTN_RIGHT = 1 shl 1

        // Composite HID Report Descriptor:
        // - Report ID 1: Consumer Control (Usage Page 0x0C)
        // - Report ID 2: Keyboard (Usage Page 0x01 / 0x07)
        // - Report ID 3: Mouse / Trackpad with Scroll Wheel (Usage Page 0x01 / 0x02)
        private val HID_REPORT_DESCRIPTOR = byteArrayOf(
            // =====================================================
            // Report ID 1: Consumer Control (2 bytes = 13 bits + 3 padding)
            // =====================================================
            0x05.toByte(), 0x0C.toByte(),                   // Usage Page (Consumer - 0x0C)
            0x09.toByte(), 0x01.toByte(),                   // Usage (Consumer Control)
            0xA1.toByte(), 0x01.toByte(),                   // Collection (Application)
            0x85.toByte(), REPORT_ID_CONSUMER,              //   Report ID (1)
            0x15.toByte(), 0x00.toByte(),                   //   Logical Minimum (0)
            0x25.toByte(), 0x01.toByte(),                   //   Logical Maximum (1)
            0x75.toByte(), 0x01.toByte(),                   //   Report Size (1)
            0x95.toByte(), 0x0D.toByte(),                   //   Report Count (13)
            0x09.toByte(), 0xE9.toByte(),                   //   Usage (Volume Increment - 0xE9)
            0x09.toByte(), 0xEA.toByte(),                   //   Usage (Volume Decrement - 0xEA)
            0x09.toByte(), 0xE2.toByte(),                   //   Usage (Mute - 0xE2)
            0x09.toByte(), 0xCD.toByte(),                   //   Usage (Play/Pause - 0xCD)
            0x09.toByte(), 0xB5.toByte(),                   //   Usage (Scan Next Track - 0xB5)
            0x09.toByte(), 0xB6.toByte(),                   //   Usage (Scan Previous Track - 0xB6)
            0x09.toByte(), 0xB3.toByte(),                   //   Usage (Fast Forward - 0xB3)
            0x09.toByte(), 0xB4.toByte(),                   //   Usage (Rewind - 0xB4)
            0x09.toByte(), 0x6F.toByte(),                   //   Usage (Brightness Increment - 0x6F)
            0x09.toByte(), 0x70.toByte(),                   //   Usage (Brightness Decrement - 0x70)
            0x0A.toByte(), 0x23.toByte(), 0x02.toByte(),    //   Usage (AC Home - 0x0223)
            0x0A.toByte(), 0x24.toByte(), 0x02.toByte(),    //   Usage (AC Back - 0x0224)
            0x09.toByte(), 0x30.toByte(),                   //   Usage (Power - 0x30)
            0x81.toByte(), 0x02.toByte(),                   //   Input (Data, Variable, Absolute)
            0x75.toByte(), 0x03.toByte(),                   //   Report Size (3)
            0x95.toByte(), 0x01.toByte(),                   //   Report Count (1)
            0x81.toByte(), 0x03.toByte(),                   //   Input (Constant, Variable, Absolute)
            0xC0.toByte(),                                  // End Collection

            // =====================================================
            // Report ID 2: Standard Keyboard (8 bytes)
            // =====================================================
            0x05.toByte(), 0x01.toByte(),                   // Usage Page (Generic Desktop - 0x01)
            0x09.toByte(), 0x06.toByte(),                   // Usage (Keyboard)
            0xA1.toByte(), 0x01.toByte(),                   // Collection (Application)
            0x85.toByte(), REPORT_ID_KEYBOARD,              //   Report ID (2)
            0x05.toByte(), 0x07.toByte(),                   //   Usage Page (Keyboard/Keypad - 0x07)
            0x19.toByte(), 0xE0.toByte(),                   //   Usage Minimum (Left Control)
            0x29.toByte(), 0xE7.toByte(),                   //   Usage Maximum (Right GUI)
            0x15.toByte(), 0x00.toByte(),                   //   Logical Minimum (0)
            0x25.toByte(), 0x01.toByte(),                   //   Logical Maximum (1)
            0x75.toByte(), 0x01.toByte(),                   //   Report Size (1)
            0x95.toByte(), 0x08.toByte(),                   //   Report Count (8)
            0x81.toByte(), 0x02.toByte(),                   //   Input (Data, Variable, Absolute) - Modifiers
            0x75.toByte(), 0x08.toByte(),                   //   Report Size (8)
            0x95.toByte(), 0x01.toByte(),                   //   Report Count (1)
            0x81.toByte(), 0x01.toByte(),                   //   Input (Constant) - Reserved
            0x75.toByte(), 0x08.toByte(),                   //   Report Size (8)
            0x95.toByte(), 0x06.toByte(),                   //   Report Count (6)
            0x15.toByte(), 0x00.toByte(),                   //   Logical Minimum (0)
            0x25.toByte(), 0x65.toByte(),                   //   Logical Maximum (101)
            0x05.toByte(), 0x07.toByte(),                   //   Usage Page (Keyboard/Keypad - 0x07)
            0x19.toByte(), 0x00.toByte(),                   //   Usage Minimum (0)
            0x29.toByte(), 0x65.toByte(),                   //   Usage Maximum (101)
            0x81.toByte(), 0x00.toByte(),                   //   Input (Data, Array) - 6 Key Rollover
            0xC0.toByte(),                                  // End Collection

            // =====================================================
            // Report ID 3: Mouse / Trackpad (4 bytes: buttons, dx, dy, wheel)
            // =====================================================
            0x05.toByte(), 0x01.toByte(),                   // Usage Page (Generic Desktop - 0x01)
            0x09.toByte(), 0x02.toByte(),                   // Usage (Mouse)
            0xA1.toByte(), 0x01.toByte(),                   // Collection (Application)
            0x85.toByte(), REPORT_ID_MOUSE,                 //   Report ID (3)
            0x09.toByte(), 0x01.toByte(),                   //   Usage (Pointer)
            0xA1.toByte(), 0x00.toByte(),                   //   Collection (Physical)
            0x05.toByte(), 0x09.toByte(),                   //     Usage Page (Buttons - 0x09)
            0x19.toByte(), 0x01.toByte(),                   //     Usage Minimum (Button 1 - Left)
            0x29.toByte(), 0x03.toByte(),                   //     Usage Maximum (Button 3 - Middle)
            0x15.toByte(), 0x00.toByte(),                   //     Logical Minimum (0)
            0x25.toByte(), 0x01.toByte(),                   //     Logical Maximum (1)
            0x75.toByte(), 0x01.toByte(),                   //     Report Size (1)
            0x95.toByte(), 0x03.toByte(),                   //     Report Count (3)
            0x81.toByte(), 0x02.toByte(),                   //     Input (Data, Variable, Absolute)
            0x75.toByte(), 0x05.toByte(),                   //     Report Size (5)
            0x95.toByte(), 0x01.toByte(),                   //     Report Count (1)
            0x81.toByte(), 0x03.toByte(),                   //     Input (Constant, Variable, Absolute)
            0x05.toByte(), 0x01.toByte(),                   //     Usage Page (Generic Desktop - 0x01)
            0x09.toByte(), 0x30.toByte(),                   //     Usage (X)
            0x09.toByte(), 0x31.toByte(),                   //     Usage (Y)
            0x09.toByte(), 0x38.toByte(),                   //     Usage (Wheel)
            0x15.toByte(), 0x81.toByte(),                   //     Logical Minimum (-127)
            0x25.toByte(), 0x7F.toByte(),                   //     Logical Maximum (127)
            0x75.toByte(), 0x08.toByte(),                   //     Report Size (8)
            0x95.toByte(), 0x03.toByte(),                   //     Report Count (3)
            0x81.toByte(), 0x06.toByte(),                   //     Input (Data, Variable, Relative)
            0xC0.toByte(),                                  //   End Collection (Physical)
            0xC0.toByte()                                   // End Collection (Application)
        )
    }
}
