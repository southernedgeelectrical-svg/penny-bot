package com.southernedge.seethrough

import android.content.Context
import android.content.SharedPreferences
import kotlin.math.max
import kotlin.math.min

/** Which Fold screen a surface belongs to, worked out from its shape. */
enum class Screen(val key: String, val label: String) {
    COVER("cover", "Cover screen"),
    INNER("inner", "Inner screen");

    companion object {
        /** The cover screen is tall and narrow (about 21:9); the inner screen is close to square. */
        fun forSize(w: Int, h: Int): Screen {
            if (w <= 0 || h <= 0) return COVER
            val ratio = max(w, h).toFloat() / min(w, h).toFloat()
            return if (ratio > 1.6f) COVER else INNER
        }
    }
}

/** Saved zoom / position for one screen. */
data class Profile(
    val zoom: Float = 1f,      // 1.0 = image just fills the screen
    val offsetX: Float = 0f,   // fraction of screen width, -0.5..0.5
    val offsetY: Float = 0f,   // fraction of screen height, -0.5..0.5
    val extraRotation: Int = 0 // 0, 90, 180, 270 - manual fix if the image comes out sideways
)

object Prefs {
    private const val FILE = "seethrough"
    const val KEY_BRIGHTNESS = "brightness" // 0.2..1.0
    const val KEY_FPS_CAP = "fps30"

    fun get(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun profile(ctx: Context, screen: Screen): Profile {
        val p = get(ctx)
        val k = screen.key
        return Profile(
            zoom = p.getFloat("${k}_zoom", 1f),
            offsetX = p.getFloat("${k}_ox", 0f),
            offsetY = p.getFloat("${k}_oy", 0f),
            extraRotation = p.getInt("${k}_rot", 0)
        )
    }

    fun saveProfile(ctx: Context, screen: Screen, pr: Profile) {
        val k = screen.key
        get(ctx).edit()
            .putFloat("${k}_zoom", pr.zoom)
            .putFloat("${k}_ox", pr.offsetX)
            .putFloat("${k}_oy", pr.offsetY)
            .putInt("${k}_rot", pr.extraRotation)
            .apply()
    }

    fun brightness(ctx: Context): Float = get(ctx).getFloat(KEY_BRIGHTNESS, 1f)
    fun fpsCap(ctx: Context): Boolean = get(ctx).getBoolean(KEY_FPS_CAP, true)
}
