package com.animexin

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimexinProviderPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AnimexinProvider())

        // Host episode terkini (diverifikasi ulang 2026-12): geo.dailymotion.com,
        // odysee.com, ok.ru, play.d.tube, rumble.com/embed, playmogo.com.
        // Episode lama/RAW memakai domain Dood lain yang berotasi (my3cloud.com,
        // doods.pro, dood.li/to, ds2play.com, dooood.com, myvidplay.com,
        // do7go.com) plus filelions.online — semuanya satu keluarga extractor
        // dengan origin diambil dari URL embed (lihat DoodAnimexin).
        //
        // Dailymotion & Odnoklassniki memakai versi perbaikan lokal
        // (audio fMP4 terpisah / parser data-options), bukan versi core.
        registerExtractorAPI(Dailymotion())
        registerExtractorAPI(Geodailymotion())
        registerExtractorAPI(Odnoklassniki())
        registerExtractorAPI(OkRuSSL())
        registerExtractorAPI(OkRuHTTP())
        registerExtractorAPI(Odysee())
        registerExtractorAPI(DTube())
        registerExtractorAPI(Rumble())
        registerExtractorAPI(DoodAnimexin())
        registerExtractorAPI(DoodMy3Cloud())
        registerExtractorAPI(DoodPro())
        registerExtractorAPI(DoodLi())
        registerExtractorAPI(DoodTo())
        registerExtractorAPI(Ds2Play())
        registerExtractorAPI(Dooood())
        registerExtractorAPI(MyVidPlay())
        registerExtractorAPI(Do7Go())
        registerExtractorAPI(FilelionsOnline())

        // Extractor cadangan dari repo referensi AnimeX (bisa muncul
        // di episode lama / mirror lain).
        registerExtractorAPI(Vtbe())
        registerExtractorAPI(wishfast())
        registerExtractorAPI(waaw())
        registerExtractorAPI(FileMoonSx())
        registerExtractorAPI(MegaStream())
    }
}
