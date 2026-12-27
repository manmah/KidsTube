package com.greenkidtv.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.graphics.toColorInt
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.greenkidtv.app.data.FeedRepository
import com.greenkidtv.app.data.ParentalControlManager
import com.greenkidtv.app.model.CategorySection
import com.greenkidtv.app.model.TvFeed
import com.greenkidtv.app.model.VideoItem
import com.greenkidtv.app.player.PlayerActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private lateinit var repository: FeedRepository
    private lateinit var parentalManager: ParentalControlManager

    private var currentFeed: TvFeed? = null

    private lateinit var rootScroll: ScrollView
    private lateinit var loadingBar: ProgressBar
    private lateinit var btnLanguage: Button
    private lateinit var btnRefresh: Button
    private lateinit var btnAbout: Button
    private lateinit var tvTimerDisplay: TextView
    private lateinit var btnParental: Button
    private lateinit var categoriesContainer: LinearLayout

    private val thumbnailCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8L).coerceIn(4L * 1024 * 1024, 12L * 1024 * 1024).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val thumbnailSemaphore = Semaphore(3)
    private val thumbnailJob = SupervisorJob()
    private val thumbnailScope = CoroutineScope(Dispatchers.IO + thumbnailJob)
    private val pendingThumbnailViews = mutableListOf<Pair<ImageView, String>>()
    private val requestedThumbnailUrls = mutableSetOf<String>()
    private val scrollCheckRunnable = Runnable { loadVisibleThumbnails() }
    private var focusFirstCardAfterRender = true

    private val timerUpdateHandler = Handler(Looper.getMainLooper())
    private val timerUpdateRunnable = object : Runnable {
        override fun run() {
            updateTimerDisplay()
            timerUpdateHandler.postDelayed(this, 10000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        repository = FeedRepository(this)
        parentalManager = ParentalControlManager(this)

        applyLocale()
        super.onCreate(savedInstanceState)

        // TV screen awake & fullscreen
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        setupUI()
        loadFeed(forceNetwork = true)
    }

    override fun onResume() {
        super.onResume()
        updateTimerDisplay()
        timerUpdateHandler.post(timerUpdateRunnable)
    }

    override fun onPause() {
        super.onPause()
        timerUpdateHandler.removeCallbacks(timerUpdateRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        timerUpdateHandler.removeCallbacks(timerUpdateRunnable)
        timerUpdateHandler.removeCallbacks(scrollCheckRunnable)
        thumbnailJob.cancel()
        pendingThumbnailViews.clear()
        requestedThumbnailUrls.clear()
        thumbnailCache.evictAll()
    }

    private fun applyLocale() {
        val lang = parentalManager.getLanguage()
        val locale = java.util.Locale.forLanguageTag(lang)
        java.util.Locale.setDefault(locale)
        val config = resources.configuration
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        @Suppress("DEPRECATION")
        resources.updateConfiguration(config, resources.displayMetrics)
    }

    private fun setupUI() {
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor("#090D16".toColorInt())
            setPadding(40, 24, 40, 40)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Header Navigation Bar
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 24)
        }

        val logoText = TextView(this).apply {
            text = getString(R.string.app_header)
            textSize = 22f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        navBar.addView(logoText)

        // Language Switcher Button (🌐 English / 🌐 العربية)
        btnLanguage = Button(this).apply {
            text = getString(R.string.lang_switch)
            textSize = 12f
            setTextColor(Color.WHITE)
            background = createFocusableButtonDrawable("#3B82F6")
            setOnClickListener {
                val newLang = if (parentalManager.isArabic()) "en" else "ar"
                parentalManager.setLanguage(newLang)
                recreate()
            }
        }
        val langParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(0, 0, 12, 0)
        }
        btnLanguage.layoutParams = langParams
        navBar.addView(btnLanguage)

        btnRefresh = Button(this).apply {
            text = getString(R.string.feed_refresh)
            textSize = 12f
            setTextColor(Color.WHITE)
            background = createFocusableButtonDrawable("#10B981")
            setOnClickListener {
                if (currentFeed != null) {
                    renderFeed(currentFeed)
                } else {
                    loadFeed(forceNetwork = false)
                }
            }
        }
        val refreshParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(0, 0, 12, 0)
        }
        btnRefresh.layoutParams = refreshParams
        navBar.addView(btnRefresh)

        btnAbout = Button(this).apply {
            text = getString(R.string.about_button)
            textSize = 12f
            setTextColor(Color.WHITE)
            background = createFocusableButtonDrawable("#3B82F6")
            setOnClickListener { showAboutDialog() }
        }
        val aboutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(0, 0, 12, 0)
        }
        btnAbout.layoutParams = aboutParams
        navBar.addView(btnAbout)

        // Timer Remaining Display Badge
        tvTimerDisplay = TextView(this).apply {
            textSize = 12f
            setTextColor("#FBBF24".toColorInt())
            setTypeface(null, Typeface.BOLD)
            setPadding(20, 12, 20, 12)
            background = createFocusableButtonDrawable("#1E293B")
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setOnClickListener { showParentalGateDialog() }
        }
        val timerParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(0, 0, 12, 0)
        }
        tvTimerDisplay.layoutParams = timerParams
        navBar.addView(tvTimerDisplay)

        btnParental = Button(this).apply {
            text = getString(R.string.parental_control)
            textSize = 12f
            setTextColor(Color.WHITE)
            background = createFocusableButtonDrawable("#10B981")
            setOnClickListener { showParentalGateDialog() }
        }
        navBar.addView(btnParental)

        rootLayout.addView(navBar)

        // Loading Bar
        loadingBar = ProgressBar(this).apply {
            DrawableCompat.setTint(indeterminateDrawable, "#10B981".toColorInt())
        }
        rootLayout.addView(loadingBar)

        // Scrollable Main Section
        rootScroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setOnScrollChangeListener { _, _, _, _, _ ->
                scheduleVisibleThumbnailCheck()
            }
        }

        val scrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Category Rows Container
        categoriesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 10, 0, 40)
        }
        scrollContent.addView(categoriesContainer)

        rootScroll.addView(scrollContent)
        rootLayout.addView(rootScroll)

        setContentView(rootLayout)
        updateTimerDisplay()
    }

    private fun updateTimerDisplay() {
        if (!::tvTimerDisplay.isInitialized) return
        val limitMins = parentalManager.getWatchTimeLimitMins()
        if (limitMins <= 0) {
            tvTimerDisplay.text = getString(R.string.main_timer_unlimited)
            tvTimerDisplay.setTextColor("#34D399".toColorInt())
        } else if (parentalManager.isTimeUp()) {
            tvTimerDisplay.text = getString(R.string.main_timer_expired)
            tvTimerDisplay.setTextColor("#EF4444".toColorInt())
        } else {
            val remainingMillis = parentalManager.getRemainingTimeMillis()
            val remainingMins = ((remainingMillis + 59999) / (1000 * 60)).toInt()
            tvTimerDisplay.text = getString(R.string.main_timer_remaining, remainingMins)
            tvTimerDisplay.setTextColor("#FBBF24".toColorInt())
        }
    }

    private fun loadFeed(forceNetwork: Boolean) {
        if (isFinishing || isDestroyed) return
        try {
            loadingBar.visibility = View.VISIBLE
        } catch (_: Exception) {}

        lifecycleScope.launch {
            try {
                val result = repository.getFeed(forceNetwork = forceNetwork)
                if (isFinishing || isDestroyed) return@launch

                try {
                    loadingBar.visibility = View.GONE
                } catch (_: Exception) {}

                if (result.isSuccess) {
                    val feed = result.getOrNull()
                    currentFeed = feed
                    renderFeed(feed)
                } else {
                    Toast.makeText(this@MainActivity, getString(R.string.toast_network_error), Toast.LENGTH_SHORT).show()
                    val fallback = repository.getFeed(forceNetwork = false).getOrNull()
                    renderFeed(fallback)
                }
            } catch (_: Exception) {
                if (!isFinishing && !isDestroyed) {
                    try {
                        loadingBar.visibility = View.GONE
                    } catch (_: Exception) {}
                    Toast.makeText(this@MainActivity, getString(R.string.toast_network_error), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun renderFeed(feed: TvFeed?) {
        if (isFinishing || isDestroyed) return
        if (feed == null || feed.categories.isEmpty()) return

        try {
            currentFocus?.clearFocus()
        } catch (_: Exception) {}

        // Cancel any in-flight thumbnail downloads from the previous render
        thumbnailJob.cancelChildren()
        pendingThumbnailViews.clear()
        requestedThumbnailUrls.clear()
        timerUpdateHandler.removeCallbacks(scrollCheckRunnable)

        categoriesContainer.removeAllViews()

        // Gather all videos across all categories
        val allVideos = mutableListOf<VideoItem>()
        feed.categories.forEach { cat ->
            allVideos.addAll(cat.videos)
        }
        val distinctVideos = allVideos.distinctBy { it.youtubeId }

        // 1. First Row: Random Mix of Videos (shuffled each time the app opens)
        val randomVideos = distinctVideos.shuffled(Random(System.currentTimeMillis())).take(12)
        val randomCategory = CategorySection(
            id = "random-mix",
            title = getString(R.string.random_category_title),
            description = getString(R.string.random_category_desc),
            videos = randomVideos
        )

        val displayCategories = mutableListOf<CategorySection>()
        if (randomVideos.isNotEmpty()) displayCategories.add(randomCategory)
        displayCategories.addAll(feed.categories)

        // Build Category Rails
        for ((_, title, description, videos) in displayCategories) {
            if (videos.isEmpty()) continue

            val catHeader = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 24, 0, 12)
            }

            val catTitle = TextView(this).apply {
                text = title
                textSize = 18f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
            }
            catHeader.addView(catTitle)

            description?.let { desc ->
                if (desc.isNotBlank()) {
                    val catDesc = TextView(this).apply {
                        text = desc
                        textSize = 12f
                        setTextColor("#94A3B8".toColorInt())
                    }
                    catHeader.addView(catDesc)
                }
            }

            categoriesContainer.addView(catHeader)

            // Horizontal Scroll Rail
            val horizontalScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isFillViewport = true
                setOnScrollChangeListener { _, _, _, _, _ ->
                    scheduleVisibleThumbnailCheck()
                }
            }

            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 4, 0, 8)
            }

            for ((index, video) in videos.withIndex()) {
                val card = createVideoCard(video, videos, index)
                rowLayout.addView(card)
            }

            horizontalScroll.addView(rowLayout)
            categoriesContainer.addView(horizontalScroll)
        }

        // Load thumbnails for visible cards after layout completes, and restore focus on TV
        categoriesContainer.post {
            if (isFinishing || isDestroyed) return@post
            loadVisibleThumbnails()
            if (focusFirstCardAfterRender && !categoriesContainer.isInTouchMode && currentFocus == null) {
                focusFirstCardAfterRender = false
                findFirstCard()?.requestFocus()
            }
        }
    }

    private fun findFirstCard(): View? {
        for (i in 0 until categoriesContainer.childCount) {
            val child = categoriesContainer.getChildAt(i)
            if (child is HorizontalScrollView && child.childCount > 0) {
                val row = child.getChildAt(0) as? ViewGroup
                if (row != null && row.childCount > 0) {
                    return row.getChildAt(0)
                }
            }
        }
        return null
    }

    private fun createVideoCard(video: VideoItem, categoryList: List<VideoItem>, index: Int): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createFocusableCardDrawable()
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setPadding(16, 16, 16, 16)
        }

        val cardParams = LinearLayout.LayoutParams(360, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, 0, 20, 0)
        }
        card.layoutParams = cardParams

        // Thumbnail FrameLayout with overlay Hide button
        val frameLayout = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                200
            )
            background = createRoundedDrawable()
        }

        val thumbnailView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        frameLayout.addView(thumbnailView)

        // Register thumbnail for lazy loading when visible or focused
        val thumbnailUrl = video.getResolvedThumbnail()
        thumbnailView.tag = thumbnailUrl
        val cachedThumb = thumbnailCache.get(thumbnailUrl)
        if (cachedThumb != null) {
            thumbnailView.setImageBitmap(cachedThumb)
        } else {
            pendingThumbnailViews.add(thumbnailView to thumbnailUrl)
        }

        // Hide / Lock button on card
        val hideButton = TextView(this).apply {
            text = getString(R.string.hide_video)
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor("#CCEF4444".toColorInt()) // Red badge
            setPadding(20, 10, 20, 10)
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { v ->
                v.isPressed = false
                showParentalGateForHiding(video)
            }
        }
        val hideParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            setMargins(8, 8, 8, 8)
        }
        hideButton.layoutParams = hideParams
        frameLayout.addView(hideButton)

        card.addView(frameLayout)

        val titleView = TextView(this).apply {
            text = video.title
            textSize = 14f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            setPadding(0, 8, 0, 4)
        }
        card.addView(titleView)

        val channelView = TextView(this).apply {
            text = getString(R.string.video_meta, video.channel, video.duration)
            textSize = 12f
            setTextColor("#94A3B8".toColorInt())
        }
        card.addView(channelView)

        // TV Remote Focus Events
        card.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                card.scaleX = 1.05f
                card.scaleY = 1.05f
                card.elevation = 12f
                loadThumbnailAsync(thumbnailView, thumbnailUrl)
                scheduleVisibleThumbnailCheck()
            } else {
                card.scaleX = 1.0f
                card.scaleY = 1.0f
                card.elevation = 0f
            }
        }

        // On Click / Remote Enter: Launch Player with Category Playlist
        card.setOnClickListener {
            if (parentalManager.isTimeUp()) {
                showTimeUpDialog()
            } else {
                PlayerActivity.launch(this, categoryList, index)
            }
        }

        // On Long Click / Long Press OK on TV Remote: Hide video
        card.setOnLongClickListener {
            showParentalGateForHiding(video)
            true
        }

        return card
    }

    private fun scheduleVisibleThumbnailCheck() {
        timerUpdateHandler.removeCallbacks(scrollCheckRunnable)
        timerUpdateHandler.postDelayed(scrollCheckRunnable, 120)
    }

    private fun loadVisibleThumbnails() {
        if (isFinishing || isDestroyed || pendingThumbnailViews.isEmpty()) return

        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val preloadX = screenW / 2
        val preloadY = screenH / 2
        val location = IntArray(2)

        val iterator = pendingThumbnailViews.iterator()
        while (iterator.hasNext()) {
            val (imageView, url) = iterator.next()
            if (imageView.tag != url || !imageView.isAttachedToWindow) {
                continue
            }
            val cached = thumbnailCache.get(url)
            if (cached != null) {
                imageView.setImageBitmap(cached)
                iterator.remove()
                continue
            }
            imageView.getLocationOnScreen(location)
            val x = location[0]
            val y = location[1]
            val isNearViewport = x + imageView.width >= -preloadX && x <= screenW + preloadX &&
                y + imageView.height >= -preloadY && y <= screenH + preloadY
            if (isNearViewport) {
                loadThumbnailAsync(imageView, url)
            }
        }
    }

    private fun loadThumbnailAsync(imageView: ImageView, url: String) {
        if (url.isBlank()) return
        val cached = thumbnailCache.get(url)
        if (cached != null) {
            if (imageView.tag == url) {
                imageView.setImageBitmap(cached)
            }
            pendingThumbnailViews.removeAll { it.first === imageView }
            return
        }

        // Prevent duplicate concurrent requests for the same URL;
        // other cards sharing this URL remain in pendingThumbnailViews and get updated on completion.
        synchronized(requestedThumbnailUrls) {
            if (!requestedThumbnailUrls.add(url)) return
        }

        thumbnailScope.launch {
            var conn: HttpURLConnection? = null
            try {
                thumbnailSemaphore.withPermit {
                    if (isFinishing || isDestroyed) return@withPermit

                    // Re-check cache in case another call finished while waiting
                    val alreadyCached = thumbnailCache.get(url)
                    if (alreadyCached != null) {
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) {
                                updateOtherCardsWithUrl(url, alreadyCached)
                            }
                        }
                        return@withPermit
                    }

                    conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5000
                        readTimeout = 5000
                    }
                    val bytes = conn!!.inputStream.use { it.readBytes() }

                    val options = BitmapFactory.Options().apply {
                        inJustDecodeBounds = true
                    }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)

                    options.inSampleSize = calculateInSampleSize(options, 360, 200)
                    options.inPreferredConfig = Bitmap.Config.RGB_565
                    options.inJustDecodeBounds = false

                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    if (bitmap != null) {
                        thumbnailCache.put(url, bitmap)
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) {
                                if (imageView.tag == url) {
                                    imageView.setImageBitmap(bitmap)
                                }
                                updateOtherCardsWithUrl(url, bitmap)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Fallback to placeholder color
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {}
                synchronized(requestedThumbnailUrls) {
                    requestedThumbnailUrls.remove(url)
                }
            }
        }
    }

    private fun updateOtherCardsWithUrl(url: String, bitmap: Bitmap) {
        val iterator = pendingThumbnailViews.iterator()
        while (iterator.hasNext()) {
            val (view, viewUrl) = iterator.next()
            if (viewUrl == url) {
                if (view.tag == url && view.isAttachedToWindow) {
                    view.setImageBitmap(bitmap)
                }
                iterator.remove()
            }
        }
    }

    private fun calculateInSampleSize(options: android.graphics.BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
        val (height: Int, width: Int) = options.run { outHeight to outWidth }
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight: Int = height / 2
            val halfWidth: Int = width / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    private fun showParentalGateDialog() {
        val num1 = Random.nextInt(3, 9)
        val num2 = Random.nextInt(3, 9)
        val answer = num1 * num2

        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "?"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            requestFocus()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.parental_gate_title))
            .setMessage(getString(R.string.parental_gate_msg, num1, num2))
            .setView(input)
            .setPositiveButton(getString(R.string.confirm)) { _, _ ->
                val entered = input.text.toString().trim()
                if (entered == answer.toString()) {
                    showParentalSettingsMenu()
                } else {
                    Toast.makeText(this, getString(R.string.toast_wrong_answer), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .create()

        dialog.setOnShowListener {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(input, 0)
        }
        dialog.show()
    }

    private fun showParentalSettingsMenu() {
        val options = arrayOf(
            getString(R.string.parental_option_timer),
            getString(R.string.parental_option_hidden)
        )

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.parental_settings_title))
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showWatchTimerDialog()
                    1 -> showParentalSettings()
                }
            }
            .setNegativeButton(getString(R.string.close), null)
            .show()
    }

    private fun showWatchTimerDialog() {
        val limitMins = parentalManager.getWatchTimeLimitMins()
        val remainingMillis = parentalManager.getRemainingTimeMillis()
        val remainingMins = ((remainingMillis + 59999) / (1000 * 60)).toInt()

        val statusText = when {
            limitMins <= 0 -> getString(R.string.timer_status_unlimited)
            parentalManager.isTimeUp() -> getString(R.string.timer_status_time_up)
            else -> getString(R.string.timer_status_active, remainingMins)
        }

        val timerOptions = arrayOf(
            getString(R.string.timer_option_off),
            getString(R.string.timer_option_15),
            getString(R.string.timer_option_30),
            getString(R.string.timer_option_45),
            getString(R.string.timer_option_60)
        )
        val minutesValues = intArrayOf(0, 15, 30, 45, 60)

        AlertDialog.Builder(this)
            .setTitle("${getString(R.string.timer_setting_title)}\n($statusText)")
            .setItems(timerOptions) { _, which ->
                val chosenMins = minutesValues[which]
                parentalManager.setWatchTimeLimit(chosenMins)
                updateTimerDisplay()
                val msg = if (chosenMins > 0) {
                    getString(R.string.timer_status_active, chosenMins)
                } else {
                    getString(R.string.timer_status_unlimited)
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(getString(R.string.close), null)
            .show()
    }

    private fun showTimeUpDialog() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.time_up_title))
            .setMessage(getString(R.string.time_up_msg))
            .setPositiveButton(getString(R.string.parental_control)) { _, _ ->
                showParentalGateDialog()
            }
            .setNegativeButton(getString(R.string.close), null)
            .show()
    }

    private fun showParentalGateForHiding(video: VideoItem) {
        val num1 = Random.nextInt(3, 9)
        val num2 = Random.nextInt(3, 9)
        val answer = num1 * num2

        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "?"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            requestFocus()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.parental_gate_hide_title))
            .setMessage(getString(R.string.parental_gate_hide_msg, num1, num2))
            .setView(input)
            .setPositiveButton(getString(R.string.hide_video)) { _, _ ->
                val entered = input.text.toString().trim()
                if (entered == answer.toString()) {
                    parentalManager.blockVideo(video.id)
                    parentalManager.blockVideo(video.youtubeId)
                    loadFeed(forceNetwork = false)
                    Toast.makeText(this, getString(R.string.toast_video_hidden), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, getString(R.string.toast_wrong_answer), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .create()

        dialog.setOnShowListener {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(input, 0)
        }
        dialog.show()
    }

    private fun showAboutDialog() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.about_title))
            .setMessage(getString(R.string.about_content))
            .setPositiveButton(getString(R.string.confirm), null)
            .setNeutralButton("✉️ Send Email") { _, _ ->
                val intent = Intent(Intent.ACTION_SENDTO).apply {
                    data = "mailto:mah.ismaail@gmail.com".toUri()
                    putExtra(Intent.EXTRA_SUBJECT, "GreenKidTV - Video Request / Feedback")
                }
                try {
                    startActivity(Intent.createChooser(intent, getString(R.string.email_intent_chooser)))
                } catch (_: Exception) {
                    Toast.makeText(this, "mah.ismaail@gmail.com", Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    private fun showParentalSettings() {
        lifecycleScope.launch {
            val result = repository.getUnfilteredFeed()
            if (isFinishing || isDestroyed) return@launch
            val unfilteredFeed = result.getOrNull()
            if (unfilteredFeed == null || unfilteredFeed.categories.isEmpty()) {
                Toast.makeText(this@MainActivity, "تعذر تحميل قائمة الفيديوهات", Toast.LENGTH_SHORT).show()
                return@launch
            }

            val allVideos = mutableListOf<VideoItem>()
            unfilteredFeed.categories.forEach { cat ->
                allVideos.addAll(cat.videos)
            }

            val blockedIds = parentalManager.getBlockedVideoIds()
            val hiddenVideos = allVideos.filter { blockedIds.contains(it.id) || blockedIds.contains(it.youtubeId) }

            if (hiddenVideos.isEmpty()) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(getString(R.string.hidden_videos_title))
                    .setMessage(getString(R.string.no_hidden_videos_msg))
                    .setPositiveButton(getString(R.string.confirm), null)
                    .show()
                return@launch
            }

            val videoTitles = hiddenVideos.map { "📺 ${it.title}" }.toTypedArray()

            AlertDialog.Builder(this@MainActivity)
                .setTitle(getString(R.string.hidden_videos_title))
                .setMultiChoiceItems(videoTitles, BooleanArray(hiddenVideos.size) { false }) { _, which, isChecked ->
                    if (isChecked) {
                        val vid = hiddenVideos[which]
                        parentalManager.unblockVideo(vid.id)
                        parentalManager.unblockVideo(vid.youtubeId)
                    }
                }
                .setPositiveButton(getString(R.string.restore_selected)) { _, _ ->
                    loadFeed(forceNetwork = false)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_videos_restored), Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(getString(R.string.close), null)
                .show()
        }
    }

    private fun createRoundedDrawable(): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 16f
            setColor("#1E293B".toColorInt())
            setStroke(2, "#334155".toColorInt())
        }
    }

    private fun createFocusableCardDrawable(): android.graphics.drawable.StateListDrawable {
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 18f
            setColor("#131C2E".toColorInt())
            setStroke(2, "#1E293B".toColorInt())
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 18f
            setColor("#1B2942".toColorInt())
            setStroke(4, "#10B981".toColorInt()) // Emerald glowing focus border
        }

        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_selected), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun createFocusableButtonDrawable(focusedColor: String): android.graphics.drawable.StateListDrawable {
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 12f
            setColor("#1E293B".toColorInt())
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 12f
            setColor(focusedColor.toColorInt())
            setStroke(3, Color.WHITE)
        }

        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }
}
