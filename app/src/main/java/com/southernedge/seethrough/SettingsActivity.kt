package com.southernedge.seethrough

import android.Manifest
import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Opens from the launcher icon. Shows the live camera full-screen, exactly as the
 * wallpaper will draw it, with controls to line it up for whichever screen
 * (cover or inner) the phone is on right now.
 */
class SettingsActivity : Activity() {

    private lateinit var preview: SurfaceView
    private lateinit var panel: LinearLayout
    private lateinit var title: TextView
    private lateinit var permButton: Button
    private lateinit var zoomBar: SeekBar
    private lateinit var xBar: SeekBar
    private lateinit var yBar: SeekBar
    private lateinit var brightBar: SeekBar
    private lateinit var fpsBox: CheckBox
    private lateinit var zoomLabel: TextView
    private lateinit var xLabel: TextView
    private lateinit var yLabel: TextView
    private lateinit var brightLabel: TextView

    private var renderer: FeedRenderer? = null
    private var screen = Screen.COVER
    private var resumed = false
    private var loading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        buildUi()
        hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updatePermissionButton()
        renderer?.setCameraOn(hasCamera())
    }

    override fun onPause() {
        resumed = false
        renderer?.setCameraOn(false) // free the camera for the wallpaper / other apps
        super.onPause()
    }

    override fun onDestroy() {
        renderer?.release()
        renderer = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemBars()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        updatePermissionButton()
        if (hasCamera()) renderer?.setCameraOn(resumed)
        else Toast.makeText(this, "Camera access is needed for the see-through effect.", Toast.LENGTH_LONG).show()
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        preview = SurfaceView(this)
        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                renderer?.release()
                renderer = FeedRenderer(this@SettingsActivity, h.surface)
                if (resumed && hasCamera()) renderer?.setCameraOn(true)
            }
            override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hgt: Int) {
                screen = Screen.forSize(w, hgt)
                renderer?.setSize(w, hgt)
                loadProfileIntoControls()
            }
            override fun surfaceDestroyed(h: SurfaceHolder) {
                renderer?.release()
                renderer = null
            }
        })
        // Pinch to size the picture, drag to move it, tap to bring the controls back
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val p = Prefs.profile(this@SettingsActivity, screen)
                val z = (p.zoom * d.scaleFactor).coerceIn(FeedRenderer.Z_MIN, FeedRenderer.Z_MAX)
                Prefs.saveProfile(this@SettingsActivity, screen, p.copy(zoom = z))
                loadProfileIntoControls(); renderer?.refresh()
                return true
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (panel.visibility != View.VISIBLE) panel.visibility = View.VISIBLE
                return true
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (pinch.isInProgress || e2.pointerCount > 1) return true
                val p = Prefs.profile(this@SettingsActivity, screen)
                val w = preview.width.coerceAtLeast(1).toFloat()
                val h = preview.height.coerceAtLeast(1).toFloat()
                val mx = renderer?.lastMaxX ?: 1f
                val my = renderer?.lastMaxY ?: 1f
                Prefs.saveProfile(this@SettingsActivity, screen, p.copy(
                    offsetX = (p.offsetX - dx / w).coerceIn(-mx, mx),
                    offsetY = (p.offsetY - dy / h).coerceIn(-my, my)
                ))
                loadProfileIntoControls(); renderer?.refresh()
                return true
            }
        })
        preview.setOnTouchListener { _, ev ->
            pinch.onTouchEvent(ev)
            taps.onTouchEvent(ev)
            true
        }
        root.addView(preview, FrameLayout.LayoutParams(MATCH, MATCH))

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(20))
            background = GradientDrawable().apply {
                setColor(Color.argb(200, 12, 16, 24))
                cornerRadii = floatArrayOf(dp(18f), dp(18f), dp(18f), dp(18f), 0f, 0f, 0f, 0f)
            }
        }

        title = text("", 18f, bold = true)
        panel.addView(title)
        panel.addView(text("Hold the phone where you normally hold it. Pinch the picture to size it and drag it to line it up with what's really behind the phone.", 13f).apply {
            setTextColor(Color.rgb(190, 200, 215)); setPadding(0, dp(2), 0, dp(8))
        })

        val row1 = row()
        permButton = button("Allow camera") {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
        row1.addView(permButton, weight())
        row1.addView(button("Set as wallpaper") { setAsWallpaper() }, weight())
        panel.addView(row1)

        zoomLabel = label(); panel.addView(zoomLabel)
        zoomBar = seek(575) { saveFromControls() }; panel.addView(zoomBar)
        xLabel = label(); panel.addView(xLabel)
        xBar = seek(100) { saveFromControls() }; panel.addView(xBar)
        yLabel = label(); panel.addView(yLabel)
        yBar = seek(100) { saveFromControls() }; panel.addView(yBar)
        brightLabel = label(); panel.addView(brightLabel)
        brightBar = seek(80) {
            Prefs.get(this).edit().putFloat(Prefs.KEY_BRIGHTNESS, (20 + brightBar.progress) / 100f).apply()
            updateLabels(); renderer?.refresh()
        }
        panel.addView(brightBar)

        fpsBox = CheckBox(this).apply {
            text = "Limit to 30 fps (saves battery)"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, on ->
                if (!loading) { Prefs.get(this@SettingsActivity).edit().putBoolean(Prefs.KEY_FPS_CAP, on).apply(); renderer?.refresh() }
            }
        }
        panel.addView(fpsBox)

        val row2 = row()
        row2.addView(button("Rotate 90°") {
            val p = Prefs.profile(this, screen)
            Prefs.saveProfile(this, screen, p.copy(extraRotation = (p.extraRotation + 90) % 360))
            renderer?.refresh()
        }, weight())
        row2.addView(button("Reset") {
            Prefs.saveProfile(this, screen, Profile())
            loadProfileIntoControls(); renderer?.refresh()
        }, weight())
        row2.addView(button("Hide controls") {
            panel.visibility = View.GONE
            Toast.makeText(this, "Tap the screen to bring the controls back.", Toast.LENGTH_SHORT).show()
        }, weight())
        panel.addView(row2)

        val scroll = ScrollView(this).apply { addView(panel) }
        root.addView(scroll, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply {
            // keep the panel to the lower part so most of the preview stays visible
        })
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val nav = insets.getInsets(WindowInsets.Type.systemBars())
            panel.setPadding(dp(16), dp(12), dp(16), dp(20) + nav.bottom)
            insets
        }
        setContentView(root)
        loadProfileIntoControls()
    }

    private fun loadProfileIntoControls() {
        if (!::zoomBar.isInitialized) return
        loading = true
        val p = Prefs.profile(this, screen)
        title.text = "Adjusting: ${screen.label}"
        zoomBar.progress = ((p.zoom * 100f) - 25f).roundToInt().coerceIn(0, 575)
        xBar.progress = ((p.offsetX * 50f) + 50f).roundToInt().coerceIn(0, 100)
        yBar.progress = ((p.offsetY * 50f) + 50f).roundToInt().coerceIn(0, 100)
        brightBar.progress = ((Prefs.brightness(this) * 100f) - 20f).roundToInt().coerceIn(0, 80)
        fpsBox.isChecked = Prefs.fpsCap(this)
        updateLabels()
        loading = false
    }

    private fun saveFromControls() {
        if (loading) return
        val old = Prefs.profile(this, screen)
        Prefs.saveProfile(this, screen, old.copy(
            zoom = (zoomBar.progress + 25) / 100f,
            offsetX = (xBar.progress - 50) / 50f,
            offsetY = (yBar.progress - 50) / 50f
        ))
        updateLabels()
        renderer?.refresh()
    }

    private fun updateLabels() {
        zoomLabel.text = "Zoom: ${zoomBar.progress + 25}%   (or pinch the picture)"
        xLabel.text = "Left / right: ${signed(xBar.progress - 50)}"
        yLabel.text = "Up / down: ${signed(yBar.progress - 50)}"
        brightLabel.text = "Brightness: ${brightBar.progress + 20}%"
    }

    private fun setAsWallpaper() {
        val cn = ComponentName(this, SeeThroughWallpaperService::class.java)
        try {
            startActivity(Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
                .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, cn))
        } catch (e: Exception) {
            try { startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)) }
            catch (e2: Exception) { Toast.makeText(this, "Couldn't open the wallpaper picker.", Toast.LENGTH_LONG).show() }
        }
    }

    private fun updatePermissionButton() {
        permButton.visibility = if (hasCamera()) View.GONE else View.VISIBLE
    }

    private fun hasCamera() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hideSystemBars() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    // ------------------------------------------------------------------ small helpers

    private fun text(s: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(Color.WHITE)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    private fun label() = text("", 14f).apply { setPadding(0, dp(8), 0, 0) }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    private fun weight() = LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(dp(3), dp(4), dp(3), dp(4)) }
    private fun button(s: String, onClick: () -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; setOnClickListener { onClick() }
    }
    private fun seek(max: Int, onChange: () -> Unit) = SeekBar(this).apply {
        this.max = max
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) onChange() }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }
    private fun signed(v: Int) = if (v > 0) "+$v%" else "$v%"
    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private fun dp(v: Float) = v * resources.displayMetrics.density

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
