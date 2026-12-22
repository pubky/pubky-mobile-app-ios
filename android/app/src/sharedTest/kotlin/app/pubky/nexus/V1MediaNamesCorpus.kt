package app.pubky.nexus

/**
 * The inputs on which the crate's media rules ([CrateV1MediaNames]) and the JVM tests' stand-in
 * ([CrateRulesV1MediaNames]) must agree: the crate's own cases (`rust/pubky-app-specs-ffi/src/social_v1.rs`), the
 * fixtures' media URIs, and every combination of the parts a v1 media URI is made of, each part right and wrong in the
 * ways a Nexus answer or a hand-edited post could be.
 */
object V1MediaNamesCorpus {
    private const val OWNER = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy"
    private const val HASH = "AKSZ57W2RFKHV1EHK007FQQ8TW"

    // Declared before the lists built from them: an object's properties are initialised in order.
    private val FIXTURE_OWNERS = listOf(
        "5gew1966n75ruspnjftqu36g8hig7wb93ftoy5kmqp314bdwo9go",
        "cf7w976qet3stfe18jq6539gsisonzh1xi5ceq4ppgek5t1pgo7o",
    )

    private val FIXTURE_HASHES = listOf(
        "8871ZKDXXQYF62W49MYTGBKTVC",
        "K8M03SKMSPPEMKZCD1TNHVQ584",
        "SVRW04D1KK45EM4CMHG6SBQ3NG",
        "H8P8GGZJV3DTG2GEDR6YMPZRTW",
    )

    private val extensions = listOf(
        "jpg", "png", "gif", "webp", "svg", "csv", "mp4", "mpeg", "mp3", "wav", "pdf", "json", "xml", "zip", "js", "css",
        "html", "txt", "bin",
    )

    private val badExtensions = listOf("JPG", "Png", "heic", "jpeg", "", "png.png", "png/", "pn g", "ü")

    private val owners = listOf(
        OWNER,
        OWNER.uppercase(),
        OWNER.dropLast(1),
        OWNER + "y",
        // z-base32 has no 0, l, v or 2.
        OWNER.replaceRange(0, 1, "0"),
        OWNER.replaceRange(0, 1, "l"),
        "",
        "$OWNER:443",
        "user@$OWNER",
    )

    private val hashes = listOf(
        HASH,
        HASH.lowercase(),
        HASH.dropLast(1),
        HASH + "0",
        // Crockford base32 has no I, L, O or U.
        HASH.replaceRange(0, 1, "I"),
        HASH.replaceRange(0, 1, "L"),
        HASH.replaceRange(0, 1, "O"),
        HASH.replaceRange(0, 1, "U"),
        "",
        // The two dangling bits set: a hash no BLAKE3 half encodes to.
        HASH.dropLast(1) + "Z",
        // A 0.x file ID.
        "0034A0X7NJ52G",
    )

    private val prefixes = listOf(
        "/pub/social/v1/files/",
        "/priv/social/v1/files/",
        "/pub/social/v2/files/",
        "/pub/pubky.app/files/",
        "/pub/social/v1/posts/",
        "/pub/social/v1/files/sub/",
        "/pub/social/v1//files/",
        "/pub/social/v1/files//",
        "/PUB/social/v1/files/",
    )

    private val schemes = listOf("pubky://", "PUBKY://", "Pubky://", "pubky:/", "https://", "")

    private val suffixes = listOf("", "/", "?x=1", "#f", "/main", " ", "%20")

    /** Every URI to compare. */
    val uris: List<String> = buildList {
        for (ext in extensions + badExtensions) add("pubky://$OWNER/pub/social/v1/files/$HASH.$ext")
        add("pubky://$OWNER/pub/social/v1/files/$HASH")
        add("pubky://$OWNER/pub/social/v1/files/.png")
        add("pubky://$OWNER/pub/social/v1/files/$HASH..png")
        for (owner in owners) add("pubky://$owner/pub/social/v1/files/$HASH.png")
        for (hash in hashes) add("pubky://$OWNER/pub/social/v1/files/$hash.png")
        for (prefix in prefixes) add("pubky://$OWNER$prefix$HASH.png")
        for (scheme in schemes) add("$scheme$OWNER/pub/social/v1/files/$HASH.png")
        for (suffix in suffixes) add("pubky://$OWNER/pub/social/v1/files/$HASH.png$suffix")
        // The crate's own refused cases.
        add("pubky://$OWNER/pub/pubky.app/files/0034A0X7NJ52G")
        add(HASH)
        add("pubky://$OWNER")
        add("pubky://$OWNER/")
        add("pubky://$OWNER/pub/pubky.app/posts/0034A0X7NJ52G")
        add("pubky://$OWNER/pub/social/v1/posts/0034A0X7NJ52G")
        add("https://example.com/a.png")
        add("")
        // The fixtures' v1 media (src/test/resources/nexus/), including the refused /priv/ file.
        for (owner in FIXTURE_OWNERS) {
            for (hash in FIXTURE_HASHES) {
                for (ext in listOf("png", "mp4", "jpg")) {
                    add("pubky://$owner/pub/social/v1/files/$hash.$ext")
                    add("pubky://$owner/priv/social/v1/files/$hash.$ext")
                }
            }
        }
    }.distinct()

    /** Every filename to compare: what [uris] name, and names the crate's type lookup must read the same way. */
    val filenames: List<String> = buildList {
        for (ext in extensions + badExtensions) add("$HASH.$ext")
        add(HASH)
        add("")
        add(".")
        add("..png")
        add("a.b.png")
        add("a.png.bin")
        add("png")
        add(".png")
        add("a.")
        add("a.ü")
        // A lone surrogate before a known extension is not Unicode, so it has no type; a surrogate pair is.
        add("\uD800.png")
        add("😀.png")
    }.distinct()
}
