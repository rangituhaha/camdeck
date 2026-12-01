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
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import org.json.JSONArray
import kotlin.math.roundToInt

/** One low-latency RTSP player per camera, drawn into a TextureView underneath the transparent
 *  control screen. If the video address doesn't work it automatically tries the usual Tail 2
 *  addresses (TCP and UDP) and reports which one works. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class VideoManager(
    private val ctx: Context,
    private val layer: FrameLayout,
    private val onStatus: (camId: String, status: String, detail: String) -> Unit,
    private val onWorkingUrl: (camId: String, url: String) -> Unit,
    private val preferred: (camId: String) -> String?
) {
    private data class Attempt(val url: String, val tcp: Boolean, val vlcUa: Boolean = false, val soft: Boolean = false)
    /** Prefer Android's own software decoders (slower but accept streams some hardware chips refuse). */
    private val softFirst = MediaCodecSelector { mime, secure, tunneling ->
        MediaCodecUtil.getDecoderInfos(mime, secure, tunneling).sortedBy { if (it.softwareOnly) 0 else 1 }
    }
    private val VLC_UA = "LibVLC/3.0.20 (LIVE555 Streaming Media v2016.11.28)"
    private val main = Handler(Looper.getMainLooper())

    private inner class Feed(val camId: String, val key: String, val attempts: MutableList<Attempt>, val view: TextureView) {
        var player: ExoPlayer? = null
        var idx = 0
        var playing = false
        var released = false
        val timeout = Runnable { if (!playing && !released) next("no picture after 9 s") }

        fun start() {
            if (released || attempts.isEmpty()) return
            val a = attempts[idx]
            playing = false
            if (idx == 0 && !jumped) { onStatus(camId, "reset", ""); if (!probed) { probed = true; probe() } }
            onStatus(camId, "trying", "Looking for video… ${label(a)} · ${idx + 1}/${attempts.size}")
            try { player?.release() } catch (_: Exception) { }
            val rf = DefaultRenderersFactory(ctx).setEnableDecoderFallback(true)
            if (a.soft) rf.setMediaCodecSelector(softFirst)
            val p = ExoPlayer.Builder(ctx, rf)
                .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(300, 1500, 150, 150).build())
                .build()
            player = p
            p.volume = 0f
            p.setVideoTextureView(view)
            val f = RtspMediaSource.Factory().setTimeoutMs(5000)
            if (a.tcp) f.setForceUseRtpTcp(true)
            if (a.vlcUa) f.setUserAgent(VLC_UA)
            p.setMediaSource(f.createMediaSource(MediaItem.fromUri(Uri.parse(a.url))))
            p.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (player !== p) return
                    var c: Throwable? = error.cause; var deepest: Throwable = error
                    while (c != null) { deepest = c; c = c.cause }
                    val fmt = p.videoFormat?.let { " · ${it.sampleMimeType} ${it.width}x${it.height}" } ?: ""
                    val why = (error.errorCodeName + " · " + deepest.javaClass.simpleName + ": " + (deepest.message ?: "") + fmt + (error.message?.let { " · $it" } ?: "")).take(220)
                    val decode = error.errorCode in 4000..4999
                    main.post {
                        if (player !== p) return@post
                        if (decode && !a.soft && attempts.none { it.url == a.url && it.soft }) {
                            attempts.add(idx + 1, Attempt(a.url, a.tcp, a.vlcUa, true))
                        }
                        next(why)
                    }
                }
                override fun onRenderedFirstFrame() {
                    if (player !== p || playing) return
                    playing = true; main.removeCallbacks(timeout)
                    onStatus(camId, "playing", a.url)
                    onWorkingUrl(camId, a.url)
                }
            })
            p.playWhenReady = true
            p.prepare()
            main.removeCallbacks(timeout); main.postDelayed(timeout, 7000)
        }

        fun next(why: String) {
            if (released) return
            val a = attempts.getOrNull(idx)
            if (a != null) onStatus(camId, "error", "${label(a)} → $why")
            idx++
            if (idx >= attempts.size) {
                idx = 0
                onStatus(camId, "failed", "No video yet (last error: $why). Check RTSP Mode is ON in Obsbot Start → More → Output. Retrying…")
                try { player?.release() } catch (_: Exception) { }
                player = null
                main.postDelayed({ if (!released) { probed = false; jumped = false; start() } }, 20000)
                return
            }
            start()
        }

        var probed = false
        /** Ask the camera's RTSP server directly (like VLC does) and report its exact reply. */
        fun probe() {
            val hosts = attempts.mapNotNull { try { Uri.parse(it.url) } catch (e: Exception) { null } }.map { (it.host ?: "") to (if (it.port > 0) it.port else 554) }.distinct()
            Thread {
                for ((host, port) in hosts) for (path in listOf("stream1", "stream2", "live", "stream0")) for (auth in listOf(false, true)) {
                    if (released) return@Thread
                    val url = "rtsp://$host:$port/$path"
                    val res = try {
                        java.net.Socket().use { sk ->
                            sk.connect(java.net.InetSocketAddress(host, port), 2500); sk.soTimeout = 2500
                            val req = StringBuilder("DESCRIBE $url RTSP/1.0\r\nCSeq: 2\r\nAccept: application/sdp\r\nUser-Agent: $VLC_UA\r\n")
                            if (auth) req.append("Authorization: Basic " + android.util.Base64.encodeToString("Admin:Admin".toByteArray(), android.util.Base64.NO_WRAP) + "\r\n")
                            req.append("\r\n")
                            sk.getOutputStream().write(req.toString().toByteArray())
                            val buf = ByteArray(1500); val n = sk.getInputStream().read(buf)
                            val txt = if (n > 0) String(buf, 0, n) else ""
                            val lines = txt.split("\r\n")
                            val first = lines.firstOrNull() ?: "(no reply)"
                            val extra = lines.filter { it.startsWith("Server", true) || it.startsWith("WWW-Auth", true) }.joinToString(" · ")
                            if (first.contains(" 200")) {
                                val good = if (auth) "rtsp://Admin:Admin@$host:$port/$path" else url
                                main.post { jumpTo(good) }
                            }
                            "$first ${if (extra.isNotEmpty()) "· $extra" else ""}".take(140)
                        }
                    } catch (e: Exception) { "${e.javaClass.simpleName}: ${e.message}".take(100) }
                    onStatus(camId, "error", "CHECK $url${if (auth) " +login" else ""} → $res")
                    if (port != 554 && res.startsWith("ConnectException")) break
                }
            }.start()
        }

        var jumped = false
        /** The direct check found an address the camera accepts: try it right now (TCP, then UDP). */
        fun jumpTo(url: String) {
            if (released || playing || jumped) return
            jumped = true
            attempts.removeAll { it.url == url && !it.vlcUa }
            attempts.add(0, Attempt(url, false)); attempts.add(0, Attempt(url, true))
            onStatus(camId, "error", "CHECK found working address → $url (trying it now)")
            idx = 0; start()
        }

        fun release() {
            released = true; main.removeCallbacks(timeout)
            try { player?.release() } catch (_: Exception) { }
            player = null; layer.removeView(view)
        }
    }

    private val feeds = HashMap<String, Feed>()
    @Volatile private var foundByProbe: String? = null
    private fun label(a: Attempt) = "${a.url.replace(Regex("//[^/@]+@"), "//login@")} (${if (a.tcp) "TCP" else "UDP"}${if (a.vlcUa) ", VLC-style" else ""}${if (a.soft) ", software decoder" else ""})"

    private fun attemptsFor(c: CamCfg): List<Attempt> {
        val urls = LinkedHashSet<String>()
        preferred(c.id)?.let { if (it.isNotBlank()) urls.add(it) }
        val r = c.rtsp.trim()
        if (r.startsWith("rtsp://", true)) urls.add(r) else if (r.isNotBlank()) urls.add("rtsp://" + r.removePrefix("//"))
        if (c.ip.isNotBlank()) {
            urls.add("rtsp://${c.ip}/stream2")
            urls.add("rtsp://${c.ip}:8554/live")
            urls.add("rtsp://${c.ip}/stream1")
            urls.add("rtsp://${c.ip}:554/live")
            urls.add("rtsp://${c.ip}:8554/stream1")
            urls.add("rtsp://${c.ip}/live")
        }
        val out = ArrayList<Attempt>()
        for (u in urls) { out.add(Attempt(u, true)); out.add(Attempt(u, false)) }
        if (c.ip.isNotBlank()) {
            // ways some cameras insist on: a VLC-style request, and the camera login in the address
            for (u in listOf("rtsp://${c.ip}/stream1", "rtsp://${c.ip}/stream2")) { out.add(Attempt(u, true, true)); out.add(Attempt(u, false, true)) }
            for (u in listOf("rtsp://Admin:Admin@${c.ip}/stream1", "rtsp://Admin:Admin@${c.ip}:554/live", "rtsp://${c.ip}/stream2", "rtsp://${c.ip}/stream0")) { out.add(Attempt(u, true)); out.add(Attempt(u, false)) }
        }
        return out.distinct()
    }

    fun load(cams: Collection<CamCfg>) {
        val wanted = cams.filter { it.ip.isNotBlank() || it.rtsp.isNotBlank() }.associateBy { it.id }
        for (id in feeds.keys.toList()) {
            val f = feeds[id]!!
            val c = wanted[id]
            if (c == null || "${c.ip}|${c.rtsp}" != f.key) { f.release(); feeds.remove(id) }
        }
        for (c in wanted.values) if (c.id !in feeds) try {
            val view = TextureView(ctx)
            view.visibility = View.INVISIBLE
            layer.addView(view, FrameLayout.LayoutParams(16, 9))
            val f = Feed(c.id, "${c.ip}|${c.rtsp}", attemptsFor(c).toMutableList(), view)
            feeds[c.id] = f
            f.start()
        } catch (_: Exception) { }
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

    fun pause() { feeds.values.forEach { it.player?.pause() } }
    fun resume() { feeds.values.forEach { val p = it.player ?: return@forEach; if (p.playbackState == Player.STATE_IDLE) p.prepare(); p.play() } }
    fun releaseAll() { feeds.values.forEach { it.release() }; feeds.clear() }
}
