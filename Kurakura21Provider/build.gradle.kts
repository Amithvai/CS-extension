// use an integer for version numbers
version = 1

cloudstream {
    language = "id"
    description = "Kurakura21 — Streaming 18+ Sub Indo"
    authors = listOf("MWK")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1 // will be 3 if unspecified
    tvTypes = listOf(
        "NSFW",
    )

    iconUrl = "https://kurakura21.com/wp-content/uploads/2025/05/cropped-favicon-60x60.jpg"
}
