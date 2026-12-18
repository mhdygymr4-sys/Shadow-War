package com.shadowwar.engine

import org.json.JSONArray
import org.json.JSONObject

object ShadowConfig {
    fun create(mtu: Int = 1280): String {
        val safeMtu = mtu.coerceIn(1280, 1500)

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
                    .put("server", "1.1.1.1")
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
