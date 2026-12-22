package app.pubky.nexus

import app.pubky.rustadapter.V1MediaRules

/**
 * The production [V1MediaNames]: the shared crate's rules, through `rust-adapter` ([V1MediaRules]), as the iPhone app
 * calls them. The JVM tests use a stand-in (`CrateRulesV1MediaNames`, `src/sharedTest/`) because they cannot load the
 * crate; `CrateV1MediaNamesTest` checks on a device that the two agree.
 */
object CrateV1MediaNames : V1MediaNames {
    override fun filename(uri: String): String? = V1MediaRules.filename(uri)

    override fun mediaType(filename: String): String = V1MediaRules.mediaType(filename)
}
