package app.pubky.auth

/** The wallet asked to approve a sign-in: iOS `AuthSigner`. */
enum class AuthSigner(
    /** The wallet's application IDs, preferred first. The manifest's `<queries>` declares exactly these. */
    val packages: List<String>,
    /** The application ID whose Google Play page is offered when the wallet is missing. */
    val playPackage: String,
) {
    /**
     * Pubky Ring. `app.pubkyring` is the replacement Ring has announced, preferred when both are installed. It has no
     * Google Play page yet, so a missing Ring links to `to.pubky.ring`.
     */
    RING(packages = listOf("app.pubkyring", "to.pubky.ring"), playPackage = "to.pubky.ring"),

    BITKIT(packages = listOf("to.bitkit"), playPackage = "to.bitkit"),
}
