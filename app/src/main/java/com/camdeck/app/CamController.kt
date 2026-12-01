package com.camdeck.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.tan

fun clampD(v: Double, a: Double, b: Double) = if (v < a) a else if (v > b) b else v
fun clampI(v: Int, a: Int, b: Int) = if (v < a) a else if (v > b) b else v

class CamCfg(val j: JSONObject) {
    val id: String = j.optString("id")
    val name: String = j.optString("name", "Camera")
    val color: String = j.optString("color", "#ff5a36")
    val ip: String = j.optString("ip").trim()
    val viscaPort: Int = j.optJSONObject("visca")?.optInt("port", 52381) ?: 52381
    val sonyFraming: Boolean = (j.optJSONObject("visca")?.optString("framing", "sony") ?: "sony") != "raw"
    val oscPort: Int = j.optInt("oscPort", 9000)
    val rtsp: String = j.optString("rtsp").trim()
    val zoomMax: Int = j.optInt("zoomMax", 16384)
    val maxMag: Double = j.optDouble("maxMagnification", 5.0)
    val wideHFov: Double = j.optDouble("wideHFov", 85.0)
    val invertPan: Boolean = j.optBoolean("invertPan", false)
    val invertTilt: Boolean = j.optBoolean("invertTilt", false)
    val oscPtz: Boolean = j.optString("ptzProtocol", "visca") == "osc"
    val panUpd: Double get() = j.optDouble("panUnitsPerDegree", 14.4)
    val tiltUpd: Double get() = j.optDouble("tiltUnitsPerDegree", 14.4)
}

class CamState {
    @Volatile var online = false
    @Volatile var tracking = false
    @Volatile var lock = false
    @Volatile var aiMode = 1
    @Volatile var zoom = 0.0
    @Volatile var lastSeen = 0L
    fun json() = JSONObject().put("online", online).put("tracking", tracking).put("lock", lock).put("aiMode", aiMode).put("zoom", zoom)
}

/** VISCA over IP (UDP). One socket for commands, one for inquiries so a slow reply never delays the joystick. */
class Visca(private val c: CamCfg, private val st: CamState) {
    private val sock = DatagramSocket()
    private val inq = DatagramSocket().apply { soTimeout = 400 }
    private val exec = Executors.newSingleThreadExecutor()
    private val inqLock = Any()
    @Volatile private var seq = 1
    private var addr: InetAddress? = null

    private fun address(): InetAddress? {
        if (addr == null && c.ip.isNotEmpty()) addr = try { InetAddress.getByName(c.ip) } catch (e: Exception) { null }
        return addr
    }

    private fun frame(p: ByteArray, type: Int): ByteArray {
        if (!c.sonyFraming) return p
        val b = ByteBuffer.allocate(8 + p.size)
        b.putShort(type.toShort()); b.putShort(p.size.toShort()); b.putInt(seq++); b.put(p)
        return b.array()
    }

    fun send(vararg bytes: Int) {
        val p = ByteArray(bytes.size) { bytes[it].toByte() }
        if (exec.isShutdown) return
        exec.execute {
            try {
                val a = address() ?: return@execute
                val f = frame(p, 0x0100)
                sock.send(DatagramPacket(f, f.size, a, c.viscaPort))
            } catch (_: Exception) { }
        }
    }

    fun sendRaw(p: ByteArray) {
        if (exec.isShutdown) return
        exec.execute {
            try { val a = address() ?: return@execute; val f = frame(p, 0x0100); sock.send(DatagramPacket(f, f.size, a, c.viscaPort)) } catch (_: Exception) { }
        }
    }

    /** Blocking. Returns zoom 0..1, or null if the camera did not answer. */
    fun zoomPos(): Double? = synchronized(inqLock) {
        try {
            val a = address() ?: return null
            val f = frame(byteArrayOf(0x81.toByte(), 0x09, 0x04, 0x47, 0xFF.toByte()), 0x0110)
            inq.send(DatagramPacket(f, f.size, a, c.viscaPort))
            val buf = ByteArray(64)
            val until = System.currentTimeMillis() + 400
            while (System.currentTimeMillis() < until) {
                val pk = DatagramPacket(buf, buf.size)
                try { inq.receive(pk) } catch (e: SocketTimeoutException) { return null }
                st.lastSeen = System.currentTimeMillis()
                for (i in 0 until pk.length - 6) {
                    if ((buf[i].toInt() and 0xFF) == 0x90 && (buf[i + 1].toInt() and 0xFF) == 0x50) {
                        val v = ((buf[i + 2].toInt() and 15) shl 12) or ((buf[i + 3].toInt() and 15) shl 8) or ((buf[i + 4].toInt() and 15) shl 4) or (buf[i + 5].toInt() and 15)
                        return clampD(v.toDouble() / c.zoomMax, 0.0, 1.0)
                    }
                }
            }
            null
        } catch (e: Exception) { null }
    }

    private fun nib4(v0: Int): IntArray { val v = v0 and 0xFFFF; return intArrayOf((v shr 12) and 15, (v shr 8) and 15, (v shr 4) and 15, v and 15) }

    fun drive(pan: Double, tilt: Double) {
        fun curve(v: Double) = sign(v) * abs(v).pow(1.25)
        val ps = clampI((abs(curve(pan)) * 0x18).roundToInt(), 1, 0x18)
        val ts = clampI((abs(curve(tilt)) * 0x14).roundToInt(), 1, 0x14)
        val dead = 0.06
        val x = if (abs(pan) < dead) 3 else if (pan < 0) 1 else 2
        val y = if (abs(tilt) < dead) 3 else if (tilt > 0) 1 else 2
        send(0x81, 0x01, 0x06, 0x01, ps, ts, x, y, 0xFF)
    }
    fun stop() = send(0x81, 0x01, 0x06, 0x01, 0x01, 0x01, 0x03, 0x03, 0xFF)
    fun zoomDrive(dir: Double) {
        if (abs(dir) < 0.05) { send(0x81, 0x01, 0x04, 0x07, 0x00, 0xFF); return }
        val p = clampI((abs(dir) * 7).roundToInt(), 0, 7)
        send(0x81, 0x01, 0x04, 0x07, (if (dir > 0) 0x20 else 0x30) or p, 0xFF)
    }
    fun zoomTo(z: Double) { val n = nib4((clampD(z, 0.0, 1.0) * c.zoomMax).roundToInt()); send(0x81, 0x01, 0x04, 0x47, n[0], n[1], n[2], n[3], 0xFF) }
    fun relMove(panUnits: Double, tiltUnits: Double, speed: Int = 0x14) {
        val p = nib4(panUnits.roundToInt()); val t = nib4(tiltUnits.roundToInt())
        send(0x81, 0x01, 0x06, 0x03, clampI(speed, 1, 0x18), clampI(speed, 1, 0x14), p[0], p[1], p[2], p[3], t[0], t[1], t[2], t[3], 0xFF)
    }
    fun home() = send(0x81, 0x01, 0x06, 0x04, 0xFF)
    fun presetRecall(n: Int) = send(0x81, 0x01, 0x04, 0x3F, 0x02, n and 0x7F, 0xFF)
    fun presetSave(n: Int) = send(0x81, 0x01, 0x04, 0x3F, 0x01, n and 0x7F, 0xFF)
    fun autoFocus() = send(0x81, 0x01, 0x04, 0x38, 0x02, 0xFF)

    fun close() { exec.shutdownNow(); try { sock.close(); inq.close() } catch (_: Exception) { } }
}

class CamController(private val emit: (String) -> Unit, private val persist: (JSONObject) -> Unit) {
    @Volatile var cfg: JSONObject = JSONObject()
    @Volatile var cams: Map<String, CamCfg> = emptyMap()
    private val states = ConcurrentHashMap<String, CamState>()
    @Volatile private var viscas: Map<String, Visca> = emptyMap()
    @Volatile var activeId = ""
    private val sched = Executors.newScheduledThreadPool(2)
    private val oscExec = Executors.newSingleThreadExecutor()
    private var oscSock = DatagramSocket()
    private val lastPtz = ConcurrentHashMap<String, Long>()

    init {
        sched.scheduleWithFixedDelay({ watchdog() }, 200, 200, TimeUnit.MILLISECONDS)
        sched.scheduleWithFixedDelay({ poll() }, 1500, 3000, TimeUnit.MILLISECONDS)
    }

    @Synchronized fun load(json: JSONObject) {
        val newCams = LinkedHashMap<String, CamCfg>()
        val newViscas = HashMap<String, Visca>()
        val arr = json.optJSONArray("cameras") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val c = CamCfg(o); if (c.id.isEmpty()) continue
            newCams[c.id] = c
            val s = states.getOrPut(c.id) { CamState() }
            try { newViscas[c.id] = Visca(c, s) } catch (_: Exception) { }
        }
        val oldViscas = viscas
        val oldOsc = oscSock
        try { oscSock = DatagramSocket() } catch (_: Exception) { }
        cfg = json; cams = newCams; viscas = newViscas
        if (activeId !in newCams) activeId = newCams.keys.firstOrNull() ?: ""
        sched.schedule({ oldViscas.values.forEach { it.close() }; if (oldOsc !== oscSock) try { oldOsc.close() } catch (_: Exception) { } }, 2, TimeUnit.SECONDS)
    }

    private fun aiModes(): JSONArray = cfg.optJSONObject("osc")?.optJSONArray("aiModes")
        ?: JSONArray("[{\"id\":0,\"label\":\"Headroom\"},{\"id\":1,\"label\":\"Standard\"},{\"id\":2,\"label\":\"Motion\"}]")

    fun stateJson(full: Boolean): String {
        val o = JSONObject().put("activeId", activeId)
        val cs = JSONObject(); for (id in cams.keys) cs.put(id, (states[id] ?: CamState()).json())
        o.put("cams", cs)
        if (full) {
            val list = JSONArray()
            for (c in cams.values) list.put(JSONObject().put("id", c.id).put("name", c.name).put("color", c.color).put("ip", c.ip).put("preview", c.rtsp.isNotEmpty()))
            o.put("cameras", list).put("aiModes", aiModes())
        }
        return o.toString()
    }
    fun broadcast(full: Boolean = false) = emit(stateJson(full))

    // ---------------- OSC
    private fun pad(b: ByteArray): ByteArray { val n = 4 - (b.size % 4); return b + ByteArray(n) }
    private fun oscMessage(address: String, args: List<Any>): ByteArray {
        val out = ByteArrayOutputStream(); val tags = StringBuilder(",")
        val parts = ArrayList<ByteArray>()
        for (a in args) when (a) {
            is String -> { tags.append('s'); parts.add(pad(a.toByteArray())) }
            is Int -> { tags.append('i'); parts.add(ByteBuffer.allocate(4).putInt(a).array()) }
            is Long -> { tags.append('i'); parts.add(ByteBuffer.allocate(4).putInt(a.toInt()).array()) }
            is Number -> { val d = a.toDouble(); if (d == Math.floor(d) && abs(d) < 1e9) { tags.append('i'); parts.add(ByteBuffer.allocate(4).putInt(d.toInt()).array()) } else { tags.append('f'); parts.add(ByteBuffer.allocate(4).putFloat(d.toFloat()).array()) } }
            is Boolean -> { tags.append('i'); parts.add(ByteBuffer.allocate(4).putInt(if (a) 1 else 0).array()) }
        }
        out.write(pad(address.toByteArray())); out.write(pad(tags.toString().toByteArray())); parts.forEach { out.write(it) }
        return out.toByteArray()
    }
    private fun sendOsc(c: CamCfg, address: String, args: List<Any>) {
        val msg = oscMessage(address, args)
        val sock = oscSock
        oscExec.execute { try { if (c.ip.isNotEmpty()) sock.send(DatagramPacket(msg, msg.size, InetAddress.getByName(c.ip), c.oscPort)) } catch (_: Exception) { } }
    }
    private fun osc(c: CamCfg, key: String, vars: Map<String, Any> = emptyMap()): Boolean {
        val cmds = cfg.optJSONObject("osc")?.optJSONObject("commands") ?: return false
        val cmd = cmds.optJSONObject(key) ?: return false
        val a = cmd.optJSONArray("args") ?: JSONArray()
        val args = ArrayList<Any>()
        for (i in 0 until a.length()) {
            val v = a.get(i)
            if (v is String && v.startsWith("$")) vars[v.substring(1)]?.let { args.add(it) } else if (v != JSONObject.NULL) args.add(v)
        }
        sendOsc(c, cmd.optString("address"), args)
        return true
    }
    private fun hasNativeBox() = cfg.optJSONObject("osc")?.optJSONObject("commands")?.optJSONObject("selectTargetRect") != null

    // ---------------- actions
    private fun truthy(p: JSONObject, k: String, cur: Boolean): Boolean {
        if (!p.has(k) || p.isNull(k)) return !cur
        return when (val v = p.get(k)) { is Boolean -> v; is Number -> v.toInt() != 0; else -> v.toString() == "1" || v.toString() == "true" }
    }

    fun act(idIn: String, action: String, p: JSONObject): String {
        if (action == "select") { val id = p.optString("id"); if (id in cams) { activeId = id; broadcast() }; return "{}" }
        val id = if (idIn == "active" || idIn.isEmpty()) activeId else idIn
        val c = cams[id] ?: return "{\"error\":\"no camera\"}"
        val v = viscas[id] ?: return "{}"
        val s = states.getOrPut(id) { CamState() }
        fun inv(x: Double, f: Boolean) = if (f) -x else x
        when (action) {
            "ptz" -> {
                val pan = inv(clampD(p.optDouble("pan", 0.0), -1.0, 1.0), c.invertPan)
                val tilt = inv(clampD(p.optDouble("tilt", 0.0), -1.0, 1.0), c.invertTilt)
                lastPtz[id] = System.currentTimeMillis()
                if (c.oscPtz) {
                    if (abs(pan) > 0.06) osc(c, if (pan < 0) "panLeft" else "panRight", mapOf("speed100" to (abs(pan) * 100).roundToInt()))
                    if (abs(tilt) > 0.06) osc(c, if (tilt > 0) "tiltUp" else "tiltDown", mapOf("speed100" to (abs(tilt) * 100).roundToInt()))
                } else v.drive(pan, tilt)
            }
            "stop" -> { lastPtz.remove(id); if (c.oscPtz) { osc(c, "panLeft", mapOf("speed100" to 0)); osc(c, "tiltUp", mapOf("speed100" to 0)) } else v.stop() }
            "zoom" -> v.zoomDrive(clampD(p.optDouble("dir", 0.0), -1.0, 1.0))
            "zoomTo" -> { val z = clampD(p.optDouble("v", 0.0), 0.0, 1.0); s.zoom = z; if (c.oscPtz) osc(c, "zoomTo", mapOf("zoom100" to (z * 100).roundToInt())) else v.zoomTo(z); broadcast() }
            "home" -> if (c.oscPtz) osc(c, "home") else v.home()
            "focus" -> v.autoFocus()
            "recall" -> v.presetRecall(p.optInt("n", 0))
            "save" -> v.presetSave(p.optInt("n", 0))
            "track" -> { val on = truthy(p, "on", s.tracking); osc(c, if (on) "trackOn" else "trackOff"); s.tracking = on; if (!on) s.lock = false; broadcast() }
            "lock" -> {
                val on = truthy(p, "on", s.lock)
                if (on && !s.tracking) { osc(c, "trackOn"); s.tracking = true }
                osc(c, if (on) "lockOn" else "lockOff"); s.lock = on; broadcast()
            }
            "aimode" -> { val m = p.optInt("mode", 0); osc(c, "aiMode", mapOf("mode" to m)); s.aiMode = m; broadcast() }
            "box" -> { box(c, v, s, p); }
            "nudge" -> v.relMove(p.optDouble("pan", 0.0), p.optDouble("tilt", 0.0), 0x10)
            "calibrate" -> {
                if (p.has("panUnitsPerDegree")) c.j.put("panUnitsPerDegree", p.optDouble("panUnitsPerDegree"))
                if (p.has("tiltUnitsPerDegree")) c.j.put("tiltUnitsPerDegree", p.optDouble("tiltUnitsPerDegree"))
                persist(cfg)
                return JSONObject().put("panUnitsPerDegree", c.panUpd).put("tiltUnitsPerDegree", c.tiltUpd).toString()
            }
            "visca" -> { val h = p.optString("hex").replace(Regex("[^0-9a-fA-F]"), ""); if (h.length % 2 == 0 && h.isNotEmpty()) v.sendRaw(ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }) }
            "osc" -> {
                val args = ArrayList<Any>()
                val a = p.opt("args")
                if (a is JSONArray) for (i in 0 until a.length()) args.add(a.get(i))
                else a?.toString()?.split(",")?.filter { it.isNotBlank() }?.forEach { t -> args.add(t.trim().toIntOrNull() ?: t.trim().toDoubleOrNull() ?: t.trim()) }
                sendOsc(c, p.optString("address"), args)
            }
        }
        return "{}"
    }

    private fun box(c: CamCfg, v: Visca, s: CamState, p: JSONObject) {
        val bx = clampD(p.optDouble("x", 0.5), 0.0, 1.0); val by = clampD(p.optDouble("y", 0.5), 0.0, 1.0)
        val bw = clampD(p.optDouble("w", 0.0), 0.0, 1.0); val bh = clampD(p.optDouble("h", 0.0), 0.0, 1.0)
        val doZoom = p.optBoolean("zoom", true)
        val track = p.optBoolean("track", true)
        if (hasNativeBox() && track) {
            osc(c, "trackOn"); s.tracking = true
            osc(c, "selectTargetRect", mapOf("x" to bx, "y" to by, "w" to bw, "h" to bh)); s.lock = true; broadcast(); return
        }
        sched.execute {
            val zoomNow = v.zoomPos() ?: s.zoom
            val mag = 1 + (c.maxMag - 1) * zoomNow
            val tH = tan(Math.toRadians(c.wideHFov / 2)) / mag
            val tV = tH * 9 / 16
            val cx = bx + bw / 2; val cy = by + bh / 2
            val panDeg = Math.toDegrees(atan((cx - 0.5) * 2 * tH))
            val tiltDeg = -Math.toDegrees(atan((cy - 0.5) * 2 * tV))
            val fill = cfg.optJSONObject("box")?.optDouble("fill", 0.55) ?: 0.55
            val frac = max(max(bw, bh), 0.02)
            val newMag = clampD(mag * fill / frac, 1.0, c.maxMag)
            val newZoom = (newMag - 1) / (c.maxMag - 1)
            if (s.tracking) osc(c, "trackOff")
            v.relMove(if (c.invertPan) -panDeg * c.panUpd else panDeg * c.panUpd, if (c.invertTilt) -tiltDeg * c.tiltUpd else tiltDeg * c.tiltUpd)
            if (doZoom) { sched.schedule({ v.zoomTo(newZoom) }, 120, TimeUnit.MILLISECONDS); s.zoom = newZoom }
            broadcast()
            if (track) {
                val settle = cfg.optJSONObject("box")?.optLong("settleMs", 900) ?: 900L
                val lockAfter = cfg.optJSONObject("box")?.optBoolean("lockAfterFrame", true) ?: true
                sched.schedule({
                    osc(c, "trackOn"); s.tracking = true; broadcast()
                    if (lockAfter) sched.schedule({ osc(c, "lockOn"); s.lock = true; broadcast() }, 250, TimeUnit.MILLISECONDS)
                }, settle, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun watchdog() { try { watchdogInner() } catch (_: Exception) { } }
    private fun watchdogInner() {
        val now = System.currentTimeMillis()
        for ((id, t) in lastPtz) if (now - t > 600) { lastPtz.remove(id); try { act(id, "stop", JSONObject()) } catch (_: Exception) { } }
    }

    private fun poll() { try { pollInner() } catch (_: Exception) { } }
    private fun pollInner() {
        var changed = false
        for (c in cams.values.toList()) {
            val v = viscas[c.id] ?: continue
            val s = states[c.id] ?: continue
            val z = v.zoomPos()
            val online = z != null || System.currentTimeMillis() - s.lastSeen < 8000
            if (z != null && abs(z - s.zoom) > 0.005) { s.zoom = z; changed = true }
            if (online != s.online) { s.online = online; changed = true }
        }
        if (changed) broadcast()
    }
}
