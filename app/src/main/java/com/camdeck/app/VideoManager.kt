package com.camdeck.app

import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import org.json.JSONArray
import kotlin.math.roundToInt

/** One low-latency RTSP player per camera. Each draws into a TextureView that sits underneath
 *  the (transparent) control screen, exactly where the web layer says the picture should be.
 *  Switching cameras just moves views around, so it is instant — no reconnecting. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class VideoManager(private val ctx: Context, private val layer: FrameLayout) {
    private class Feed(val player: ExoPlayer, val view: TextureView, val url: String)
    private val feeds = HashMap<String, Feed>()
    private val main = Handler(Looper.getMainLooper())

    fun load(cams: Collection<CamCfg>) {
        val wanted = cams.filter { it.rtsp.isNotEmpty() }.associateBy { it.id }
        // drop feeds that were removed or changed
        for (id in feeds.keys.toList()) {
            val f = feeds[id]!!
            if (wanted[id]?.rtsp != f.url) { f.player.release(); layer.removeView(f.view); feeds.remove(id) }
        }
        for (c in wanted.values) if (c.id !in feeds) try { feeds[c.id] = create(c.rtsp) } catch (_: Exception) { }
    }

    private fun create(url: String): Feed {
        val view = TextureView(ctx)
        view.visibility = View.INVISIBLE
        layer.addView(view, FrameLayout.LayoutParams(16, 9))
        val player = ExoPlayer.Builder(ctx)
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(300, 1500, 150, 150).build())
            .build()
        player.volume = 0f
        player.setVideoTextureView(view)
        val source = RtspMediaSource.Factory().setForceUseRtpTcp(true).setTimeoutMs(4000).createMediaSource(MediaItem.fromUri(Uri.parse(url)))
        player.setMediaSource(source)
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                main.postDelayed({ try { player.setMediaSource(source); player.prepare(); player.play() } catch (_: Exception) { } }, 3000)
            }
        })
        player.playWhenReady = true
        player.prepare()
        return Feed(player, view, url)
    }

    /** rects come from the web layer in CSS pixels: [{id,x,y,w,h,cx,cy,cw,ch}] */
    fun layout(json: String) {
        val d = ctx.resources.displayMetrics.density
        val arr = try { JSONArray(json) } catch (e: Exception) { return }
        val shown = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val f = feeds[o.optString("id")] ?: continue
            shown.add(o.optString("id"))
            val x = (o.optDouble("x") * d).roundToInt(); val y = (o.optDouble("y") * d).roundToInt()
            val w = (o.optDouble("w") * d).roundToInt().coerceAtLeast(2); val h = (o.optDouble("h") * d).roundToInt().coerceAtLeast(2)
            val lp = FrameLayout.LayoutParams(w, h); lp.leftMargin = x; lp.topMargin = y
            f.view.layoutParams = lp
            val cx = (o.optDouble("cx") * d).roundToInt() - x; val cy = (o.optDouble("cy") * d).roundToInt() - y
            val cw = (o.optDouble("cw") * d).roundToInt(); val ch = (o.optDouble("ch") * d).roundToInt()
            f.view.clipBounds = Rect(cx, cy, cx + cw, cy + ch)
            f.view.visibility = View.VISIBLE
        }
        for ((id, f) in feeds) if (id !in shown) f.view.visibility = View.INVISIBLE
    }

    fun pause() { feeds.values.forEach { it.player.pause() } }
    fun resume() { feeds.values.forEach { if (it.player.playbackState == Player.STATE_IDLE) it.player.prepare(); it.player.play() } }
    fun releaseAll() { feeds.values.forEach { try { it.player.release() } catch (_: Exception) { }; layer.removeView(it.view) }; feeds.clear() }
}
