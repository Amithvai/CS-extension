package com.phisher98

import com.lagradost.cloudstream3.extractors.DoodLaExtractor
import com.lagradost.cloudstream3.extractors.StreamWishExtractor

class DoodYt : DoodLaExtractor() {
    override var name = "Doodstream"
    override var mainUrl = "https://dood.yt"
}

class AwishPro : StreamWishExtractor() {
    override var name = "StreamWish"
    override var mainUrl = "https://awish.pro"
}
