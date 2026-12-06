package com.kuronime

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.extractors.*
import android.content.Context

@CloudstreamPlugin
class KuronimeProviderPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(KuronimeProvider())
        // Host aktif Kuronime (cek 2026-12): primary HLS = kuroplayer.xyz,
        // blogger = googlevideo.com, embed = doodstream (dooood.com),
        // filelions (vidhideplus.com), mp4upload, pixeldrain;
        // download = gofile + host yang sama dengan embed.
        registerExtractorAPI(PixelDrain())
        registerExtractorAPI(Gofile())
        registerExtractorAPI(Krakenfiles())
        registerExtractorAPI(Mp4Upload())
        registerExtractorAPI(VidHidePlus())
        registerExtractorAPI(VidHidePro5())
        // Cadangan domain filelions kalau situs berpindah host
        registerExtractorAPI(VidHidePro1())
        registerExtractorAPI(VidHidePro2())
        registerExtractorAPI(VidHidePro3())
        // Doodstream domain berputar; core tidak mencakup domain di bawah
        registerExtractorAPI(Dooood())
        registerExtractorAPI(D000d())
        registerExtractorAPI(Ds2Play())
    }
}
