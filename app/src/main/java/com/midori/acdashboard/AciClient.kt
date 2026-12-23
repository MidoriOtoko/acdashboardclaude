package com.midori.acdashboard

import org.json.*
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp

class AciClient(private val store: SecureStore) {
    private val schedules = ConcurrentHashMap<String, Pair<Long, Pair<Int, Int>>>()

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

    private fun parse(d: JSONObject, token: String): JSONObject {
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

        var light: Pair<Int, Int>? = null
        val ports = JSONArray()
        val list = info.optJSONArray("ports") ?: JSONArray()
        for (i in 0 until list.length()) {
            val p = list.getJSONObject(i)
            if (p.optInt("online") != 1) continue
            val number = p.optInt("port", i + 1)
            val name = p.optString("portName")
            val speed = p.optInt("speak")
            if (light == null && p.optInt("curMode") == 7) {
                light = schedule(d.optString("devId"), number, token)
            }
            val onOff = p.optInt("loadType", 1) in 4..6 || name.lowercase().let { "dehum" in it || "on/off" in it }
            ports.put(
                JSONObject()
                    .put("name", name)
                    .put("on", speed > 0)
                    .put("value", if (onOff) (if (speed > 0) "ON" else "OFF") else speed.toString())
            )
        }
        return JSONObject()
            .put("id", d.optString("devId"))
            .put("name", d.optString("devName", "Room"))
            .put("t", t).put("h", h).put("v", v)
            .put("ph", ph).put("ec", ec).put("wt", wt)
            .put("lightOn", light?.first ?: -1)
            .put("lightOff", light?.second ?: -1)
            .put("ports", ports)
    }

    private fun schedule(id: String, port: Int, token: String): Pair<Int, Int>? {
        val key = "$id:$port"
        val now = System.currentTimeMillis()
        schedules[key]?.let { if (now - it.first < 900_000) return it.second }
        return try {
            val d = post("/api/dev/getdevModeSettingList", mapOf("devId" to id, "port" to "$port"), token).getJSONObject("data")
            val on = d.optInt("schedStartTime", d.optInt("onTime", -1))
            val off = d.optInt("schedEndtTime", d.optInt("schedEndTime", d.optInt("offTime", -1)))
            if (on in 0..1439 && off in 0..1439 && on != off) (on to off).also { schedules[key] = now to it } else null
        } catch (_: Exception) {
            null
        }
    }
}
