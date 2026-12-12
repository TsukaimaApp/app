package app.tsukaima.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Keeps docs/state-machines.md and the `State machine: <Name> (docs/state-machines.md#anchor)` KDoc markers under
 * app/src/main in sync, in both directions. Machines whose files belong to other work are catalogued with
 * `Marker | pending`; [pending] lists them, and an entry that gains its marker must leave the list, so it only shrinks.
 */
class StateMachineCatalogueTest {
    /** Catalogued, marker not added yet: their files are changed by other units, which add the marker. */
    private val pending = setOf("ChatReducer", "GatewayClient", "AgentStatus")

    private data class Entry(val name: String, val anchor: String, val file: String, val marker: String)

    private data class Marker(val name: String, val anchor: String, val file: String)

    // Gradle runs unit tests with working directory `app/`.
    private val root: File = System.getProperty("user.dir").let { dir -> listOf(File(dir), File(dir, "..")) }
        .firstOrNull { File(it, "docs/state-machines.md").isFile }
        ?: error("docs/state-machines.md not found from ${System.getProperty("user.dir")}")

    private val doc = File(root, "docs/state-machines.md").readLines()

    /** GitHub-style anchors of the doc's headings (lower case, spaces to hyphens, other punctuation dropped). */
    private val anchors = doc.filter { it.startsWith("#") }
        .map { it.trimStart('#').trim().lowercase().replace(' ', '-').filter { c -> c.isLetterOrDigit() || c == '-' } }
        .toSet()

    /** The `| Machine | Anchor | File | Form | Marker |` table: the rows after its header and separator. */
    private val catalogue: List<Entry> = run {
        val header = doc.indexOfFirst { it.startsWith("| Machine | Anchor | File |") }
        assertTrue("catalogue table not found", header >= 0)
        doc.drop(header + 2).takeWhile { it.startsWith("|") }.map { line ->
            val cells = line.trim('|').split('|').map(String::trim)
            Entry(name = cells[0], anchor = cells[1], file = cells[2], marker = cells[4])
        }
    }

    private val markers: List<Marker> = File(root, "app/src/main").walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .flatMap { file ->
            val path = file.relativeTo(root).invariantSeparatorsPath
            MARKER.findAll(file.readText()).map { Marker(it.groupValues[1], it.groupValues[2], path) }
        }.toList()

    @Test
    fun everyMarkerPointsAtAnAnchorAndACatalogueEntryForItsOwnFile() {
        for (m in markers) {
            assertTrue("$m: no heading #${m.anchor} in docs/state-machines.md", m.anchor in anchors)
            val entry = catalogue.singleOrNull { it.name == m.name }
            assertTrue("$m: not in the catalogue table", entry != null)
            assertEquals("$m: catalogue anchor", entry!!.anchor, m.anchor)
            assertEquals("$m: catalogue file", entry.file, m.file)
        }
    }

    @Test
    fun everyCatalogueEntryHasItsMarkerOrIsOnThePendingList() {
        assertTrue("catalogue is empty", catalogue.isNotEmpty())
        for (e in catalogue) {
            assertTrue("$e: no heading #${e.anchor}", e.anchor in anchors)
            assertTrue("$e: file does not exist", File(root, e.file).isFile)
            val marked = markers.any { it.name == e.name && it.file == e.file }
            when (e.marker) {
                "yes" -> assertTrue("$e: marker line missing in ${e.file}", marked)
                "pending" -> {
                    assertTrue("$e: Marker is pending but not on the test's pending list", e.name in pending)
                    assertTrue("$e: has its marker now; set Marker to yes and drop it from the pending list", !marked)
                }
                else -> error("$e: Marker must be yes or pending")
            }
        }
    }

    @Test
    fun thePendingListNamesOnlyEntriesCataloguedAsPending() {
        assertEquals(pending, catalogue.filter { it.marker == "pending" }.map { it.name }.toSet())
    }

    private companion object {
        val MARKER = Regex("""State machine: (\w+) \(docs/state-machines\.md#([a-z0-9-]+)\)""")
    }
}
