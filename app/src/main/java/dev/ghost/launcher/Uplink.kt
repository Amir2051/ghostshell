package dev.ghost.launcher

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * How the tablet reaches the PC relay. Tries the Tailscale address first; if that can't connect
 * (for example the home internet is down), tries the PC's home-network address, which needs the
 * app's token. Whichever works is remembered for a minute, so later calls go straight there.
 */
object Uplink {

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE)
    fun primary(ctx: Context) = prefs(ctx).getString("server", BuildConfig.GHOST_SERVER)!!.trim()
    fun lan(ctx: Context) = prefs(ctx).getString("serverLan", BuildConfig.GHOST_LAN)!!.trim()
    fun configured(ctx: Context) = primary(ctx).isNotEmpty() || lan(ctx).isNotEmpty()

    @Volatile private var preferLan = false
    @Volatile private var preferUntil = 0L

    /** The address in use right now, for the terminal ("tailscale" or "home wi-fi"). */
    val route get() = if (preferLan && System.currentTimeMillis() < preferUntil) "home wi-fi" else "tailscale"

    /**
     * Opens a connection to [path] on the relay and connects it. [setup] sets the method,
     * timeouts and headers (it runs before connecting, and again for the fallback address).
     * Blocking: call from a background thread.
     */
    fun open(ctx: Context, path: String, connectMs: Int = 2500, setup: (HttpURLConnection) -> Unit): HttpURLConnection {
        val p = primary(ctx); val l = lan(ctx)
        val useLanFirst = preferLan && System.currentTimeMillis() < preferUntil
        val order = (if (useLanFirst) listOf(l to true, p to false) else listOf(p to false, l to true))
            .filter { it.first.isNotEmpty() }
        if (order.isEmpty()) throw IOException("no PC set up")
        var last: IOException? = null
        for ((host, isLan) in order) {
            val c = URL("http://$host$path").openConnection() as HttpURLConnection
            setup(c)
            c.connectTimeout = connectMs
            if (isLan) c.setRequestProperty("X-Ghost-Token", BuildConfig.GHOST_LAN_TOKEN)
            try {
                c.connect()
                preferLan = isLan
                preferUntil = System.currentTimeMillis() + 60_000
                return c
            } catch (e: IOException) {
                c.disconnect(); last = e
            }
        }
        throw last ?: IOException("PC unreachable")
    }
}
