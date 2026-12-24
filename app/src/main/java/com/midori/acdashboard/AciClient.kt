package com.midori.acdashboard

import org.json.*
import java.net.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp

class AciClient(private val store: SecureStore) {
    private val cache = ConcurrentHashMap<String, Pair<Long, JSONObject>>()
    private val histCache = ConcurrentHashMap<String, Pair<Long, JSONObject>>()

    // HTTPS has not worked with this server, so traffic is unencrypted.
    private fun post(path: String, form: Map<String, String>, token: String? = null): JSONObject {
        val c = URL("http://acinfinityserver.com$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 10000
            c.readTimeout = 10000
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.setRequestProperty("User-Agent", "ACInfinity/1.9.7 (Android)")
            if (token != null) {
                c.setRequestProperty("token", token)
                c.setRequestProperty("phoneType", "1")
                c.setRequestProperty("appVersion", "1.9.7")
            }
            val body = form.entries.joinToString("&") { it.key + "=" + URLEncoder.encode(it.value, "UTF-8") }
            c.outputStream.use { it.write(body.toByteArray()) }
            val stream = if (c.responseCode in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
            return JSONObject(stream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }

    fun login(email: String, password: String) {
        val r = post("/api/user/appUserLogin", mapOf("appEmail" to email, "appPasswordl" to password.take(25)))
        check(r.optInt("code") == 200) { r.optString("msg", "Login failed") }
        store.put("token", r.getJSONObject("data").getString("appId"))
        store.put("email", email)
        store.put("password", password)
    }

    fun fetch(): JSONArray {
        var token = store.get("token") ?: error("Not signed in")
        var r = post("/api/user/devInfoListAll", mapOf("userId" to token), token)
        if (r.optInt("code") != 200) {
            val email = store.get("email") ?: error("Session expired")
            val pass = store.get("password") ?: error("Session expired")
            login(email, pass)
            token = store.get("token") ?: error("Not signed in")
            r = post("/api/user/devInfoListAll", mapOf("userId" to token), token)
        }
        check(r.optInt("code") == 200) { r.optString("msg", "Server error") }
        val data = r.getJSONArray("data")
        val devices = (0 until data.length())
            .map { data.getJSONObject(it) }
            .sortedByDescending { it.optInt("devType") == 20 }
        return JSONArray(devices.map { parse(it, token) })
    }

    private fun JSONObject.hundredths(k: String): Double? =
        if (has(k) && !isNull(k)) optDouble(k).takeUnless { it.isNaN() }?.div(100) else null

    private fun JSONObject.triggerVal(activeKey: String, valKey: String, scale: Double = 1.0): Double? {
        if (optInt(activeKey, 0) != 1) return null
        val v = optDouble(valKey).takeUnless { it.isNaN() } ?: return null
        return if (v > 0.0) v / scale else null
    }

    private fun pairObj(lo: Double?, hi: Double?): JSONObject? =
        if (lo != null || hi != null) JSONObject().apply {
            if (lo != null) put("lo", lo)
            if (hi != null) put("hi", hi)
        } else null
    private fun parse(d: JSONObject, token: String): JSONObject {
        val devId = d.optString("devId")
        val info = d.optJSONObject("deviceInfo") ?: d
        var t = info.hundredths("temperature")
        var h = info.hundredths("humidity")
        var v = info.hundredths("vpdnums")
        var ph: Double? = null
        var ec: Double? = null
        var wt: Double? = null
        var sensorVpd = false

        val sensors = info.optJSONArray("sensors") ?: JSONArray()
        for (i in 0 until sensors.length()) {
            val s = sensors.getJSONObject(i)
            val x = s.optDouble("sensorData", 0.0) / 100
            if (x <= 0) continue
            when (s.optInt("sensorType")) {
                1 -> t = x
                2 -> h = x
                3 -> { v = x; sensorVpd = true }
                13 -> ph = x
                15 -> ec = if (x > 20) x / 10 else x
                19 -> wt = x
            }
        }
        val tt = t
        val hh = h
        if (d.optInt("devType") == 20 && !sensorVpd && tt != null && hh != null) {
            v = 0.61078 * exp(17.27 * tt / (tt + 237.3)) * (1 - hh / 100)
        }

        var tLo: Double? = null
        var tHi: Double? = null
        var hLo: Double? = null
        var hHi: Double? = null
        var vLo: Double? = null
        var vHi: Double? = null

        var light: Pair<Int, Int>? = null
        val ports = JSONArray()
        val list = info.optJSONArray("ports") ?: JSONArray()
        for (i in 0 until list.length()) {
            val p = list.getJSONObject(i)
            if (p.optInt("online") != 1) continue
            val number = p.optInt("port", i + 1)
            val name = p.optString("portName")
            val speed = p.optInt("speak")
            val mode = p.optInt("curMode")

            val cfg = portSettings(devId, number, token)
            if (cfg != null) {
                if (light == null && mode == 7) {
                    val on = cfg.optInt("schedStartTime", cfg.optInt("onTime", -1))
                    val off = cfg.optInt("schedEndtTime", cfg.optInt("schedEndTime", cfg.optInt("offTime", -1)))
                    if (on in 0..1439 && off in 0..1439 && on != off) light = on to off
                }
                if (tLo == null) tLo = cfg.triggerVal("activeLt", "devLt", 1.0)
                if (tHi == null) tHi = cfg.triggerVal("activeHt", "devHt", 1.0)
                if (hLo == null) hLo = cfg.triggerVal("activeLh", "devLh", 1.0)
                if (hHi == null) hHi = cfg.triggerVal("activeHh", "devHh", 1.0)
                if (vLo == null) vLo = cfg.triggerVal("activeLv", "devLv", 100.0)
                if (vHi == null) vHi = cfg.triggerVal("activeHv", "devHv", 100.0)
            }

            val onOff = p.optInt("loadType", 1) in 4..6 || name.lowercase().let { "dehum" in it || "on/off" in it }
            ports.put(
                JSONObject()
                    .put("name", name)
                    .put("on", speed > 0)
                    .put("value", if (onOff) (if (speed > 0) "ON" else "OFF") else speed.toString())
            )
        }

        val autoTargets = JSONObject()
        pairObj(tLo, tHi)?.let { autoTargets.put("t", it) }
        pairObj(hLo, hHi)?.let { autoTargets.put("h", it) }
        pairObj(vLo, vHi)?.let { autoTargets.put("v", it) }

        return JSONObject()
            .put("id", devId)
            .put("name", d.optString("devName", "Room"))
            .put("t", t).put("h", h).put("v", v)
            .put("ph", ph).put("ec", ec).put("wt", wt)
            .put("lightOn", light?.first ?: -1)
            .put("lightOff", light?.second ?: -1)
            .put("autoTargets", autoTargets)
            .put("hist", cloudHistory(devId, d.optInt("devType") == 20, token))
            .put("ports", ports)
    }

    private fun portSettings(id: String, port: Int, token: String): JSONObject? {
        val key = "$id:$port"
        val now = System.currentTimeMillis()
        cache[key]?.let { if (now - it.first < 900_000) return it.second }
        return try {
            val data = post("/api/dev/getdevModeSettingList", mapOf("devId" to id, "port" to "$port"), token).getJSONObject("data")
            data.also { cache[key] = now to it }
        } catch (_: Exception) {
            null
        }
    }

    private fun cloudHistory(id: String, calcVpd: Boolean, token: String): JSONObject {
        val now = System.currentTimeMillis()
        histCache[id]?.let { if (now - it.first < 3_600_000) return it.second }
        val out = JSONObject()
        val cutoff = now - 18_000_000L
        val utc = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val startStr = utc.format(Date(cutoff))
        val endStr = utc.format(Date(now))
        val attempts = listOf(
            "/api/dev/getDevDataList" to mapOf("devId" to id, "startTime" to startStr, "endTime" to endStr, "level" to "1"),
            "/api/dev/getdevDataList" to mapOf("devId" to id, "startTime" to startStr, "endTime" to endStr, "level" to "1"),
            "/api/dev/getDevAirQualityList" to mapOf("devId" to id, "level" to "1", "page" to "1", "size" to "120")
        )
        for ((path, form) in attempts) {
            try {
                val r = post(path, form, token)
                if (r.optInt("code") != 200) continue
                val d = r.opt("data")
                val arr = when (d) {
                    is JSONArray -> d
                    is JSONObject -> d.optJSONArray("list") ?: d.optJSONArray("records") ?: d.optJSONArray("data")
                    else -> null
                } ?: continue
                if (arr.length() == 0) continue

                val tArr = JSONArray(); val hArr = JSONArray(); val vArr = JSONArray()
                val phArr = JSONArray(); val ecArr = JSONArray(); val wtArr = JSONArray()

                for (i in 0 until arr.length()) {
                    val row = arr.getJSONObject(i)
                    val ts = row.optLong("timestamp", 0L).let { if (it > 0) (if (it < 1e12) it * 1000 else it) else 0L }
                        .takeIf { it > 0 }
                        ?: runCatching { utc.parse(row.optString("addTime", row.optString("createTime", row.optString("time", ""))))?.time }.getOrNull()
                        ?: continue
                    if (ts < cutoff) continue

                    val rt = row.hundredths("temperature")?.takeIf { it > 0 }
                    val rh = row.hundredths("humidity")?.takeIf { it > 0 }
                    var rv = row.hundredths("vpdnums")?.takeIf { it > 0 }
                    if (rv == null && calcVpd && rt != null && rh != null) {
                        rv = 0.61078 * exp(17.27 * rt / (rt + 237.3)) * (1 - rh / 100)
                    }
                    val rph = row.hundredths("ph")?.takeIf { it > 0 }
                    val rec = row.hundredths("ec")?.takeIf { it > 0 }?.let { if (it > 20) it / 10 else it }
                    val rwt = row.hundredths("waterTemp")?.takeIf { it > 0 }

                    if (rt != null) tArr.put(JSONArray().put(ts).put(rt))
                    if (rh != null) hArr.put(JSONArray().put(ts).put(rh))
                    if (rv != null) vArr.put(JSONArray().put(ts).put(rv))
                    if (rph != null) phArr.put(JSONArray().put(ts).put(rph))
                    if (rec != null) ecArr.put(JSONArray().put(ts).put(rec))
                    if (rwt != null) wtArr.put(JSONArray().put(ts).put(rwt))
                }
                if (tArr.length() > 0) out.put("t", tArr)
                if (hArr.length() > 0) out.put("h", hArr)
                if (vArr.length() > 0) out.put("v", vArr)
                if (phArr.length() > 0) out.put("ph", phArr)
                if (ecArr.length() > 0) out.put("ec", ecArr)
                if (wtArr.length() > 0) out.put("wt", wtArr)
                if (out.length() > 0) break
            } catch (_: Exception) { }
        }
        return out.also { histCache[id] = now to it }
    }
}
