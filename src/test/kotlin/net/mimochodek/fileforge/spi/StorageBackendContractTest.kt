package net.mimochodek.fileforge.spi

import net.mimochodek.fileforge.exception.FileNotFoundStorageException
import net.mimochodek.fileforge.model.FilePage
import net.mimochodek.fileforge.testsupport.Fixtures
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What every [StorageBackend] promises, run against each of them: the in-memory
 * test double, the filesystem backend and a real S3 gateway.
 *
 * The SPI is the seam the whole library rests on, and its behaviour - not its
 * signatures - is what consumers depend on when they switch
 * `fileforge.provider`. Listing is where backends diverge most easily, so most
 * of this class is about S3's listing semantics, which every backend copies.
 *
 * Each test works below its own random prefix, so one shared bucket serves
 * every test and they run in any order.
 */
abstract class StorageBackendContractTest {

    /** The backend under test. May be shared between tests; keys never collide. */
    protected abstract fun backend(): StorageBackend

    private lateinit var backend: StorageBackend

    /** This test's own prefix, ending in `/`. */
    private lateinit var base: String

    @BeforeEach
    fun prepare() {
        backend = backend()
        base = "contract-${UUID.randomUUID()}/"
    }

    private fun put(
        key: String,
        bytes: ByteArray = Fixtures.PDF,
        contentType: String = "application/pdf",
        metadata: Map<String, String> = emptyMap(),
    ): BackendPutResult = backend.put(
        BackendPutRequest(
            key = base + key,
            content = ByteArrayInputStream(bytes),
            contentLength = bytes.size.toLong(),
            contentType = contentType,
            metadata = metadata,
        ),
    )

    private fun read(key: String): ByteArray = backend.get(base + key).use { it.stream.readBytes() }

    /** Lists below this test's prefix and strips it again, so expectations stay readable. */
    private fun list(
        prefix: String = "",
        limit: Int = 1000,
        pageToken: String? = null,
        delimiter: String? = null,
    ): FilePage {
        val page = backend.list(base + prefix, limit, pageToken, delimiter)
        return page.copy(
            keys = page.keys.map { it.removePrefix(base) },
            commonPrefixes = page.commonPrefixes.map { it.removePrefix(base) },
        )
    }

    /** Every page in order, following the tokens to the end. */
    private fun listAll(prefix: String = "", limit: Int, delimiter: String? = null): List<FilePage> {
        val pages = mutableListOf<FilePage>()
        var token: String? = null
        do {
            val page = list(prefix, limit, token, delimiter)
            pages += page
            token = page.nextPageToken
            check(pages.size <= 100) { "paging does not terminate" }
        } while (token != null)
        return pages
    }

    @Nested
    inner class ReadingAndWriting {

        @Test
        fun `should round-trip content, content type and metadata`() {
            val payload = Fixtures.PDF + ByteArray(10_000) { (it % 251).toByte() }

            val result = put("doc.pdf", payload, metadata = mapOf("owner" to "42", "source" to "upload"))

            assertEquals(payload.size.toLong(), result.size)
            assertTrue(!result.checksum.isNullOrBlank(), "a checksum should be reported")
            assertContentEquals(payload, read("doc.pdf"))

            val head = backend.head(base + "doc.pdf")
            assertEquals(base + "doc.pdf", head.key)
            assertEquals("application/pdf", head.contentType)
            assertEquals(payload.size.toLong(), head.size)
            assertEquals(result.checksum, head.checksum)
            assertNotNull(head.lastModified)
            assertEquals(mapOf("owner" to "42", "source" to "upload"), head.metadata)
        }

        @Test
        fun `should report the same metadata through get as through head`() {
            put("doc.pdf", metadata = mapOf("owner" to "42"))

            val viaGet = backend.get(base + "doc.pdf").use { it.metadata }
            val viaHead = backend.head(base + "doc.pdf")

            assertEquals(viaHead.contentType, viaGet.contentType)
            assertEquals(viaHead.size, viaGet.size)
            assertEquals(viaHead.checksum, viaGet.checksum)
            assertEquals(viaHead.metadata, viaGet.metadata)
        }

        @Test
        fun `should store an empty object`() {
            val result = put("empty.bin", ByteArray(0), "application/octet-stream")

            assertEquals(0, result.size)
            assertContentEquals(ByteArray(0), read("empty.bin"))
            assertEquals(0, backend.head(base + "empty.bin").size)
        }

        @Test
        fun `should overwrite an existing key completely`() {
            put("doc", Fixtures.PDF, "application/pdf", mapOf("owner" to "1", "stale" to "yes"))

            put("doc", Fixtures.PNG, "image/png", mapOf("owner" to "2"))

            assertContentEquals(Fixtures.PNG, read("doc"))
            val head = backend.head(base + "doc")
            assertEquals("image/png", head.contentType)
            assertEquals(Fixtures.PNG.size.toLong(), head.size)
            assertEquals(mapOf("owner" to "2"), head.metadata, "nothing of the old object may survive")
        }

        @Test
        fun `should report a missing key as not found`() {
            assertThrows<FileNotFoundStorageException> { backend.get(base + "missing.pdf") }
            assertThrows<FileNotFoundStorageException> { backend.head(base + "missing.pdf") }
            assertFalse(backend.exists(base + "missing.pdf"))
        }

        @Test
        fun `should name the key when it is not found`() {
            val thrown = assertThrows<FileNotFoundStorageException> { backend.get(base + "missing.pdf") }

            assertEquals(base + "missing.pdf", thrown.key)
        }

        @Test
        fun `should report existence`() {
            put("doc.pdf")

            assertTrue(backend.exists(base + "doc.pdf"))
            assertFalse(backend.exists(base + "doc"), "a prefix of a key is not a key")
        }

        @Test
        fun `should release the stream once the content is closed`() {
            put("doc.pdf")

            val content = backend.get(base + "doc.pdf")
            content.close()

            assertThrows<IOException> { content.stream.read() }
        }
    }

    @Nested
    inner class Deleting {

        @Test
        fun `should delete idempotently and report whether the object existed`() {
            put("doc.pdf")

            assertTrue(backend.delete(base + "doc.pdf"))
            assertFalse(backend.delete(base + "doc.pdf"))
            assertFalse(backend.exists(base + "doc.pdf"))
            assertThrows<FileNotFoundStorageException> { backend.get(base + "doc.pdf") }
        }

        @Test
        fun `should delete many objects, tolerating absent ones`() {
            listOf("a.pdf", "b.pdf", "nested/c.pdf").forEach { put(it) }

            backend.deleteAll(listOf(base + "a.pdf", base + "nested/c.pdf", base + "never-existed.pdf"))

            assertEquals(listOf("b.pdf"), list().keys)
        }

        @Test
        fun `should accept an empty batch`() {
            backend.deleteAll(emptyList())
        }

        @Test
        fun `should leave no empty folder behind`() {
            put("folder/only.pdf")
            put("loose.pdf")

            backend.delete(base + "folder/only.pdf")

            val page = list(delimiter = "/")
            assertEquals(listOf("loose.pdf"), page.keys)
            assertEquals(emptyList(), page.commonPrefixes, "S3 has no empty folders, so no backend may report one")
        }
    }

    @Nested
    inner class Listing {

        @Test
        fun `should list in the byte order of the keys, not in directory order`() {
            // `a-b` < `a.txt` < `a/b` < `a0` < `b` as bytes - a naive directory walk
            // visits `a/` before `a-b`, because it sees the directory as just `a`.
            val keys = listOf("b", "a0", "a/b", "a.txt", "a-b", "A")
            keys.forEach { put(it) }

            assertEquals(listOf("A", "a-b", "a.txt", "a/b", "a0", "b"), list().keys)
        }

        @Test
        fun `should treat the prefix as a string prefix rather than a folder`() {
            listOf("doc_1.pdf", "doc_2.pdf", "docs/x.pdf", "other.pdf").forEach { put(it) }

            assertEquals(listOf("doc_1.pdf", "doc_2.pdf"), list("doc_").keys)
            assertEquals(listOf("doc_1.pdf", "doc_2.pdf", "docs/x.pdf"), list("doc").keys)
            assertEquals(listOf("docs/x.pdf"), list("docs/").keys)
            assertEquals(emptyList(), list("nothing-here").keys)
        }

        @Test
        fun `should list nested keys without a delimiter`() {
            listOf("a/b/c.pdf", "a/d.pdf", "e.pdf").forEach { put(it) }

            val page = list()

            assertEquals(listOf("a/b/c.pdf", "a/d.pdf", "e.pdf"), page.keys)
            assertTrue(page.commonPrefixes.isEmpty())
            assertNull(page.nextPageToken)
        }

        @Test
        fun `should page through every key exactly once, in order`() {
            val keys = (1..5).map { "file-$it.pdf" }
            keys.shuffled().forEach { put(it) }

            val pages = listAll(limit = 2)

            assertEquals(listOf(2, 2, 1), pages.map { it.keys.size })
            assertEquals(keys, pages.flatMap { it.keys })
            assertTrue(pages.dropLast(1).all { it.hasMore })
            assertFalse(pages.last().hasMore)
        }

        @Test
        fun `should page across folders in key order`() {
            val keys = listOf("a/1.pdf", "a/2.pdf", "b.pdf", "c/1.pdf", "c/d/1.pdf")
            keys.shuffled().forEach { put(it) }

            assertEquals(keys, listAll(limit = 2).flatMap { it.keys })
        }

        @Test
        fun `should report no next page when the last page is exactly full`() {
            (1..4).forEach { put("file-$it.pdf") }

            val pages = listAll(limit = 2)

            assertEquals(2, pages.size)
            assertFalse(pages.last().hasMore)
        }

        @Test
        fun `should roll nested keys into common prefixes with a delimiter`() {
            listOf("loose.pdf", "nested/deep.pdf", "nested/deeper/x.pdf", "other/deep.pdf", "z.pdf")
                .forEach { put(it) }

            val page = list(delimiter = "/")

            assertEquals(listOf("loose.pdf", "z.pdf"), page.keys)
            assertEquals(listOf("nested/", "other/"), page.commonPrefixes)
            assertNull(page.nextPageToken)
        }

        @Test
        fun `should roll up below a prefix that is not a folder`() {
            listOf("doc_1/a.pdf", "doc_1/b.pdf", "doc_2.pdf", "docs/x.pdf").forEach { put(it) }

            val page = list("doc_", delimiter = "/")

            assertEquals(listOf("doc_2.pdf"), page.keys)
            assertEquals(listOf("doc_1/"), page.commonPrefixes)
        }

        @Test
        fun `should count keys and prefixes together and page with a delimiter`() {
            listOf("loose.pdf", "nested/deep.pdf", "nested/deeper/x.pdf", "other/deep.pdf", "z.pdf")
                .forEach { put(it) }

            val pages = listAll(limit = 2, delimiter = "/")

            assertTrue(pages.all { it.keys.size + it.commonPrefixes.size <= 2 }, "limit covers keys and prefixes")
            assertEquals(listOf("loose.pdf", "z.pdf"), pages.flatMap { it.keys })
            assertEquals(listOf("nested/", "other/"), pages.flatMap { it.commonPrefixes }, "each prefix exactly once")
            assertFalse(pages.last().hasMore)
        }

        @Test
        fun `should not repeat a rolled-up prefix on the next page`() {
            // The first page ends on a prefix with several keys below it; the next
            // page must continue after all of them.
            listOf("a/1.pdf", "a/2.pdf", "a/3.pdf", "b.pdf").forEach { put(it) }

            val pages = listAll(limit = 1, delimiter = "/")

            assertEquals(listOf("a/"), pages.flatMap { it.commonPrefixes })
            assertEquals(listOf("b.pdf"), pages.flatMap { it.keys })
        }

        @Test
        fun `should reject a non-positive limit`() {
            assertThrows<IllegalArgumentException> { backend.list(base, 0, null, null) }
        }
    }
}
