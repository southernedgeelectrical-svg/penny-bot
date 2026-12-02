package com.southernedge.seethrough

import android.content.SharedPreferences
import android.service.wallpaper.WallpaperService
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

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(false)
            Prefs.get(this@SeeThroughWallpaperService).registerOnSharedPreferenceChangeListener(this)
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            renderer?.release()
            renderer = FeedRenderer(this@SeeThroughWallpaperService, holder.surface)
            val f = holder.surfaceFrame
            renderer?.setSize(f.width(), f.height())
            if (visible) renderer?.setCameraOn(true)
        }

        // Called on rotation and when the Fold switches between cover and inner screen
        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            renderer?.setSize(width, height)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            // Re-read the size each time the wallpaper comes back (e.g. after folding/unfolding)
            val f = surfaceHolder.surfaceFrame
            if (f.width() > 0 && f.height() > 0) renderer?.setSize(f.width(), f.height())
            renderer?.setCameraOn(visible)
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            renderer?.release()
            renderer = null
            super.onSurfaceDestroyed(holder)
        }

        override fun onDestroy() {
            Prefs.get(this@SeeThroughWallpaperService).unregisterOnSharedPreferenceChangeListener(this)
            renderer?.release()
            renderer = null
            super.onDestroy()
        }

        override fun onSharedPreferenceChanged(p: SharedPreferences?, key: String?) {
            renderer?.refresh()
        }
    }
}
