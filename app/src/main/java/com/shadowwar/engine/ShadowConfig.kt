package com.shadowwar.engine

import org.json.JSONArray
import org.json.JSONObject

object ShadowConfig {
    fun create(mtu: Int = 1280, dnsServer: String = "1.1.1.1"): String {
        val safeMtu = mtu.coerceIn(1280, 1500)
        val safeDns = dnsServer.takeIf {
            it in setOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "94.140.14.14")
        } ?: "1.1.1.1"

        val tun = JSONObject()
            .put("type", "tun")
            .put("tag", "shadowwar-tun")
            .put("interface_name", "shadowwar")
            .put("address", JSONArray()
                .put("172.19.0.1/30")
                .put("fdfe:dcba:9876::1/126"))
            .put("mtu", safeMtu)
            .put("auto_route", true)
            .put("strict_route", false)
            .put("stack", "system")

        val dns = JSONObject()
            .put("servers", JSONArray().put(
                JSONObject()
                    .put("type", "udp")
                    .put("tag", "shadowwar-dns")
                    .put("server", safeDns)
            ))
            .put("final", "shadowwar-dns")

        val direct = JSONObject()
            .put("type", "direct")
            .put("tag", "direct")

        val route = JSONObject()
            .put("auto_detect_interface", true)
            .put("final", "direct")

        return JSONObject()
            .put("log", JSONObject().put("level", "info"))
            .put("dns", dns)
            .put("inbounds", JSONArray().put(tun))
            .put("outbounds", JSONArray().put(direct))
            .put("route", route)
            .toString()
    }
}
