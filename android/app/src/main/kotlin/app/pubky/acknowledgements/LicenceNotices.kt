package app.pubky.acknowledgements

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What others made and the app ships, with its licences: `assets/licenses/generated/notices.json`, which `licences/generate.py` writes. */
@Serializable
internal class LicenceNotices(
    /** The generator's own word to who opens the file. */
    val comment: String,
    /** The lock file the crates were read from, and the Rust release whose library is linked: `LicenceNoticesTest` compares them with today's. */
    val cargoLockSha256: String,
    val rust: String,
    val entries: List<LicenceEntry>,
) {
    companion object {
        const val PATH = "generated/notices.json"

        fun parse(json: String): LicenceNotices = Json.decodeFromString(json)
    }
}

/** One line of the list, by its [title], which no other has. */
@Serializable
internal class LicenceEntry(
    val title: String,
    /** SPDX identifiers. */
    val licences: List<String>,
    /** The files to show, from `assets/licenses/`. */
    val texts: List<String>,
    /** The Gradle modules it covers, `group:name:version`. */
    val modules: List<String> = emptyList(),
    /** The Rust crates it covers, `name version`. Their texts name them too. */
    val crates: List<String> = emptyList(),
)

/** [text] in pieces a lazy list can hold, each as it stands in the file: licences are not reflowed. */
internal fun paragraphs(text: String): List<String> = text.trim('\n').split(BLANK_LINES)

private val BLANK_LINES = Regex("\n{2,}")
