package com.kurakura21

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class Kurakura21ProviderPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Kurakura21Provider())
        registerExtractorAPI(Kr21())
        registerExtractorAPI(K21Cdn())
        registerExtractorAPI(Turtle4up())
    }
}
