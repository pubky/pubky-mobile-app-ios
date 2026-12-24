package app.pubky.acknowledgements

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * The notices in the app's assets against what the app ships, as Gradle resolves it for this build (`:app:writeShippedModules`) and the crate's
 * lock file says. When it fails after a dependency changed, run `licences/generate.py` (README.md, "Licence notices"). It proves which modules
 * have an entry, not that a licence's text is the right one.
 */
class LicenceNoticesTest {
    private val folder = file("pubky.licences")
    private val notices = LicenceNotices.parse(File(folder, LicenceNotices.PATH).readText())
    private val shipped = file("pubky.shippedModules").readLines().filter { it.isNotEmpty() }.toSet()

    @Test
    fun everyShippedModuleHasAnEntryAndNoEntryIsLeftOver() {
        assertTrue("the list is of the whole class path", shipped.any { it.startsWith("com.squareup.okhttp3:okhttp-android:") })
        assertEquals(emptyList<String>(), problems(shipped, notices.entries))
    }

    @Test
    fun aMissingEntryAndOneTooManyAreFound() {
        val okHttp = notices.entries.single { it.title == "OkHttp" }
        assertEquals(okHttp.modules.map { "no notice: $it" }, problems(shipped, notices.entries - okHttp))
        val gone = LicenceEntry("Gone", listOf("MIT"), listOf("gone.txt"), modules = listOf("org.gone:gone:1.0"))
        assertEquals(listOf("not shipped: org.gone:gone:1.0"), problems(shipped, notices.entries + gone))
        // A new version is both.
        val module = okHttp.modules.single()
        assertEquals(listOf("no notice: $module-next", "not shipped: $module"), problems(shipped - module + "$module-next", notices.entries))
    }

    /** Which crates of the lock file reach an Android target only Cargo can say, so any change of the file asks for a new run. */
    @Test
    fun theCratesWereReadFromTodaysLockFile() {
        val lock = file("pubky.cargoLock").readBytes()
        val digest = MessageDigest.getInstance("SHA-256").digest(lock).joinToString("") { "%02x".format(it) }
        assertEquals("rust/pubky-app-specs-ffi/Cargo.lock changed: run android/licences/generate.py", digest, notices.cargoLockSha256)
        val locked = Regex("""name = "(.+)"\nversion = "(.+)"""").findAll(lock.decodeToString().replace("\r\n", "\n")).map { "${it.groupValues[1]} ${it.groupValues[2]}" }.toSet()
        val crates = notices.entries.flatMap { it.crates }.toSet()
        assertTrue("the shared crate's own dependency", crates.any { it.startsWith("pubky ") })
        assertEquals(emptySet<String>(), crates - locked)
        assertTrue("another Rust release: check licences/texts/rust-standard-library.txt", "channel = \"${notices.rust}\"" in file("pubky.rustToolchain").readText())
    }

    @Test
    fun everyTextIsThereAndInUse() {
        for (entry in notices.entries) {
            assertTrue(entry.title, entry.licences.isNotEmpty() && entry.texts.isNotEmpty())
            for (text in entry.texts) assertTrue("$text of ${entry.title}", File(folder, text).readText().isNotBlank())
        }
        val files = folder.walkTopDown().filter { it.isFile }.map { it.relativeTo(folder).invariantSeparatorsPath }.toSet()
        assertEquals(files - LicenceNotices.PATH, notices.entries.flatMap { it.texts }.toSet())
        assertEquals("the list is by title", notices.entries.size, notices.entries.distinctBy { it.title }.size)
    }

    @Test
    fun aTextIsSplitAtItsBlankLinesOnly() {
        assertEquals(listOf("  One\n  line", "two", "three"), paragraphs("\n  One\n  line\n\n\ntwo\n\nthree\n"))
        for (text in notices.entries.flatMap { it.texts }.toSet()) {
            val pieces = paragraphs(File(folder, text).readText())
            assertFalse("$text has a piece too long for a lazy list", pieces.any { it.count { char -> char == '\n' } > 40 })
        }
    }

    private fun problems(shipped: Set<String>, entries: List<LicenceEntry>): List<String> {
        val noticed = entries.flatMap { it.modules }.toSet()
        return (shipped - noticed).sorted().map { "no notice: $it" } + (noticed - shipped).sorted().map { "not shipped: $it" }
    }

    private fun file(property: String) = File(checkNotNull(System.getProperty(property)) { "$property is set by app/build.gradle.kts" })
}
