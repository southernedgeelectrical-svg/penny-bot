package com.southernedge.seethrough

import android.content.SharedPreferences
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.Display
import android.view.SurfaceHolder

/**
 * The live wallpaper. The camera runs only while the wallpaper is on screen:
 * it stops when an app opens on top, when the screen turns off, or when the
 * wallpaper is hidden for any other reason.
 */
class SeeThroughWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = FeedEngine()

    inner class FeedEngine : Engine(), SharedPreferences.OnSharedPreferenceChangeListener {
        private var renderer: FeedRenderer? = null
        private var visible = false
        private val main = Handler(Looper.getMainLooper())
        private val displayManager by lazy { getSystemService(DisplayManager::class.java) }

        // Folding / unfolding changes the size of the phone's display. The wallpaper window
        // doesn't always follow on its own, so we size it to the display ourselves.
        private val displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == myDisplayId()) fitToDisplay()
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(false)
            Prefs.get(this@SeeThroughWallpaperService).registerOnSharedPreferenceChangeListener(this)
            displayManager?.registerDisplayListener(displayListener, main)
            fitToDisplay()
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            renderer?.release()
            renderer = FeedRenderer(this@SeeThroughWallpaperService, holder.surface)
            val f = holder.surfaceFrame
            renderer?.setSize(f.width(), f.height())
            if (visible) renderer?.setCameraOn(true)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            renderer?.setSize(width, height)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            if (visible) fitToDisplay()
            renderer?.setCameraOn(visible)
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            renderer?.release()
            renderer = null
            super.onSurfaceDestroyed(holder)
        }

        override fun onDestroy() {
            main.removeCallbacks(rebuild)
            displayManager?.unregisterDisplayListener(displayListener)
            Prefs.get(this@SeeThroughWallpaperService).unregisterOnSharedPreferenceChangeListener(this)
            renderer?.release()
            renderer = null
            super.onDestroy()
        }

        override fun onSharedPreferenceChanged(p: SharedPreferences?, key: String?) {
            renderer?.refresh()
        }

        private val rebuild = Runnable {
            val holder = surfaceHolder
            if (holder.surface?.isValid != true) return@Runnable
            renderer?.release()
            renderer = FeedRenderer(this@SeeThroughWallpaperService, holder.surface)
            val f = holder.surfaceFrame
            renderer?.setSize(f.width(), f.height())
            if (visible) renderer?.setCameraOn(true)
        }

        private fun myDisplayId(): Int = try {
            displayContext?.display?.displayId ?: Display.DEFAULT_DISPLAY
        } catch (e: Exception) { Display.DEFAULT_DISPLAY }

        /** Make the wallpaper surface exactly the size of the screen the phone is using now. */
        private fun fitToDisplay() {
            try {
                val d = displayManager?.getDisplay(myDisplayId()) ?: return
                val p = Point()
                @Suppress("DEPRECATION")
                d.getRealSize(p)
                if (p.x <= 0 || p.y <= 0) return
                val f = surfaceHolder.surfaceFrame
                if (f.width() != p.x || f.height() != p.y) {
                    Log.i("SeeThrough", "resize wallpaper ${f.width()}x${f.height()} -> ${p.x}x${p.y}")
                    surfaceHolder.setFixedSize(p.x, p.y) // makes the engine re-lay out its window
                    // Start drawing again on a fresh surface once the window has its new size
                    main.removeCallbacks(rebuild)
                    main.postDelayed(rebuild, 350)
                }
                renderer?.setSize(p.x, p.y)
            } catch (e: Exception) {
                Log.w("SeeThrough", "fitToDisplay failed", e)
            }
        }
    }
}
