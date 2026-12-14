package com.meetdeck.controller

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.Executor
import kotlin.math.hypot

// --- Google Meet Dark Color Palette ---
private object MeetColors {
    val BG = Color.parseColor("#131314")
    val SURFACE = Color.parseColor("#202124")
    val SURFACE_ELEVATED = Color.parseColor("#28292C")
    val PILL = Color.parseColor("#3C4043")
    val BORDER = Color.parseColor("#35373B")
    val TEXT_PRIMARY = Color.parseColor("#E8EAED")
    val TEXT_SECONDARY = Color.parseColor("#9AA0A6")
    val TEXT_MUTED = Color.parseColor("#6E7379")
    val RED = Color.parseColor("#EA4335")
    val BLUE = Color.parseColor("#8AB4F8")
    val BLUE_DARK = Color.parseColor("#062E6F")
    val AMBER = Color.parseColor("#FDD663")
    val AMBER_DARK = Color.parseColor("#3E2E00")
    val GREEN = Color.parseColor("#81C995")
    val GREEN_SURFACE = Color.parseColor("#1B3024")
    val RIPPLE = Color.parseColor("#33FFFFFF")
}

private const val MOD_CTRL = 0x01
private const val MOD_SHIFT = 0x02
private const val MOD_ALT = 0x04

class MainActivity : AppCompatActivity() {

    private lateinit var hidManager: MeetDeckHidManager
    private lateinit var rootContainer: FrameLayout

    private var statusMessage = "Starting Bluetooth HID..."
    private var connectedHostName: String? = null
    private var isConnected = false
    private val logs = ArrayDeque<String>()
    private var pendingBluetoothAction: (() -> Unit)? = null

    // Google Meet visual toggle states
    private var micMuted = false
    private var camOff = false
    private var handRaised = false
    private var chatOpen = false
    private var captionsOn = false

    // Live UI references updated on state changes
    private var statusDotView: View? = null
    private var statusPillBg: GradientDrawable? = null
    private var statusPillText: TextView? = null
    private var statusBtIcon: MeetIconView? = null
    private var touchpadTitleView: TextView? = null
    private var touchpadHintView: TextView? = null
    private var liveEditText: EditText? = null
    private var liveKeyboardIcon: MeetIconView? = null
    private var micControl: MeetCircleButton? = null
    private var camControl: MeetCircleButton? = null
    private var handControl: MeetCircleButton? = null
    private var chatControl: MeetCircleButton? = null
    private var ccControl: MeetCircleButton? = null

    // Live typing diff state (leading space sentinel allows unlimited Backspace)
    private var lastLiveText = " "
    private var isUpdatingLiveInput = false

    // Active connection sheet updater
    private var activeConnectionDialog: Dialog? = null
    private var refreshConnectionSheetUi: (() -> Unit)? = null

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            appendLog("Bluetooth permissions granted.")
            val action = pendingBluetoothAction
            pendingBluetoothAction = null
            if (action != null) ensureBluetoothEnabledAndRun(action)
        } else {
            pendingBluetoothAction = null
            statusMessage = "Nearby Devices permission required"
            appendLog("Permission denied. Allow Nearby Devices in App Info.")
            updateStatusViews()
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val action = pendingBluetoothAction
            pendingBluetoothAction = null
            action?.invoke()
        } else {
            pendingBluetoothAction = null
            statusMessage = "Bluetooth is turned off"
            updateStatusViews()
        }
    }

    private val discoverableLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_CANCELED) {
            appendLog("Phone discoverable for ${result.resultCode}s.")
            refreshConnectionSheetUi?.invoke()
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(MeetColors.BG)
        }
        setContentView(rootContainer)

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(
                dp(14) + bars.left,
                dp(10) + bars.top,
                dp(14) + bars.right,
                dp(10) + bars.bottom
            )
            insets
        }

        hidManager = MeetDeckHidManager(this) { status, hostName, connected, logEntry ->
            statusMessage = status
            connectedHostName = hostName
            isConnected = connected
            if (connected) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            appendLog(logEntry)
            updateStatusViews()
            refreshConnectionSheetUi?.invoke()
        }

        renderMainLayout()
        ensureBluetoothAndRun { hidManager.initialize() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        renderMainLayout()
    }

    override fun onResume() {
        super.onResume()
        if (::hidManager.isInitialized) {
            hidManager.syncConnectedHost()
            updateStatusViews()
            refreshConnectionSheetUi?.invoke()
        }
    }

    override fun onDestroy() {
        activeConnectionDialog?.dismiss()
        hidManager.release()
        super.onDestroy()
    }

    private fun renderMainLayout() {
        rootContainer.removeAllViews()
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        page.addView(buildTopBar())

        if (isLandscape) {
            val split = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            leftCol.addView(
                buildLandscapeMeetGrid(),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
            leftCol.addView(buildQuickKeysRow(), linearMatchWrap(topDp = 8))
            leftCol.addView(buildLiveTypingBar(), linearMatchWrap(topDp = 8))

            split.addView(
                leftCol,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.46f).apply {
                    rightMargin = dp(12)
                }
            )
            split.addView(
                buildTouchpadCard(),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.54f)
            )
            page.addView(
                split,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    topMargin = dp(10)
                }
            )
        } else {
            page.addView(
                buildTouchpadCard(),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    topMargin = dp(10)
                }
            )
            page.addView(buildQuickKeysRow(), linearMatchWrap(topDp = 10))
            page.addView(buildLiveTypingBar(), linearMatchWrap(topDp = 8))
            page.addView(buildPortraitMeetDock(), linearMatchWrap(topDp = 10))
        }

        rootContainer.addView(page)
        updateStatusViews()
        updateMeetToggleViews()
    }

    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val title = TextView(this).apply {
            text = "MeetDeck"
            setTextColor(MeetColors.TEXT_PRIMARY)
            textSize = 19f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = -0.02f
        }
        bar.addView(
            title,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        val pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(100).toFloat()
            setColor(MeetColors.SURFACE_ELEVATED)
            setStroke(dp(1), MeetColors.BORDER)
        }
        statusPillBg = pillBg

        val statusPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = RippleDrawable(ColorStateList.valueOf(MeetColors.RIPPLE), pillBg, null)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                tapHaptic(it)
                ensureBluetoothAndRun {
                    hidManager.ensureRegistered()
                    hidManager.syncConnectedHost()
                }
                showConnectionSheet()
            }
        }

        val dot = View(this).apply {
            background = circleDrawable(MeetColors.AMBER)
        }
        statusDotView = dot
        statusPill.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)))

        val pillText = TextView(this).apply {
            text = "Connect PC"
            setTextColor(MeetColors.TEXT_PRIMARY)
            textSize = 13f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(150)
        }
        statusPillText = pillText
        statusPill.addView(
            pillText,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(7)
                rightMargin = dp(6)
            }
        )

        val btIcon = MeetIconView(this, IconType.BLUETOOTH, MeetColors.TEXT_SECONDARY)
        statusBtIcon = btIcon
        statusPill.addView(btIcon, LinearLayout.LayoutParams(dp(16), dp(16)))

        bar.addView(
            statusPill,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(8)
            }
        )

        val moreBtn = FrameLayout(this).apply {
            background = rippleRounded(MeetColors.SURFACE_ELEVATED, 100, MeetColors.BORDER)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                tapHaptic(it)
                showMoreShortcutsSheet()
            }
            addView(
                MeetIconView(this@MainActivity, IconType.MORE, MeetColors.TEXT_PRIMARY),
                FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER)
            )
        }
        bar.addView(moreBtn, LinearLayout.LayoutParams(dp(36), dp(36)))

        return bar
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildTouchpadCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedDrawable(MeetColors.SURFACE, 24, MeetColors.BORDER)
            clipToOutline = true
        }

        val upperRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        // Main Touchpad area
        val padBox = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }

        val centerHintCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val padTitle = TextView(this).apply {
            text = "Tap Connect PC above"
            setTextColor(MeetColors.TEXT_MUTED)
            textSize = 14f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        touchpadTitleView = padTitle

        val padHint = TextView(this).apply {
            text = "Tap to click • 2 fingers to scroll or right-click"
            setTextColor(Color.parseColor("#4D9AA0A6"))
            textSize = 11f
            gravity = Gravity.CENTER
        }
        touchpadHintView = padHint

        centerHintCol.addView(padTitle)
        centerHintCol.addView(padHint, linearMatchWrap(topDp = 4))
        padBox.addView(
            centerHintCol,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        // Multi-touch precision gesture handler
        var downTime = 0L
        var maxPointers = 1
        var totalMove = 0f
        var lastX = 0f
        var lastY = 0f
        var accX = 0f
        var accY = 0f
        var scrollAcc = 0f

        padBox.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    downTime = System.currentTimeMillis()
                    maxPointers = 1
                    totalMove = 0f
                    accX = 0f
                    accY = 0f
                    scrollAcc = 0f
                    lastX = event.x
                    lastY = event.y
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount > maxPointers) maxPointers = event.pointerCount
                    if (event.pointerCount >= 2) {
                        lastX = (event.getX(0) + event.getX(1)) * 0.5f
                        lastY = (event.getY(0) + event.getY(1)) * 0.5f
                        scrollAcc = 0f
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount == 1 && maxPointers == 1) {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        lastX = event.x
                        lastY = event.y
                        val dist = hypot(dx, dy)
                        totalMove += dist
                        if (isConnected && dist > 0f) {
                            val gain = when {
                                dist > 20f -> 2.3f
                                dist > 7f -> 1.6f
                                else -> 1.15f
                            }
                            accX += dx * gain
                            accY += dy * gain
                            val sx = accX.toInt()
                            val sy = accY.toInt()
                            if (sx != 0 || sy != 0) {
                                accX -= sx
                                accY -= sy
                                hidManager.sendMouseMove(sx, sy)
                            }
                        }
                    } else if (event.pointerCount >= 2) {
                        val avgX = (event.getX(0) + event.getX(1)) * 0.5f
                        val avgY = (event.getY(0) + event.getY(1)) * 0.5f
                        val dx = avgX - lastX
                        val dy = avgY - lastY
                        lastX = avgX
                        lastY = avgY
                        totalMove += hypot(dx, dy)
                        if (isConnected) {
                            scrollAcc += dy
                            val steps = (scrollAcc / dp(14).toFloat()).toInt()
                            if (steps != 0) {
                                scrollAcc -= steps * dp(14).toFloat()
                                hidManager.sendScroll(-steps)
                            }
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (event.pointerCount == 2) {
                        val remaining = if (event.actionIndex == 0) 1 else 0
                        lastX = event.getX(remaining)
                        lastY = event.getY(remaining)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    val elapsed = System.currentTimeMillis() - downTime
                    if (totalMove < dp(10).toFloat() && elapsed < 260L) {
                        requireConnected(v) {
                            hidManager.sendMouseClick(left = maxPointers < 2)
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            true
        }

        // Right-edge 1-finger scroll track
        val scrollStrip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#8828292C"))
        }
        repeat(5) {
            val grip = View(this).apply {
                background = roundedDrawable(Color.parseColor("#669AA0A6"), 4, null)
            }
            scrollStrip.addView(
                grip,
                LinearLayout.LayoutParams(dp(12), dp(2)).apply {
                    topMargin = dp(3)
                    bottomMargin = dp(3)
                }
            )
        }

        var stripLastY = 0f
        var stripScrollAcc = 0f
        scrollStrip.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    stripLastY = event.y
                    stripScrollAcc = 0f
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.y - stripLastY
                    stripLastY = event.y
                    if (isConnected) {
                        stripScrollAcc += dy
                        val steps = (stripScrollAcc / dp(12).toFloat()).toInt()
                        if (steps != 0) {
                            stripScrollAcc -= steps * dp(12).toFloat()
                            hidManager.sendScroll(-steps)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            true
        }

        upperRow.addView(
            padBox,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        )
        upperRow.addView(
            scrollStrip,
            LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.MATCH_PARENT)
        )

        card.addView(
            upperRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // Hairline divider above click paddles
        card.addView(
            View(this).apply { setBackgroundColor(MeetColors.BORDER) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        )

        // Left / Right click paddles
        val clickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val leftClick = buildPaddleButton("Left Click") { v ->
            requireConnected(v) { hidManager.sendMouseClick(left = true) }
        }
        val rightClick = buildPaddleButton("Right Click") { v ->
            requireConnected(v) { hidManager.sendMouseClick(left = false) }
        }

        clickRow.addView(leftClick, LinearLayout.LayoutParams(0, dp(46), 1f))
        clickRow.addView(
            View(this).apply { setBackgroundColor(MeetColors.BORDER) },
            LinearLayout.LayoutParams(dp(1), dp(46))
        )
        clickRow.addView(rightClick, LinearLayout.LayoutParams(0, dp(46), 1f))
        card.addView(clickRow, linearMatchWrap())

        return card
    }

    private fun buildPaddleButton(label: String, onClick: (View) -> Unit): View {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(MeetColors.TEXT_SECONDARY)
            textSize = 13f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            background = RippleDrawable(
                ColorStateList.valueOf(MeetColors.RIPPLE),
                null,
                GradientDrawable().apply { setColor(Color.WHITE) }
            )
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)
        }
    }

    private fun buildQuickKeysRow(): View {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        row.addView(buildTextKeyChip("Esc") { v -> requireConnected(v) { hidManager.enqueueKey(0, 0x29) } })
        row.addView(buildTextKeyChip("Tab") { v -> requireConnected(v) { hidManager.enqueueKey(0, 0x2B) } })
        row.addView(buildIconKeyChip(IconType.ARROW_LEFT) { v -> requireConnected(v) { hidManager.enqueueKey(0, 0x50) } })
        row.addView(buildIconKeyChip(IconType.ARROW_UP) { v -> requireConnected(v) { hidManager.enqueueKey(0, 0x52) } })
        row.addView(buildIconKeyChip(IconType.ARROW_DOWN) { v -> requireConnected(v) { hidManager.enqueueKey(0, 0x51) } })
        row.addView(buildIconKeyChip(IconType.ARROW_RIGHT) { v -> requireConnected(v) { hidManager.enqueueKey(0, 0x4F) } })
        row.addView(buildTextKeyChip("Enter") { v -> requireConnected(v) { hidManager.enqueueKey(0, 0x28) } })

        scroll.addView(row)
        return scroll
    }

    private fun buildTextKeyChip(label: String, onClick: (View) -> Unit): View {
        return TextView(this).apply {
            text = label
            setTextColor(MeetColors.TEXT_PRIMARY)
            textSize = 12f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            background = rippleRounded(MeetColors.SURFACE_ELEVATED, 10, MeetColors.BORDER)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(6)
            }
        }
    }

    private fun buildIconKeyChip(icon: IconType, onClick: (View) -> Unit): View {
        return FrameLayout(this).apply {
            background = rippleRounded(MeetColors.SURFACE_ELEVATED, 10, MeetColors.BORDER)
            setPadding(dp(11), dp(7), dp(11), dp(7))
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)
            addView(
                MeetIconView(this@MainActivity, icon, MeetColors.TEXT_PRIMARY),
                FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(6)
            }
        }
    }

    private fun buildLiveTypingBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedDrawable(MeetColors.SURFACE_ELEVATED, 100, MeetColors.BORDER)
            setPadding(dp(14), dp(4), dp(6), dp(4))
        }

        val kbIcon = MeetIconView(this, IconType.KEYBOARD, MeetColors.TEXT_SECONDARY)
        liveKeyboardIcon = kbIcon
        bar.addView(
            kbIcon,
            LinearLayout.LayoutParams(dp(19), dp(19)).apply { rightMargin = dp(10) }
        )

        lastLiveText = " "
        val edit = EditText(this).apply {
            hint = "Type live to laptop..."
            setTextColor(MeetColors.TEXT_PRIMARY)
            setHintTextColor(MeetColors.TEXT_SECONDARY)
            textSize = 14f
            background = null
            maxLines = 1
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(0, dp(8), 0, dp(8))
            setText(" ")
            setSelection(1)

            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (isUpdatingLiveInput) return
                    val current = s?.toString() ?: ""
                    if (current == lastLiveText) return

                    if (!isConnected) {
                        isUpdatingLiveInput = true
                        setText(" ")
                        setSelection(1)
                        lastLiveText = " "
                        isUpdatingLiveInput = false
                        showConnectionSheet()
                        return
                    }

                    var common = 0
                    val minLen = minOf(lastLiveText.length, current.length)
                    while (common < minLen && lastLiveText[common] == current[common]) {
                        common++
                    }
                    val deleteCount = lastLiveText.length - common
                    val inserted = current.substring(common)

                    repeat(deleteCount) { hidManager.enqueueKey(0, 0x2A) }
                    for (ch in inserted) {
                        hidManager.enqueueChar(ch)
                    }

                    isUpdatingLiveInput = true
                    when {
                        inserted.contains('\n') || current.isEmpty() -> {
                            setText(" ")
                            setSelection(1)
                            lastLiveText = " "
                        }
                        !current.startsWith(" ") -> {
                            val fixed = " " + current.takeLast(20)
                            setText(fixed)
                            setSelection(fixed.length)
                            lastLiveText = fixed
                        }
                        current.length > 32 -> {
                            val trimmed = " " + current.takeLast(18)
                            setText(trimmed)
                            setSelection(trimmed.length)
                            lastLiveText = trimmed
                        }
                        else -> {
                            lastLiveText = current
                            if (selectionStart != current.length) {
                                setSelection(current.length)
                            }
                        }
                    }
                    isUpdatingLiveInput = false
                }
            })

            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND ||
                    actionId == EditorInfo.IME_ACTION_DONE ||
                    actionId == EditorInfo.IME_NULL
                ) {
                    requireConnected(v) {
                        hidManager.enqueueKey(0, 0x28)
                        resetLiveInput()
                    }
                    true
                } else {
                    false
                }
            }

            setOnKeyListener { v, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DEL && text.length <= 1) {
                    requireConnected(v) { hidManager.enqueueKey(0, 0x2A) }
                    true
                } else {
                    false
                }
            }
        }
        liveEditText = edit

        bar.addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val backspaceBtn = FrameLayout(this).apply {
            background = rippleCircle(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                requireConnected(v) { hidManager.enqueueKey(0, 0x2A) }
            }
            addView(
                MeetIconView(this@MainActivity, IconType.BACKSPACE, MeetColors.TEXT_SECONDARY),
                FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
            )
        }
        bar.addView(backspaceBtn, LinearLayout.LayoutParams(dp(34), dp(34)))

        val enterBtn = FrameLayout(this).apply {
            background = rippleCircle(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                requireConnected(v) {
                    hidManager.enqueueKey(0, 0x28)
                    resetLiveInput()
                }
            }
            addView(
                MeetIconView(this@MainActivity, IconType.ENTER, MeetColors.BLUE),
                FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
            )
        }
        bar.addView(enterBtn, LinearLayout.LayoutParams(dp(34), dp(34)))

        return bar
    }

    private fun resetLiveInput() {
        val edit = liveEditText ?: return
        isUpdatingLiveInput = true
        edit.setText(" ")
        edit.setSelection(1)
        lastLiveText = " "
        isUpdatingLiveInput = false
    }

    private fun buildPortraitMeetDock(): View {
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedDrawable(MeetColors.SURFACE, 28, MeetColors.BORDER)
            setPadding(dp(8), dp(10), dp(8), dp(10))
        }

        val controls = createMeetControlButtons(buttonSizeDp = 46)
        controls.forEach { btn ->
            dock.addView(btn.root, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        return dock
    }

    private fun buildLandscapeMeetGrid(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundedDrawable(MeetColors.SURFACE, 22, MeetColors.BORDER)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

        val controls = createMeetControlButtons(buttonSizeDp = 50)
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        controls.take(3).forEach { btn ->
            row1.addView(btn.root, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        controls.drop(3).forEach { btn ->
            row2.addView(btn.root, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        card.addView(row1, linearMatchWrap())
        card.addView(row2, linearMatchWrap(topDp = 10))
        return card
    }

    private fun createMeetControlButtons(buttonSizeDp: Int): List<MeetCircleButton> {
        val mic = MeetCircleButton(this, IconType.MIC, "Mic", buttonSizeDp) { v ->
            requireConnected(v) {
                micMuted = !micMuted
                updateMeetToggleViews()
                hidManager.enqueueShortcut(MOD_CTRL, 0x07) // Ctrl+D
            }
        }
        val cam = MeetCircleButton(this, IconType.CAM, "Cam", buttonSizeDp) { v ->
            requireConnected(v) {
                camOff = !camOff
                updateMeetToggleViews()
                hidManager.enqueueShortcut(MOD_CTRL, 0x08) // Ctrl+E
            }
        }
        val hand = MeetCircleButton(this, IconType.HAND, "Hand", buttonSizeDp) { v ->
            requireConnected(v) {
                handRaised = !handRaised
                updateMeetToggleViews()
                hidManager.enqueueShortcut(MOD_CTRL or MOD_ALT, 0x0B) // Ctrl+Alt+H
            }
        }
        val chat = MeetCircleButton(this, IconType.CHAT, "Chat", buttonSizeDp) { v ->
            requireConnected(v) {
                chatOpen = !chatOpen
                updateMeetToggleViews()
                hidManager.enqueueShortcut(MOD_CTRL or MOD_ALT, 0x06) // Ctrl+Alt+C
            }
        }
        val cc = MeetCircleButton(this, IconType.CAPTIONS, "CC", buttonSizeDp) { v ->
            requireConnected(v) {
                captionsOn = !captionsOn
                updateMeetToggleViews()
                hidManager.enqueueShortcut(0, 0x06) // C
            }
        }
        val more = MeetCircleButton(this, IconType.MORE, "More", buttonSizeDp) { v ->
            tapHaptic(v)
            showMoreShortcutsSheet()
        }

        micControl = mic
        camControl = cam
        handControl = hand
        chatControl = chat
        ccControl = cc

        return listOf(mic, cam, hand, chat, cc, more)
    }

    private fun updateMeetToggleViews() {
        micControl?.applyState(
            active = micMuted,
            icon = if (micMuted) IconType.MIC_OFF else IconType.MIC,
            activeBg = MeetColors.RED,
            activeTint = Color.WHITE
        )
        camControl?.applyState(
            active = camOff,
            icon = if (camOff) IconType.CAM_OFF else IconType.CAM,
            activeBg = MeetColors.RED,
            activeTint = Color.WHITE
        )
        handControl?.applyState(
            active = handRaised,
            icon = IconType.HAND,
            activeBg = MeetColors.AMBER,
            activeTint = MeetColors.AMBER_DARK
        )
        chatControl?.applyState(
            active = chatOpen,
            icon = IconType.CHAT,
            activeBg = MeetColors.BLUE,
            activeTint = MeetColors.BLUE_DARK
        )
        ccControl?.applyState(
            active = captionsOn,
            icon = IconType.CAPTIONS,
            activeBg = MeetColors.BLUE,
            activeTint = MeetColors.BLUE_DARK
        )
    }

    private fun updateStatusViews() {
        statusDotView?.background = circleDrawable(if (isConnected) MeetColors.GREEN else MeetColors.AMBER)
        statusPillBg?.apply {
            setColor(if (isConnected) MeetColors.GREEN_SURFACE else MeetColors.SURFACE_ELEVATED)
            setStroke(dp(1), if (isConnected) Color.parseColor("#6681C995") else MeetColors.BORDER)
        }
        statusPillText?.apply {
            text = if (isConnected) (connectedHostName ?: "Connected") else "Connect PC"
            setTextColor(if (isConnected) MeetColors.GREEN else MeetColors.TEXT_PRIMARY)
        }
        statusBtIcon?.setTint(if (isConnected) MeetColors.GREEN else MeetColors.TEXT_SECONDARY)

        touchpadTitleView?.text = if (isConnected) "Touchpad" else "Tap Connect PC above"
        touchpadHintView?.visibility = if (isConnected) View.VISIBLE else View.GONE

        liveKeyboardIcon?.setTint(if (isConnected) MeetColors.BLUE else MeetColors.TEXT_SECONDARY)
        liveEditText?.hint = if (isConnected) "Type live to laptop..." else "Connect PC to type live"
    }

    // --- Bottom Sheet: Bluetooth Connection ---
    @SuppressLint("MissingPermission")
    private fun showConnectionSheet() {
        activeConnectionDialog?.dismiss()
        val dialog = createBottomSheetDialog()
        val sheet = buildSheetShell()

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleText = TextView(this).apply {
            text = "Bluetooth Connection"
            setTextColor(MeetColors.TEXT_PRIMARY)
            textSize = 18f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val subText = TextView(this).apply {
            text = statusMessage
            textSize = 12f
        }
        titleCol.addView(titleText)
        titleCol.addView(subText, linearMatchWrap(topDp = 2))

        val refreshBtn = FrameLayout(this).apply {
            background = rippleCircle(MeetColors.SURFACE_ELEVATED)
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                tapHaptic(v)
                ensureBluetoothAndRun {
                    hidManager.ensureRegistered()
                    hidManager.syncConnectedHost()
                    refreshConnectionSheetUi?.invoke()
                }
            }
            addView(
                MeetIconView(this@MainActivity, IconType.REFRESH, MeetColors.BLUE),
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            )
        }

        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(refreshBtn, LinearLayout.LayoutParams(dp(38), dp(38)))
        sheet.addView(headerRow, linearMatchWrap(topDp = 4))

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pairBtn = TextView(this).apply {
            text = "Pair New PC"
            gravity = Gravity.CENTER
            setTextColor(MeetColors.BLUE_DARK)
            textSize = 14f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            background = rippleRounded(MeetColors.BLUE, 14, null)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                tapHaptic(v)
                ensureBluetoothAndRun { requestDiscoverable() }
            }
        }
        val disconnectBtn = TextView(this).apply {
            text = "Disconnect"
            gravity = Gravity.CENTER
            setTextColor(MeetColors.RED)
            textSize = 14f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            background = rippleRounded(Color.TRANSPARENT, 14, MeetColors.RED)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                tapHaptic(v)
                hidManager.disconnectActiveHost()
            }
        }
        btnRow.addView(pairBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(
            disconnectBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(10)
            }
        )
        sheet.addView(btnRow, linearMatchWrap(topDp = 14))

        val devicesLabel = TextView(this).apply {
            text = "Paired Devices"
            setTextColor(MeetColors.TEXT_SECONDARY)
            textSize = 13f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        sheet.addView(devicesLabel, linearMatchWrap(topDp = 16))

        val devicesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sheet.addView(devicesContainer, linearMatchWrap(topDp = 8))

        var logsExpanded = false
        val logsToggle = TextView(this).apply {
            text = "Show diagnostics"
            setTextColor(MeetColors.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, dp(10), 0, dp(6))
            isClickable = true
            isFocusable = true
        }
        val logsBox = TextView(this).apply {
            setTextColor(MeetColors.GREEN)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            background = roundedDrawable(Color.parseColor("#0E0E10"), 12, MeetColors.BORDER)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            visibility = View.GONE
        }
        logsToggle.setOnClickListener {
            logsExpanded = !logsExpanded
            logsToggle.text = if (logsExpanded) "Hide diagnostics" else "Show diagnostics"
            logsBox.visibility = if (logsExpanded) View.VISIBLE else View.GONE
        }
        sheet.addView(logsToggle, linearMatchWrap(topDp = 6))
        sheet.addView(logsBox, linearMatchWrap(topDp = 4))

        fun populate() {
            subText.text = statusMessage
            subText.setTextColor(if (isConnected) MeetColors.GREEN else MeetColors.TEXT_SECONDARY)
            disconnectBtn.visibility = if (isConnected) View.VISIBLE else View.GONE
            logsBox.text = if (logs.isEmpty()) "No events yet." else logs.joinToString("\n")

            devicesContainer.removeAllViews()
            val devices = hidManager.getPairedDevices()
            if (devices.isEmpty()) {
                val empty = TextView(this).apply {
                    text = "No paired laptops found. Tap Pair New PC above, then add this phone in Windows Bluetooth settings."
                    setTextColor(MeetColors.TEXT_SECONDARY)
                    textSize = 13f
                    background = roundedDrawable(MeetColors.SURFACE_ELEVATED, 14, null)
                    setPadding(dp(14), dp(14), dp(14), dp(14))
                }
                devicesContainer.addView(empty, linearMatchWrap())
                return
            }

            devices.forEach { dev ->
                val name = dev.name ?: dev.address
                val active = isConnected && connectedHostName == name
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = rippleRounded(
                        if (active) MeetColors.GREEN_SURFACE else MeetColors.SURFACE_ELEVATED,
                        14,
                        if (active) Color.parseColor("#6681C995") else MeetColors.BORDER
                    )
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { v ->
                        tapHaptic(v)
                        ensureBluetoothAndRun { hidManager.connectToHost(dev) }
                    }
                }
                val infoCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                infoCol.addView(TextView(this).apply {
                    text = name
                    setTextColor(MeetColors.TEXT_PRIMARY)
                    textSize = 14f
                    setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                })
                infoCol.addView(TextView(this).apply {
                    text = dev.address
                    setTextColor(MeetColors.TEXT_SECONDARY)
                    textSize = 11f
                })
                val actionText = TextView(this).apply {
                    text = if (active) "Connected" else "Connect"
                    setTextColor(if (active) MeetColors.GREEN else MeetColors.BLUE)
                    textSize = 13f
                    setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                }
                row.addView(infoCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(actionText)
                devicesContainer.addView(row, linearMatchWrap(topDp = 8))
            }
        }

        populate()
        refreshConnectionSheetUi = { populate() }

        val scroll = ScrollView(this).apply { addView(sheet) }
        dialog.setContentView(scroll)
        dialog.setOnDismissListener {
            refreshConnectionSheetUi = null
            activeConnectionDialog = null
        }
        activeConnectionDialog = dialog
        dialog.show()
    }

    // --- Bottom Sheet: Extra Classroom & Meet Shortcuts ---
    private fun showMoreShortcutsSheet() {
        val dialog = createBottomSheetDialog()
        val sheet = buildSheetShell()

        sheet.addView(TextView(this).apply {
            text = "Classroom & Meet Shortcuts"
            setTextColor(MeetColors.TEXT_PRIMARY)
            textSize = 18f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        }, linearMatchWrap(topDp = 4))

        fun tileRow(
            title1: String, sub1: String, mod1: Int, code1: Int,
            title2: String, sub2: String, mod2: Int, code2: Int
        ): View {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val left = buildShortcutTile(title1, sub1) { v ->
                dialog.dismiss()
                requireConnected(v) { hidManager.enqueueShortcut(mod1, code1) }
            }
            val right = buildShortcutTile(title2, sub2) { v ->
                dialog.dismiss()
                requireConnected(v) { hidManager.enqueueShortcut(mod2, code2) }
            }
            row.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(5)
            })
            row.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(5)
            })
            return row
        }

        sheet.addView(
            tileRow("People", "Ctrl+Alt+P", MOD_CTRL or MOD_ALT, 0x13, "Meet Keys", "Shift+?", MOD_SHIFT, 0x38),
            linearMatchWrap(topDp = 14)
        )
        sheet.addView(
            tileRow("Prev Slide", "Left Arrow", 0, 0x50, "Next Slide", "Right Arrow", 0, 0x4F),
            linearMatchWrap(topDp = 10)
        )
        sheet.addView(
            tileRow("Present", "F5", 0, 0x3E, "Switch Tab", "Ctrl+Tab", MOD_CTRL, 0x2B),
            linearMatchWrap(topDp = 10)
        )

        dialog.setContentView(sheet)
        dialog.show()
    }

    private fun buildShortcutTile(title: String, subtitle: String, onClick: (View) -> Unit): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rippleRounded(MeetColors.SURFACE_ELEVATED, 16, MeetColors.BORDER)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)
        }
        tile.addView(TextView(this).apply {
            text = title
            setTextColor(MeetColors.TEXT_PRIMARY)
            textSize = 14f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        })
        tile.addView(TextView(this).apply {
            text = subtitle
            setTextColor(MeetColors.TEXT_SECONDARY)
            textSize = 11f
        }, linearMatchWrap(topDp = 2))
        return tile
    }

    private fun createBottomSheetDialog(): Dialog {
        return Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setGravity(Gravity.BOTTOM)
            }
        }
    }

    private fun buildSheetShell(): LinearLayout {
        val radius = dp(24).toFloat()
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
            setColor(MeetColors.SURFACE)
            setStroke(dp(1), MeetColors.BORDER)
        }
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(dp(20), dp(12), dp(20), dp(26))
        }
        val handle = View(this).apply {
            background = roundedDrawable(MeetColors.PILL, 10, null)
        }
        sheet.addView(
            handle,
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        )
        return sheet
    }

    private fun requireConnected(v: View, action: () -> Unit) {
        tapHaptic(v)
        if (!isConnected) {
            showConnectionSheet()
        } else {
            action()
        }
    }

    private fun tapHaptic(v: View) {
        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    @SuppressLint("MissingPermission")
    private fun requestDiscoverable() {
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
        }
        discoverableLauncher.launch(intent)
    }

    private fun ensureBluetoothAndRun(onReady: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val required = arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
            val missing = required.filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) {
                pendingBluetoothAction = onReady
                bluetoothPermissionLauncher.launch(missing.toTypedArray())
                return
            }
        }
        ensureBluetoothEnabledAndRun(onReady)
    }

    @SuppressLint("MissingPermission")
    private fun ensureBluetoothEnabledAndRun(onReady: () -> Unit) {
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null) {
            statusMessage = "Bluetooth unsupported"
            updateStatusViews()
            return
        }
        if (!adapter.isEnabled) {
            pendingBluetoothAction = onReady
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        onReady()
    }

    private fun appendLog(line: String) {
        if (logs.size >= 24) logs.removeFirst()
        logs.addLast(line)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun linearMatchWrap(topDp: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(topDp) }
    }

    private fun circleDrawable(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun roundedDrawable(color: Int, radiusDp: Int, strokeColor: Int?): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }
    }

    private fun rippleRounded(color: Int, radiusDp: Int, strokeColor: Int?): RippleDrawable {
        return RippleDrawable(
            ColorStateList.valueOf(MeetColors.RIPPLE),
            roundedDrawable(color, radiusDp, strokeColor),
            roundedDrawable(Color.WHITE, radiusDp, null)
        )
    }

    private fun rippleCircle(color: Int): RippleDrawable {
        return RippleDrawable(
            ColorStateList.valueOf(MeetColors.RIPPLE),
            circleDrawable(color),
            circleDrawable(Color.WHITE)
        )
    }
}

// --- Reusable Google Meet Circular Control Button ---

private class MeetCircleButton(
    context: Context,
    initialIcon: IconType,
    labelText: String,
    buttonSizeDp: Int,
    onClick: (View) -> Unit
) {
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()

    private val circleBg = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(MeetColors.PILL)
    }
    private val iconView = MeetIconView(context, initialIcon, MeetColors.TEXT_PRIMARY)
    private val labelView = TextView(context).apply {
        text = labelText
        setTextColor(MeetColors.TEXT_SECONDARY)
        textSize = 11f
        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        gravity = Gravity.CENTER
    }

    val root: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
    }

    init {
        val circle = FrameLayout(context).apply {
            background = RippleDrawable(
                ColorStateList.valueOf(MeetColors.RIPPLE),
                circleBg,
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                }
            )
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)
            addView(iconView, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        }
        root.addView(circle, LinearLayout.LayoutParams(dp(buttonSizeDp), dp(buttonSizeDp)))
        root.addView(
            labelView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )
    }

    fun applyState(active: Boolean, icon: IconType, activeBg: Int, activeTint: Int) {
        circleBg.setColor(if (active) activeBg else MeetColors.PILL)
        iconView.setIcon(icon)
        iconView.setTint(if (active) activeTint else MeetColors.TEXT_PRIMARY)
        labelView.setTextColor(if (active) MeetColors.TEXT_PRIMARY else MeetColors.TEXT_SECONDARY)
    }
}

// --- Crisp Resolution-Independent Canvas Vector Icons ---

private enum class IconType {
    MIC, MIC_OFF, CAM, CAM_OFF, HAND, CHAT, CAPTIONS, MORE,
    BLUETOOTH, REFRESH, KEYBOARD, BACKSPACE, ENTER,
    ARROW_LEFT, ARROW_RIGHT, ARROW_UP, ARROW_DOWN
}

private class MeetIconView(
    context: Context,
    private var iconType: IconType,
    private var tintColor: Int
) : View(context) {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.0f
        color = tintColor
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = tintColor
    }

    private val rect = RectF()
    private val path = Path()

    fun setIcon(icon: IconType) {
        if (iconType != icon) {
            iconType = icon
            invalidate()
        }
    }

    fun setTint(color: Int) {
        if (tintColor != color) {
            tintColor = color
            strokePaint.color = color
            fillPaint.color = color
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val scale = size / 24f

        canvas.save()
        canvas.translate((width - size) * 0.5f, (height - size) * 0.5f)
        canvas.scale(scale, scale)

        strokePaint.color = tintColor
        fillPaint.color = tintColor
        strokePaint.strokeWidth = 2.0f

        when (iconType) {
            IconType.MIC -> drawMic(canvas, muted = false)
            IconType.MIC_OFF -> drawMic(canvas, muted = true)
            IconType.CAM -> drawCam(canvas, off = false)
            IconType.CAM_OFF -> drawCam(canvas, off = true)
            IconType.HAND -> drawHand(canvas)
            IconType.CHAT -> drawChat(canvas)
            IconType.CAPTIONS -> drawCaptions(canvas)
            IconType.MORE -> {
                canvas.drawCircle(12f, 5.5f, 1.7f, fillPaint)
                canvas.drawCircle(12f, 12f, 1.7f, fillPaint)
                canvas.drawCircle(12f, 18.5f, 1.7f, fillPaint)
            }
            IconType.BLUETOOTH -> {
                path.reset()
                path.moveTo(7f, 7f)
                path.lineTo(17f, 17f)
                path.lineTo(12f, 21f)
                path.lineTo(12f, 3f)
                path.lineTo(17f, 7f)
                path.lineTo(7f, 17f)
                canvas.drawPath(path, strokePaint)
            }
            IconType.REFRESH -> {
                rect.set(5f, 5f, 19f, 19f)
                canvas.drawArc(rect, -45f, 285f, false, strokePaint)
                path.reset()
                path.moveTo(18.5f, 4.5f)
                path.lineTo(19f, 9f)
                path.lineTo(14.5f, 8.5f)
                canvas.drawPath(path, strokePaint)
            }
            IconType.KEYBOARD -> {
                rect.set(2.5f, 5.5f, 21.5f, 18.5f)
                canvas.drawRoundRect(rect, 2.5f, 2.5f, strokePaint)
                canvas.drawCircle(7f, 9.5f, 0.9f, fillPaint)
                canvas.drawCircle(10.3f, 9.5f, 0.9f, fillPaint)
                canvas.drawCircle(13.7f, 9.5f, 0.9f, fillPaint)
                canvas.drawCircle(17f, 9.5f, 0.9f, fillPaint)
                canvas.drawLine(8f, 14.5f, 16f, 14.5f, strokePaint)
            }
            IconType.BACKSPACE -> {
                path.reset()
                path.moveTo(9f, 5.5f)
                path.lineTo(20.5f, 5.5f)
                path.lineTo(20.5f, 18.5f)
                path.lineTo(9f, 18.5f)
                path.lineTo(3.5f, 12f)
                path.close()
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(12f, 9.5f, 17f, 14.5f, strokePaint)
                canvas.drawLine(17f, 9.5f, 12f, 14.5f, strokePaint)
            }
            IconType.ENTER -> {
                path.reset()
                path.moveTo(19.5f, 6.5f)
                path.lineTo(19.5f, 13f)
                path.lineTo(5.5f, 13f)
                canvas.drawPath(path, strokePaint)
                path.reset()
                path.moveTo(9.5f, 9f)
                path.lineTo(5.5f, 13f)
                path.lineTo(9.5f, 17f)
                canvas.drawPath(path, strokePaint)
            }
            IconType.ARROW_LEFT -> {
                canvas.drawLine(19f, 12f, 5f, 12f, strokePaint)
                path.reset()
                path.moveTo(11f, 6f)
                path.lineTo(5f, 12f)
                path.lineTo(11f, 18f)
                canvas.drawPath(path, strokePaint)
            }
            IconType.ARROW_RIGHT -> {
                canvas.drawLine(5f, 12f, 19f, 12f, strokePaint)
                path.reset()
                path.moveTo(13f, 6f)
                path.lineTo(19f, 12f)
                path.lineTo(13f, 18f)
                canvas.drawPath(path, strokePaint)
            }
            IconType.ARROW_UP -> {
                canvas.drawLine(12f, 19f, 12f, 5f, strokePaint)
                path.reset()
                path.moveTo(6f, 11f)
                path.lineTo(12f, 5f)
                path.lineTo(18f, 11f)
                canvas.drawPath(path, strokePaint)
            }
            IconType.ARROW_DOWN -> {
                canvas.drawLine(12f, 5f, 12f, 19f, strokePaint)
                path.reset()
                path.moveTo(6f, 13f)
                path.lineTo(12f, 19f)
                path.lineTo(18f, 13f)
                canvas.drawPath(path, strokePaint)
            }
        }

        canvas.restore()
    }

    private fun drawMic(canvas: Canvas, muted: Boolean) {
        rect.set(9f, 3f, 15f, 13.5f)
        canvas.drawRoundRect(rect, 3f, 3f, strokePaint)
        rect.set(6f, 6.5f, 18f, 17.5f)
        canvas.drawArc(rect, 0f, 180f, false, strokePaint)
        canvas.drawLine(12f, 17.5f, 12f, 21f, strokePaint)
        canvas.drawLine(8.5f, 21f, 15.5f, 21f, strokePaint)
        if (muted) {
            canvas.drawLine(4f, 4f, 20f, 20f, strokePaint)
        }
    }

    private fun drawCam(canvas: Canvas, off: Boolean) {
        rect.set(3f, 6.5f, 15.5f, 17.5f)
        canvas.drawRoundRect(rect, 2.2f, 2.2f, strokePaint)
        path.reset()
        path.moveTo(15.5f, 10.5f)
        path.lineTo(21f, 7.2f)
        path.lineTo(21f, 16.8f)
        path.lineTo(15.5f, 13.5f)
        path.close()
        canvas.drawPath(path, strokePaint)
        if (off) {
            canvas.drawLine(3.5f, 4f, 20.5f, 20f, strokePaint)
        }
    }

    private fun drawHand(canvas: Canvas) {
        strokePaint.strokeWidth = 1.9f
        canvas.drawLine(9f, 12f, 9f, 5.2f, strokePaint)
        canvas.drawLine(12f, 11.5f, 12f, 3.8f, strokePaint)
        canvas.drawLine(15f, 12f, 15f, 4.8f, strokePaint)
        canvas.drawLine(18f, 13f, 18f, 7.5f, strokePaint)
        canvas.drawLine(6.2f, 13.5f, 6.2f, 10f, strokePaint)
        rect.set(6.2f, 11.5f, 18f, 20.5f)
        canvas.drawArc(rect, 0f, 180f, false, strokePaint)
    }

    private fun drawChat(canvas: Canvas) {
        path.reset()
        path.moveTo(4f, 4.5f)
        path.lineTo(20f, 4.5f)
        path.lineTo(20f, 16.5f)
        path.lineTo(8.5f, 16.5f)
        path.lineTo(4f, 20.5f)
        path.close()
        canvas.drawPath(path, strokePaint)
        canvas.drawLine(8f, 9f, 16f, 9f, strokePaint)
        canvas.drawLine(8f, 12.5f, 13.5f, 12.5f, strokePaint)
    }

    private fun drawCaptions(canvas: Canvas) {
        rect.set(3f, 5f, 21f, 19f)
        canvas.drawRoundRect(rect, 2.5f, 2.5f, strokePaint)
        rect.set(6.5f, 9.2f, 11f, 14.8f)
        canvas.drawArc(rect, 45f, 270f, false, strokePaint)
        rect.set(13f, 9.2f, 17.5f, 14.8f)
        canvas.drawArc(rect, 45f, 270f, false, strokePaint)
    }
}

// --- Universal Bluetooth HID Engine with Queued Physical Key Timing ---

@SuppressLint("MissingPermission")
class MeetDeckHidManager(
    private val context: Context,
    private val onStateChanged: (status: String, connectedDeviceName: String?, isConnected: Boolean, logEntry: String) -> Unit
) {
    private data class HidStep(
        val reportId: Int,
        val payload: ByteArray,
        val delayAfterMs: Long
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command -> mainHandler.post(command) }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    private var hidDevice: BluetoothHidDevice? = null
    private var isRegistered = false
    private var connectedHost: BluetoothDevice? = null
    private var pendingConnectDevice: BluetoothDevice? = null

    private val lastKeyboardReport = ByteArray(8)
    private val lastMouseReport = ByteArray(4)

    private val reportQueue = ArrayDeque<HidStep>()
    private var isDrainingQueue = false

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hidDevice = proxy as BluetoothHidDevice
                postState("Registering HID...", null, false, "HID_DEVICE proxy ready.")
                registerFresh()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                isRegistered = false
                connectedHost = null
                hidDevice = null
                clearQueue()
                postState("HID service disconnected", null, false, "HID_DEVICE proxy disconnected.")
            }
        }
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            isRegistered = registered
            if (!registered) {
                connectedHost = null
                clearQueue()
                postState("HID unregistered — tap Refresh", null, false, "onAppStatusChanged: registered=false")
                return
            }

            syncConnectedHostInternal()
            val pending = pendingConnectDevice
            if (connectedHost == null && pending != null) {
                pendingConnectDevice = null
                val ok = hidDevice?.connect(pending) == true
                postState(
                    if (ok) "Connecting to ${pending.name ?: pending.address}..." else "Ready to connect",
                    null,
                    false,
                    "Auto-connect(${pending.name ?: pending.address})=$ok"
                )
                return
            }

            postState(
                if (connectedHost != null) "Connected" else "Ready — tap a laptop to connect",
                connectedHost?.name ?: connectedHost?.address,
                connectedHost != null,
                "HID registered. Host=${connectedHost?.name ?: "None"}"
            )
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedHost = device
                    postState(
                        "Connected",
                        device?.name ?: device?.address,
                        true,
                        "CONNECTED: ${device?.name ?: device?.address}"
                    )
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (connectedHost?.address == device?.address) connectedHost = null
                    clearQueue()
                    postState(
                        if (isRegistered) "Disconnected" else "Unregistered",
                        connectedHost?.name ?: connectedHost?.address,
                        connectedHost != null,
                        "DISCONNECTED: ${device?.name ?: device?.address}"
                    )
                }
                BluetoothProfile.STATE_CONNECTING -> {
                    postState("Connecting...", device?.name, false, "Connecting to ${device?.name}...")
                }
                BluetoothProfile.STATE_DISCONNECTING -> {
                    postState("Disconnecting...", device?.name, false, "Disconnecting...")
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            val proxy = hidDevice ?: return
            val host = device ?: return
            when (id.toInt()) {
                KEYBOARD_REPORT_ID -> proxy.replyReport(host, type, id, lastKeyboardReport)
                MOUSE_REPORT_ID -> proxy.replyReport(host, type, id, lastMouseReport)
                else -> proxy.reportError(host, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID)
            }
        }

        override fun onSetReport(device: BluetoothDevice?, type: Byte, id: Byte, data: ByteArray?) {
            val proxy = hidDevice ?: return
            val host = device ?: return
            proxy.reportError(host, BluetoothHidDevice.ERROR_RSP_SUCCESS)
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice?) {
            if (connectedHost?.address == device?.address) connectedHost = null
            clearQueue()
            postState("Host unpaired", null, false, "Virtual cable unplug from ${device?.address}")
        }
    }

    fun initialize(): Boolean {
        val adapter = bluetoothAdapter ?: return false
        if (!adapter.isEnabled) return false
        return adapter.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
    }

    fun ensureRegistered() {
        if (!isRegistered) registerFresh()
    }

    private fun registerFresh() {
        val proxy = hidDevice ?: return
        if (isRegistered) return
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "MeetDeck",
            "MeetDeck Wireless Keyboard & Mouse",
            "MeetDeck",
            BluetoothHidDevice.SUBCLASS1_COMBO,
            COMBO_REPORT_DESCRIPTOR
        )
        val ok = proxy.registerApp(sdp, null, null, mainExecutor, hidCallback)
        if (!ok) {
            runCatching { proxy.unregisterApp() }
            val retryOk = proxy.registerApp(sdp, null, null, mainExecutor, hidCallback)
            if (!retryOk) {
                isRegistered = false
                postState("HID slot busy — close other remote apps", null, false, "registerApp failed.")
            }
        }
    }

    fun syncConnectedHost() {
        val prev = connectedHost?.address
        syncConnectedHostInternal()
        val now = connectedHost?.address
        if (now != null && now != prev) {
            postState(
                "Connected",
                connectedHost?.name ?: connectedHost?.address,
                true,
                "Synced host: ${connectedHost?.name ?: now}"
            )
        }
    }

    private fun syncConnectedHostInternal() {
        val proxy = hidDevice ?: return
        val active = runCatching { proxy.connectedDevices }.getOrDefault(emptyList())
        if (active.isNotEmpty()) {
            connectedHost = active.first()
        }
    }

    fun getPairedDevices(): List<BluetoothDevice> {
        return runCatching {
            bluetoothAdapter?.bondedDevices?.toList().orEmpty()
        }.getOrDefault(emptyList())
    }

    fun connectToHost(device: BluetoothDevice) {
        val proxy = hidDevice ?: run {
            initialize()
            return
        }
        if (!isRegistered) {
            pendingConnectDevice = device
            registerFresh()
            return
        }
        if (proxy.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED) {
            connectedHost = device
            postState("Connected", device.name ?: device.address, true, "Already connected.")
            return
        }
        val started = proxy.connect(device)
        postState(
            if (started) "Connecting to ${device.name ?: device.address}..." else "Connect rejected — re-pair PC",
            connectedHost?.name ?: connectedHost?.address,
            connectedHost != null,
            "connect(${device.name ?: device.address})=$started"
        )
    }

    fun disconnectActiveHost() {
        val host = connectedHost ?: return
        runCatching { hidDevice?.disconnect(host) }
    }

    // Staggered modifier sequence fixes 3-key Windows shortcuts like Ctrl+Alt+H and Ctrl+Alt+C
    fun enqueueShortcut(modifier: Int, hidCode: Int) {
        val steps = mutableListOf<HidStep>()
        val hasCtrl = (modifier and MOD_CTRL) != 0
        val hasAlt = (modifier and MOD_ALT) != 0
        val multiModifier = Integer.bitCount(modifier) >= 2

        if (multiModifier) {
            if (hasCtrl) {
                steps += HidStep(KEYBOARD_REPORT_ID, kbReport(MOD_CTRL, 0), 25L)
            }
            steps += HidStep(KEYBOARD_REPORT_ID, kbReport(modifier, 0), 30L)
            steps += HidStep(KEYBOARD_REPORT_ID, kbReport(modifier, hidCode), 90L)
            steps += HidStep(KEYBOARD_REPORT_ID, kbReport(modifier, 0), 25L)
            if (hasCtrl && hasAlt) {
                steps += HidStep(KEYBOARD_REPORT_ID, kbReport(MOD_CTRL, 0), 20L)
            }
            steps += HidStep(KEYBOARD_REPORT_ID, kbReport(0, 0), 25L)
        } else if (modifier != 0) {
            steps += HidStep(KEYBOARD_REPORT_ID, kbReport(modifier, 0), 16L)
            steps += HidStep(KEYBOARD_REPORT_ID, kbReport(modifier, hidCode), 45L)
            steps += HidStep(KEYBOARD_REPORT_ID, kbReport(modifier, 0), 14L)
            steps += HidStep(KEYBOARD_REPORT_ID, kbReport(0, 0), 16L)
        } else {
            steps += HidStep(KEYBOARD_REPORT_ID, kbReport(0, hidCode), 18L)
            steps += HidStep(KEYBOARD_REPORT_ID, kbReport(0, 0), 14L)
        }

        enqueueSteps(steps)
    }

    fun enqueueKey(modifier: Int, hidCode: Int) {
        if (modifier == 0) {
            enqueueSteps(
                listOf(
                    HidStep(KEYBOARD_REPORT_ID, kbReport(0, hidCode), 16L),
                    HidStep(KEYBOARD_REPORT_ID, kbReport(0, 0), 12L)
                )
            )
        } else {
            enqueueShortcut(modifier, hidCode)
        }
    }

    fun enqueueChar(ch: Char) {
        val mapped = charToHid(ch) ?: return
        enqueueKey(mapped.first, mapped.second)
    }

    fun sendMouseMove(dx: Int, dy: Int) {
        val proxy = hidDevice ?: return
        val host = connectedHost ?: return
        val report = byteArrayOf(
            0x00,
            dx.coerceIn(-127, 127).toByte(),
            dy.coerceIn(-127, 127).toByte(),
            0x00
        )
        report.copyInto(lastMouseReport)
        proxy.sendReport(host, MOUSE_REPORT_ID, report)
    }

    fun sendMouseClick(left: Boolean) {
        val proxy = hidDevice ?: return
        val host = connectedHost ?: return
        val btn: Byte = if (left) 0x01 else 0x02
        val down = byteArrayOf(btn, 0x00, 0x00, 0x00)
        val up = byteArrayOf(0x00, 0x00, 0x00, 0x00)
        down.copyInto(lastMouseReport)
        proxy.sendReport(host, MOUSE_REPORT_ID, down)
        mainHandler.postDelayed({
            up.copyInto(lastMouseReport)
            proxy.sendReport(host, MOUSE_REPORT_ID, up)
        }, 30L)
    }

    fun sendScroll(amount: Int) {
        val proxy = hidDevice ?: return
        val host = connectedHost ?: return
        val report = byteArrayOf(0x00, 0x00, 0x00, amount.coerceIn(-127, 127).toByte())
        report.copyInto(lastMouseReport)
        proxy.sendReport(host, MOUSE_REPORT_ID, report)
    }

    fun release() {
        clearQueue()
        runCatching { if (isRegistered) hidDevice?.unregisterApp() }
        hidDevice?.let { proxy ->
            runCatching { bluetoothAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy) }
        }
        hidDevice = null
        connectedHost = null
        isRegistered = false
    }

    private fun kbReport(modifier: Int, hidCode: Int): ByteArray {
        return byteArrayOf(modifier.toByte(), 0x00, hidCode.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00)
    }

    private fun enqueueSteps(steps: List<HidStep>) {
        mainHandler.post {
            if (connectedHost == null || hidDevice == null) return@post
            reportQueue.addAll(steps)
            if (!isDrainingQueue) {
                isDrainingQueue = true
                drainQueue()
            }
        }
    }

    private fun drainQueue() {
        val step = reportQueue.removeFirstOrNull()
        val proxy = hidDevice
        val host = connectedHost
        if (step == null || proxy == null || host == null) {
            reportQueue.clear()
            isDrainingQueue = false
            return
        }
        if (step.reportId == KEYBOARD_REPORT_ID) {
            step.payload.copyInto(lastKeyboardReport)
        }
        proxy.sendReport(host, step.reportId, step.payload)
        mainHandler.postDelayed({ drainQueue() }, step.delayAfterMs)
    }

    private fun clearQueue() {
        mainHandler.post {
            reportQueue.clear()
            isDrainingQueue = false
        }
    }

    private fun charToHid(c: Char): Pair<Int, Int>? {
        return when (c) {
            in 'a'..'z' -> 0 to (0x04 + (c - 'a'))
            in 'A'..'Z' -> MOD_SHIFT to (0x04 + (c - 'A'))
            in '1'..'9' -> 0 to (0x1E + (c - '1'))
            '0' -> 0 to 0x27
            '\n' -> 0 to 0x28
            '\t' -> 0 to 0x2B
            ' ' -> 0 to 0x2C
            '-' -> 0 to 0x2D
            '_' -> MOD_SHIFT to 0x2D
            '=' -> 0 to 0x2E
            '+' -> MOD_SHIFT to 0x2E
            '[' -> 0 to 0x2F
            '{' -> MOD_SHIFT to 0x2F
            ']' -> 0 to 0x30
            '}' -> MOD_SHIFT to 0x30
            '\\' -> 0 to 0x31
            '|' -> MOD_SHIFT to 0x31
            ';' -> 0 to 0x33
            ':' -> MOD_SHIFT to 0x33
            '\'' -> 0 to 0x34
            '"' -> MOD_SHIFT to 0x34
            '`' -> 0 to 0x35
            '~' -> MOD_SHIFT to 0x35
            ',' -> 0 to 0x36
            '<' -> MOD_SHIFT to 0x36
            '.' -> 0 to 0x37
            '>' -> MOD_SHIFT to 0x37
            '/' -> 0 to 0x38
            '?' -> MOD_SHIFT to 0x38
            '!' -> MOD_SHIFT to 0x1E
            '@' -> MOD_SHIFT to 0x1F
            '#' -> MOD_SHIFT to 0x20
            '$' -> MOD_SHIFT to 0x21
            '%' -> MOD_SHIFT to 0x22
            '^' -> MOD_SHIFT to 0x23
            '&' -> MOD_SHIFT to 0x24
            '*' -> MOD_SHIFT to 0x25
            '(' -> MOD_SHIFT to 0x26
            ')' -> MOD_SHIFT to 0x27
            else -> null
        }
    }

    private fun postState(
        status: String,
        connectedDeviceName: String?,
        isConnected: Boolean,
        logEntry: String
    ) {
        mainHandler.post {
            onStateChanged(status, connectedDeviceName, isConnected, logEntry)
        }
    }

    companion object {
        private const val KEYBOARD_REPORT_ID = 1
        private const val MOUSE_REPORT_ID = 2

        private val COMBO_REPORT_DESCRIPTOR = byteArrayOf(
            // Keyboard (Report ID 1)
            0x05, 0x01, 0x09, 0x06, 0xA1.toByte(), 0x01,
            0x85.toByte(), 0x01,
            0x05, 0x07, 0x19, 0xE0.toByte(), 0x29, 0xE7.toByte(),
            0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95.toByte(), 0x08, 0x81.toByte(), 0x02,
            0x95.toByte(), 0x01, 0x75, 0x08, 0x81.toByte(), 0x01,
            0x95.toByte(), 0x05, 0x75, 0x01, 0x05, 0x08, 0x19, 0x01, 0x29, 0x05, 0x91.toByte(), 0x02,
            0x95.toByte(), 0x01, 0x75, 0x03, 0x91.toByte(), 0x01,
            0x95.toByte(), 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65,
            0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81.toByte(), 0x00,
            0xC0.toByte(),

            // Mouse (Report ID 2)
            0x05, 0x01, 0x09, 0x02, 0xA1.toByte(), 0x01,
            0x85.toByte(), 0x02,
            0x09, 0x01, 0xA1.toByte(), 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03,
            0x15, 0x00, 0x25, 0x01, 0x95.toByte(), 0x03, 0x75, 0x01, 0x81.toByte(), 0x02,
            0x95.toByte(), 0x01, 0x75, 0x05, 0x81.toByte(), 0x01,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
            0x15, 0x81.toByte(), 0x25, 0x7F, 0x75, 0x08, 0x95.toByte(), 0x03, 0x81.toByte(), 0x06,
            0xC0.toByte(), 0xC0.toByte()
        )
    }
}
