package com.kingbokep

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class KingbokepProviderPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(KingbokepProvider())
    }
}
