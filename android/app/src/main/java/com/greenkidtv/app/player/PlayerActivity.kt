package com.greenkidtv.app.player

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.greenkidtv.app.R
import com.greenkidtv.app.data.ParentalControlManager
import com.greenkidtv.app.model.VideoItem
import org.json.JSONArray
import java.io.Serializable

class PlayerActivity : Activity() {

    private lateinit var parentalManager: ParentalControlManager
    private lateinit var rootLayout: FrameLayout
    private lateinit var webView: WebView
    private lateinit var hudOverlay: View
    private lateinit var upNextOverlay: View
    private lateinit var touchLayer: View
    private lateinit var tvTitle: TextView
    private lateinit var tvChannel: TextView
    private lateinit var tvNextTitle: TextView
    private lateinit var tvNextCountdown: TextView
    private lateinit var btnPlayPause: Button
    private lateinit var skipButton: Button
    private lateinit var gestureDetector: GestureDetector

    private var playlist: ArrayList<VideoItem> = arrayListOf()
    private var currentIndex: Int = 0
    private var isPlaying: Boolean = true
    private var isHudVisible: Boolean = true
    private var autoAdvanceTimer: CountDownTimer? = null
    private var currentQuality: String = "default"

    // Key code whose ACTION_DOWN we consumed (e.g. to wake the HUD); its ACTION_UP is swallowed too.
    private var swallowedKeyCode: Int = KeyEvent.KEYCODE_UNKNOWN

    private val hideHudHandler = Handler(Looper.getMainLooper())
    private val hideHudRunnable = Runnable { hideHud() }
    private val qualityDialogRunnable = Runnable { openQualityDialog() }

    private val youtubeInterfaceInstance = YouTubeInterface()

    private val timerCheckHandler = Handler(Looper.getMainLooper())
    private val timerCheckRunnable = object : Runnable {
        override fun run() {
            if (parentalManager.isTimeUp()) {
                handleTimeUp()
            } else {
                timerCheckHandler.postDelayed(this, 5000)
            }
        }
    }

    companion object {
        private const val EXTRA_PLAYLIST = "extra_playlist"
        private const val EXTRA_CURRENT_INDEX = "extra_current_index"

        fun launch(context: Context, playlist: List<VideoItem>, startIndex: Int) {
            val intent = Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_PLAYLIST, ArrayList(playlist))
                putExtra(EXTRA_CURRENT_INDEX, startIndex)
            }
            context.startActivity(intent)
        }
    }

    @Suppress("UNCHECKED_CAST")
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        parentalManager = ParentalControlManager(this)
        super.onCreate(savedInstanceState)

        if (parentalManager.isTimeUp()) {
            handleTimeUp()
            return
        }

        // Keep screen on for playback
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Immersive sticky fullscreen
        try {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        } catch (_: Exception) {
            // Ignore system UI flags on strict OEM skins if unsupported
        }

        val passedList = intent.getSerializableExtra(EXTRA_PLAYLIST) as? ArrayList<VideoItem>
        if (!passedList.isNullOrEmpty()) {
            playlist = passedList
        }
        if (playlist.isEmpty()) {
            finish()
            return
        }
        currentIndex = intent.getIntExtra(EXTRA_CURRENT_INDEX, 0).coerceIn(0, playlist.size - 1)

        setupViews()
        loadCurrentVideo()
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            try {
                webView.onResume()
            } catch (_: Exception) {}
        }
        if (parentalManager.isTimeUp()) {
            handleTimeUp()
        } else {
            timerCheckHandler.post(timerCheckRunnable)
        }
    }

    override fun onPause() {
        super.onPause()
        timerCheckHandler.removeCallbacks(timerCheckRunnable)
        hideHudHandler.removeCallbacks(qualityDialogRunnable)
        if (::webView.isInitialized) {
            try {
                webView.onPause()
            } catch (_: Exception) {}
        }
    }

    private fun handleTimeUp() {
        if (::webView.isInitialized) {
            try {
                webView.evaluateJavascript("sendCommand('pause');", null)
            } catch (_: Exception) {}
        }

        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.time_up_title))
            .setMessage(getString(R.string.time_up_msg))
            .setCancelable(false)
            .setPositiveButton(getString(R.string.close)) { _, _ ->
                finish()
            }
            .show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupViews() {
        try {
            setContentView(createPlayerLayout())

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                setSupportMultipleWindows(false)
            }

            // Block all popups and new windows from opening externally
            webView.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                    return false
                }
            }

            // Strictly intercept and prevent any external app or browser launching
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return true
                    val url = uri.toString()

                    // Allow ONLY official YouTube iframe embeds and app origin
                    if (url.contains("youtube-nocookie.com/embed/") ||
                        url.contains("youtube.com/embed/") ||
                        url.contains("greenkidtv.app")) {
                        return false // Load strictly inside WebView
                    }

                    // Abort and prevent external app launch by forcing about:blank
                    view?.loadUrl("about:blank")
                    return true
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    // Prevent WebView renderer OOM crashes on low-RAM TVs from killing the whole app
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@PlayerActivity, getString(R.string.toast_network_error), Toast.LENGTH_SHORT).show()
                        finish()
                    }
                    return true
                }
            }

            webView.addJavascriptInterface(youtubeInterfaceInstance, "AndroidKidShield")
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر تشغيل المشغل: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun createPlayerLayout(): View {
        rootLayout = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
        }

        // WebView for YouTube embedded player
        // The WebView is display-only: it never takes D-pad focus or touches.
        // All interaction goes through the native HUD and the touch layer below.
        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        rootLayout.addView(webView)

        // Transparent touch layer for phones/tablets:
        // single tap toggles the HUD, double tap on the left/right half seeks -/+10s.
        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isHudVisible) hideHud() else showHudTemporarily()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                seekRelative(if (e.x < touchLayer.width / 2f) -10 else 10)
                return true
            }
        })
        touchLayer = View(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isFocusable = false
            isFocusableInTouchMode = false
            setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                gestureDetector.onTouchEvent(event)
            }
        }
        rootLayout.addView(touchLayer)

        // 2. Up Next Auto-Advance Overlay
        upNextOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#F0090D16"))
            setPadding(60, 60, 60, 60)
            visibility = View.GONE
            isClickable = true // Taps must not fall through to the touch layer
            isFocusable = false // Must follow isClickable = true so container never steals D-pad focus
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )

            val upNextHeader = TextView(context).apply {
                text = getString(R.string.up_next_header)
                textSize = 20f
                setTextColor(Color.parseColor("#34D399"))
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 12)
            }
            addView(upNextHeader)

            tvNextTitle = TextView(context).apply {
                text = ""
                textSize = 24f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 16)
            }
            addView(tvNextTitle)

            tvNextCountdown = TextView(context).apply {
                text = getString(R.string.up_next_countdown, 5)
                textSize = 14f
                setTextColor(Color.parseColor("#FBBF24"))
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 24)
            }
            addView(tvNextCountdown)

            skipButton = Button(context).apply {
                text = getString(R.string.play_now)
                textSize = 14f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                setPadding(32, 16, 32, 16)
                background = createButtonDrawable("#059669", "#10B981")
                setOnClickListener {
                    autoAdvanceTimer?.cancel()
                    upNextOverlay.visibility = View.GONE
                    playNextApprovedVideo()
                }
            }
            addView(skipButton)
        }
        rootLayout.addView(upNextOverlay)

        // 3. Floating HUD Controls Overlay (Top bar & bottom control bar)
        hudOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#99000000"))
            setPadding(32, 24, 32, 24)
            isClickable = true // Taps on the HUD background must not toggle it off
            isFocusable = false // Must follow isClickable = true so container never steals D-pad focus
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )

            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val btnBack = Button(context).apply {
                text = getString(R.string.go_back)
                textSize = 12f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                background = createButtonDrawable("#1E293B", "#EF4444")
                setPadding(20, 10, 20, 10)
                setOnClickListener {
                    finish()
                }
            }
            val backParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 24, 0)
            }
            btnBack.layoutParams = backParams
            topRow.addView(btnBack)

            tvTitle = TextView(context).apply {
                text = "عنوان الفيديو"
                textSize = 18f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(16, 0, 16, 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            topRow.addView(tvTitle)

            tvChannel = TextView(context).apply {
                text = "القناة"
                textSize = 14f
                setTextColor(Color.parseColor("#34D399"))
            }
            topRow.addView(tvChannel)

            addView(topRow)

            val bottomRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, 16, 0, 0)
            }

            val btnPrevCtrl = Button(context).apply {
                text = "⏮ السابق"
                textSize = 12f
                setTextColor(Color.WHITE)
                background = createButtonDrawable("#1E293B", "#3B82F6")
                setPadding(16, 8, 16, 8)
                setOnClickListener { playPreviousApprovedVideo() }
            }
            bottomRow.addView(btnPrevCtrl, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 12, 0) })

            val btnRewind = Button(context).apply {
                text = "⏪ -10ث"
                textSize = 12f
                setTextColor(Color.WHITE)
                background = createButtonDrawable("#1E293B", "#3B82F6")
                setPadding(16, 8, 16, 8)
                setOnClickListener { seekRelative(-10) }
            }
            bottomRow.addView(btnRewind, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 12, 0) })

            btnPlayPause = Button(context).apply {
                text = "⏸ إيقاف / تشغيل"
                textSize = 12f
                setTextColor(Color.WHITE)
                background = createButtonDrawable("#059669", "#10B981")
                setPadding(20, 8, 20, 8)
                setOnClickListener { togglePlayPause() }
            }
            bottomRow.addView(btnPlayPause, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 12, 0) })

            val btnForward = Button(context).apply {
                text = "⏩ +10ث"
                textSize = 12f
                setTextColor(Color.WHITE)
                background = createButtonDrawable("#1E293B", "#3B82F6")
                setPadding(16, 8, 16, 8)
                setOnClickListener { seekRelative(10) }
            }
            bottomRow.addView(btnForward, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 12, 0) })

            val btnQuality = Button(context).apply {
                text = getString(R.string.video_quality)
                textSize = 12f
                setTextColor(Color.WHITE)
                background = createButtonDrawable("#1E293B", "#3B82F6")
                setPadding(16, 8, 16, 8)
                setOnClickListener { showQualityDialog() }
            }
            bottomRow.addView(btnQuality, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 12, 0) })

            val btnNextCtrl = Button(context).apply {
                text = "⏭ التالي"
                textSize = 12f
                setTextColor(Color.WHITE)
                background = createButtonDrawable("#1E293B", "#3B82F6")
                setPadding(16, 8, 16, 8)
                setOnClickListener { playNextApprovedVideo() }
            }
            bottomRow.addView(btnNextCtrl)

            addView(bottomRow)
        }
        rootLayout.addView(hudOverlay)

        return rootLayout
    }

    private fun showQualityDialog() {
        if (!::webView.isInitialized || isFinishing || isDestroyed) return
        showHudTemporarily()
        webView.evaluateJavascript("""
            (function() {
                if (typeof player !== 'undefined' && player && typeof player.getAvailableQualityLevels === 'function') {
                    var levels = player.getAvailableQualityLevels();
                    if (window.AndroidKidShield) {
                        window.AndroidKidShield.onQualitiesReady(JSON.stringify(levels));
                    }
                }
            })();
        """.trimIndent(), null)

        hideHudHandler.removeCallbacks(qualityDialogRunnable)
        hideHudHandler.postDelayed(qualityDialogRunnable, 150)
    }

    private fun openQualityDialog() {
        if (isFinishing || isDestroyed) return
        val qualityCodes = if (youtubeInterfaceInstance.availableQualities.isNotEmpty()) {
            youtubeInterfaceInstance.availableQualities
        } else {
            arrayOf("default", "hd1080", "hd720", "large", "medium")
        }

        val qualityLabels = qualityCodes.map { code ->
            if (code.equals("default", ignoreCase = true)) {
                getString(R.string.quality_auto)
            } else {
                code.uppercase()
            }
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.quality_dialog_title))
            .setItems(qualityLabels) { _, which ->
                val selected = qualityCodes[which]
                setVideoQuality(selected)
                Toast.makeText(this, qualityLabels[which], Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun setVideoQuality(quality: String) {
        currentQuality = quality
        if (::webView.isInitialized) {
            webView.evaluateJavascript("sendCommand('setQuality', '$quality');", null)
        }
        showHudTemporarily()
    }

    private fun loadCurrentVideo() {
        if (playlist.isEmpty()) return
        val currentVideo = playlist[currentIndex]

        tvTitle.text = currentVideo.title
        tvChannel.text = getString(R.string.video_player_meta, currentVideo.channel, currentIndex + 1, playlist.size)

        upNextOverlay.visibility = View.GONE
        autoAdvanceTimer?.cancel()

        val embedHtml = generateSandboxedHtml(currentVideo.youtubeId, currentQuality)
        webView.loadDataWithBaseURL("https://greenkidtv.app", embedHtml, "text/html", "UTF-8", null)
        showHudTemporarily(focusControls = !hudOverlay.isInTouchMode)
    }

    private fun generateSandboxedHtml(youtubeId: String, quality: String): String {
        val vqParam = if (quality != "default") "'vq': '$quality'," else ""
        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
                <style>
                    * { margin: 0; padding: 0; box-sizing: border-box; background: #000; overflow: hidden; pointer-events: none; }
                    html, body, #player { width: 100vw; height: 100vh; }
                </style>
            </head>
            <body>
                <div id="player"></div>
                <script>
                    var tag = document.createElement('script');
                    tag.src = "https://www.youtube.com/iframe_api";
                    var firstScriptTag = document.getElementsByTagName('script')[0];
                    firstScriptTag.parentNode.insertBefore(tag, firstScriptTag);

                    var player;
                    function onYouTubeIframeAPIReady() {
                        player = new YT.Player('player', {
                            videoId: '$youtubeId',
                            playerVars: {
                                'autoplay': 1,
                                'controls': 0,
                                'disablekb': 1,
                                'fs': 0,
                                'modestbranding': 1,
                                'rel': 0,
                                'iv_load_policy': 3,
                                'playsinline': 1,
                                $vqParam
                                host: 'https://www.youtube-nocookie.com',
                                'origin': 'https://greenkidtv.app'
                            },
                            events: {
                                'onReady': onPlayerReady,
                                'onStateChange': onPlayerStateChange
                            }
                        });
                    }

                    function onPlayerReady(event) {
                        event.target.playVideo();
                        if (typeof event.target.getAvailableQualityLevels === 'function') {
                            var levels = event.target.getAvailableQualityLevels();
                            if (window.AndroidKidShield) {
                                window.AndroidKidShield.onQualitiesReady(JSON.stringify(levels));
                            }
                        }
                    }

                    function onPlayerStateChange(event) {
                        if (window.AndroidKidShield) {
                            window.AndroidKidShield.onStateChanged(event.data);
                        }
                    }

                    function sendCommand(cmd, arg) {
                        if (!player) return;
                        if (cmd === 'play') player.playVideo();
                        if (cmd === 'pause') player.pauseVideo();
                        if (cmd === 'seekRelative') {
                            var cur = player.getCurrentTime() || 0;
                            player.seekTo(cur + arg, true);
                        }
                        if (cmd === 'setQuality') {
                            player.setPlaybackQuality(arg);
                        }
                    }
                </script>
            </body>
            </html>
        """.trimIndent()
    }

    fun playNextApprovedVideo() {
        if (playlist.isEmpty()) return
        currentIndex = (currentIndex + 1) % playlist.size
        loadCurrentVideo()
    }

    fun playPreviousApprovedVideo() {
        if (playlist.isEmpty()) return
        currentIndex = if (currentIndex - 1 < 0) playlist.size - 1 else currentIndex - 1
        loadCurrentVideo()
    }

    fun togglePlayPause() {
        if (!::webView.isInitialized) return
        if (isPlaying) {
            webView.evaluateJavascript("sendCommand('pause');", null)
            isPlaying = false
        } else {
            webView.evaluateJavascript("sendCommand('play');", null)
            isPlaying = true
        }
        showHudTemporarily()
    }

    fun seekRelative(seconds: Int) {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript("sendCommand('seekRelative', $seconds);", null)
        showHudTemporarily()
    }

    private fun showHudTemporarily(focusControls: Boolean = false) {
        hudOverlay.visibility = View.VISIBLE
        isHudVisible = true
        if (focusControls) {
            val existing = hudOverlay.findFocus()
            if (existing == null || existing === hudOverlay || existing.visibility != View.VISIBLE) {
                btnPlayPause.requestFocus()
            }
        }
        scheduleHideHud()
    }

    private fun scheduleHideHud() {
        hideHudHandler.removeCallbacks(hideHudRunnable)
        hideHudHandler.postDelayed(hideHudRunnable, 4500)
    }

    private fun hideHud() {
        hudOverlay.visibility = View.GONE
        isHudVisible = false
    }

    private fun isNavigationKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> true
        else -> false
    }

    private fun consumeKey(event: KeyEvent): Boolean {
        swallowedKeyCode = event.keyCode
        return true
    }

    /**
     * TV remote handling using standard Android focus navigation (no virtual cursor):
     * - HUD hidden: the first D-pad press only reveals the HUD and focuses Play/Pause.
     * - HUD visible: D-pad moves focus between HUD buttons, OK clicks the focused one.
     * - Media keys always act directly. Back hides the HUD first (TV), then exits.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode

        if (event.action == KeyEvent.ACTION_UP) {
            if (keyCode == swallowedKeyCode) {
                swallowedKeyCode = KeyEvent.KEYCODE_UNKNOWN
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)

        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                togglePlayPause()
                return consumeKey(event)
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (!isPlaying) togglePlayPause() else showHudTemporarily()
                return consumeKey(event)
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (isPlaying) togglePlayPause() else showHudTemporarily()
                return consumeKey(event)
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                seekRelative(10)
                return consumeKey(event)
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                seekRelative(-10)
                return consumeKey(event)
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (event.repeatCount == 0) playNextApprovedVideo()
                return consumeKey(event)
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (event.repeatCount == 0) playPreviousApprovedVideo()
                return consumeKey(event)
            }
            KeyEvent.KEYCODE_BACK -> {
                if (event.repeatCount == 0) {
                    if (isHudVisible) hideHud() else finish()
                }
                return consumeKey(event)
            }
        }

        if (isNavigationKey(keyCode)) {
            val upNextVisible = upNextOverlay.visibility == View.VISIBLE

            if (!isHudVisible && !upNextVisible) {
                // Wake up the controls without triggering any action
                showHudTemporarily(focusControls = true)
                return consumeKey(event)
            }

            if (isHudVisible) scheduleHideHud()

            val focused = currentFocus
            if (focused == null || !focused.isShown || focused === hudOverlay || focused === upNextOverlay) {
                // Nothing focused yet: give focus to the most relevant control first
                if (upNextVisible) skipButton.requestFocus() else btnPlayPause.requestFocus()
                return consumeKey(event)
            }
        }

        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        autoAdvanceTimer?.cancel()
        hideHudHandler.removeCallbacks(hideHudRunnable)
        hideHudHandler.removeCallbacks(qualityDialogRunnable)
        timerCheckHandler.removeCallbacks(timerCheckRunnable)
        try {
            if (::rootLayout.isInitialized && ::webView.isInitialized) {
                rootLayout.removeView(webView)
            }
            if (::webView.isInitialized) {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.clearHistory()
                webView.removeAllViews()
                webView.destroy()
            }
        } catch (_: Exception) {}
    }

    inner class YouTubeInterface {
        @Volatile
        var availableQualities: Array<String> = arrayOf("default")

        @JavascriptInterface
        fun onQualitiesReady(jsonLevels: String) {
            try {
                val jsonArray = JSONArray(jsonLevels)
                val list = mutableListOf<String>()
                for (i in 0 until jsonArray.length()) {
                    list.add(jsonArray.getString(i))
                }
                if (list.isNotEmpty()) {
                    availableQualities = list.toTypedArray()
                }
            } catch (_: Exception) {
                // Ignore parsing errors
            }
        }

        @JavascriptInterface
        fun onStateChanged(state: Int) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (state) {
                    0 -> { // Ended -> Auto advance strictly from approved list
                        isPlaying = false
                        showUpNextAutoAdvance()
                    }
                    1 -> { // Playing
                        isPlaying = true
                        upNextOverlay.visibility = View.GONE
                    }
                    2 -> { // Paused
                        isPlaying = false
                    }
                }
            }
        }
    }

    private fun showUpNextAutoAdvance() {
        if (playlist.isEmpty() || isFinishing || isDestroyed) return
        val nextIndex = (currentIndex + 1) % playlist.size
        val nextVideo = playlist[nextIndex]
        tvNextTitle.text = nextVideo.title
        upNextOverlay.visibility = View.VISIBLE
        if (!upNextOverlay.isInTouchMode) skipButton.requestFocus()

        autoAdvanceTimer?.cancel()
        autoAdvanceTimer = object : CountDownTimer(5000, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                val sec = millisUntilFinished / 1000
                tvNextCountdown.text = getString(R.string.up_next_countdown, sec.toInt())
            }

            override fun onFinish() {
                upNextOverlay.visibility = View.GONE
                playNextApprovedVideo()
            }
        }.start()
    }

    private fun createButtonDrawable(normalColor: String, focusedColor: String): android.graphics.drawable.StateListDrawable {
        val normal = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 12f
            setColor(android.graphics.Color.parseColor(normalColor))
        }
        val focused = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 12f
            setColor(android.graphics.Color.parseColor(focusedColor))
            setStroke(3, android.graphics.Color.WHITE)
        }

        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }
}
