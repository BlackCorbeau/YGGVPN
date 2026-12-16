package com.example.vpnygg.ui

object Routes {
    const val CLASH = "clash"
    const val YGG = "ygg"
    const val COMBINED = "combined"
    const val SETTINGS = "settings"

    // Secondary screens opened from Settings.
    const val PROFILES = "profiles"
    const val YGG_PEERS = "ygg_peers"
    const val ROUTES = "routes"
    const val DIAGNOSTICS = "diagnostics"
    const val PROXIES = "proxies"
    const val PERMISSIONS = "permissions"
    const val PROFILE_DETAIL = "profile/{profileId}"

    fun profileDetail(profileId: String): String = "profile/$profileId"
}
