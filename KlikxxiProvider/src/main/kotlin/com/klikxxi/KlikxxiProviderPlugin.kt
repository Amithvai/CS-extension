package com.klikxxi

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.mwk.shared.extractors.Luluvid
import com.mwk.shared.extractors.Veev

@CloudstreamPlugin
class KlikxxiProviderPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(KlikxxiProvider())
        registerExtractorAPI(Hexload())
        registerExtractorAPI(StreamAsia())
        registerExtractorAPI(Lplaygo())
        registerExtractorAPI(LuluVido())
        registerExtractorAPI(Hanerix())
        registerExtractorAPI(Hgcloud())
        registerExtractorAPI(Luluvid())
        registerExtractorAPI(Veev())
        registerExtractorAPI(KlikxxiStrp2p())
        registerExtractorAPI(KlikxxiUpns())
    }
}
