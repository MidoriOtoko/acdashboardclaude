package com.midori.acdashboard

import org.json.*
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp

class AciClient(private val store: SecureStore) {
    private val cache = ConcurrentHashMap<String, Pair<Long, JSONObject>>()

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

    private fun JSONObject.firstVal(vararg keys: String): Double? {
        for (k in keys) {
            val v = hundredths(k)
            if (v != null && v > 0.0) return v
        }
        return null
    }

    private fun pair(lo: Double?, hi: Double?): JSONArray? =
        if (lo != null && hi != null && hi > lo) JSONArray().put(lo).put(hi) else null

    private fun collectDebugKeys(obj: JSONObject, out: MutableList<String>) {
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            val kl = k.lowercase()
            if (listOf("temp", "humi", "vpd", "ht", "lt", "hh", "lh", "high", "low", "target", "mode").any { it in kl }) {
                val v = obj.opt(k)
                if (v is Number || v is String) out.add("$k=$v")
            }
        }
    }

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

        val debug = mutableListOf<String>()
        collectDebugKeys(info, debug)

        var tLo = info.firstVal("devLt", "targetTempLow", "tempLow", "lowTemp")
        var tHi = info.firstVal("devHt", "targetTempHigh", "tempHigh", "highTemp")
        var hLo = info.firstVal("devLh", "targetHumiLow", "humiLow", "lowHumi")
        var hHi = info.firstVal("devHh", "targetHumiHigh", "humiHigh", "highHumi")
        var vLo = info.firstVal("vpdLow", "targetVpdLow", "devLv", "lowVpd")
        var vHi = info.firstVal("vpdHigh", "targetVpdHigh", "devHv", "highVpd")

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
                collectDebugKeys(cfg, debug)
                if (light == null && mode == 7) {
                    val on = cfg.optInt("schedStartTime", cfg.optInt("onTime", -1))
                    val off = cfg.optInt("schedEndtTime", cfg.optInt("schedEndTime", cfg.optInt("offTime", -1)))
                    if (on in 0..1439 && off in 0..1439 && on != off) light = on to off
                }
                if (tLo == null) tLo = cfg.firstVal("devLt", "targetTempLow", "tempLow", "lowTemp")
                if (tHi == null) tHi = cfg.firstVal("devHt", "targetTempHigh", "tempHigh", "highTemp")
                if (hLo == null) hLo = cfg.firstVal("devLh", "targetHumiLow", "humiLow", "lowHumi")
                if (hHi == null) hHi = cfg.firstVal("devHh", "targetHumiHigh", "humiHigh", "highHumi")
                if (vLo == null) vLo = cfg.firstVal("vpdLow", "targetVpdLow", "devLv", "lowVpd")
                if (vHi == null) vHi = cfg.firstVal("vpdHigh", "targetVpdHigh", "devHv", "highVpd")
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
        pair(tLo, tHi)?.let { autoTargets.put("t", it) }
        pair(hLo, hHi)?.let { autoTargets.put("h", it) }
        pair(vLo, vHi)?.let { autoTargets.put("v", it) }

        return JSONObject()
            .put("id", devId)
            .put("name", d.optString("devName", "Room"))
            .put("t", t).put("h", h).put("v", v)
            .put("ph", ph).put("ec", ec).put("wt", wt)
            .put("lightOn", light?.first ?: -1)
            .put("lightOff", light?.second ?: -1)
            .put("autoTargets", autoTargets)
            .put("debugKeys", debug.distinct().take(25).joinToString(", "))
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
}
