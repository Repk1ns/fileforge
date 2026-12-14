package net.mimochodek.fileforge.internal.filesystem

import net.mimochodek.fileforge.exception.FileNotFoundStorageException
import net.mimochodek.fileforge.exception.FileStorageException
import net.mimochodek.fileforge.exception.PresignNotSupportedException
import net.mimochodek.fileforge.exception.StorageUnavailableException
import net.mimochodek.fileforge.spi.BackendPutRequest
import net.mimochodek.fileforge.testsupport.Fixtures
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.HexFormat
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What only the filesystem backend has to get right. Its SPI behaviour is in
 * [FilesystemStorageBackendContractTest], shared with every other backend.
 */
class FilesystemStorageBackendTest {

    @TempDir
    lateinit var root: Path

    private val backend by lazy { FilesystemStorageBackend(root) }

    private val tmp: Path get() = root.resolve(".fileforge/tmp")

    private val meta: Path get() = root.resolve(".fileforge/meta")

    private fun put(key: String, bytes: ByteArray = Fixtures.PDF, contentType: String = "application/pdf") =
        backend.put(BackendPutRequest(key, ByteArrayInputStream(bytes), bytes.size.toLong(), contentType))

    /** Every regular file under the root, as `/`-separated relative paths. */
    private fun filesOnDisk(): List<String> = Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) }
            .map { root.relativize(it).toString().replace('\\', '/') }
            .sorted()
            .toList()
    }

    @Nested
    inner class Layout {

        @Test
        fun `should store content under the key and a sidecar beside it`() {
            put("documents/2026_a.pdf")

            assertEquals(
                listOf(".fileforge/meta/documents/2026_a.pdf.properties", "documents/2026_a.pdf"),
                filesOnDisk(),
            )
            assertContentEquals(Fixtures.PDF, root.resolve("documents/2026_a.pdf").readBytes())
        }

        @Test
        fun `should report the SHA-256 of the content as lowercase hex`() {
            val result = put("a.pdf")

            assertEquals(sha256(Fixtures.PDF), result.checksum)
            assertEquals(sha256(Fixtures.PDF), backend.head("a.pdf").checksum)
        }

        @Test
        fun `should keep non-ascii metadata intact`() {
            backend.put(
                BackendPutRequest(
                    "a.pdf",
                    ByteArrayInputStream(Fixtures.PDF),
                    Fixtures.PDF.size.toLong(),
                    "application/pdf",
                    mapOf("title" to "Zpráva č. 1 = ✓", "with=equals" to "x"),
                ),
            )

            assertEquals(mapOf("title" to "Zpráva č. 1 = ✓", "with=equals" to "x"), backend.head("a.pdf").metadata)
        }

        @Test
        fun `should remove now-empty folders on delete, up to but not including the root`() {
            put("a/b/c.pdf")

            backend.delete("a/b/c.pdf")

            assertFalse(root.resolve("a").exists())
            assertFalse(meta.resolve("a").exists())
            assertTrue(root.isDirectory())
            assertTrue(tmp.isDirectory(), "the storage's own directories stay")
        }

        @Test
        fun `should keep folders that still hold other objects`() {
            put("a/b/c.pdf")
            put("a/d.pdf")

            backend.delete("a/b/c.pdf")

            assertFalse(root.resolve("a/b").exists())
            assertTrue(root.resolve("a/d.pdf").exists())
        }

        @Test
        fun `should identify itself and refuse to presign`() {
            assertEquals("filesystem", backend.providerName)

            val thrown = assertThrows<PresignNotSupportedException> {
                backend.presignGet("a.pdf", Duration.ofMinutes(5), null)
            }
            assertEquals("filesystem", thrown.provider)
            assertTrue(thrown.message!!.contains("stream"), thrown.message)
        }
    }

    @Nested
    inner class Keys {

        @ParameterizedTest(name = "[{index}] \"{0}\"")
        @ValueSource(
            strings = [
                "",
                "/etc/passwd",
                "a\\b",
                "..\\..\\evil",
                "a//b",
                "a/",
                "/",
                ".",
                "..",
                "./a",
                "a/./b",
                "../a",
                "a/../b",
                "a/../../b",
                "a/..",
                ".fileforge",
                ".fileforge/meta/a.pdf.properties",
                ".fileforge/tmp/x",
                "nul\u0000byte",
            ],
        )
        fun `should reject the key for every operation, naming it`(key: String) {
            val operations = listOf<() -> Any?>(
                { put(key) },
                { backend.get(key) },
                { backend.head(key) },
                { backend.exists(key) },
                { backend.delete(key) },
                { backend.deleteAll(listOf(key)) },
            )

            operations.forEach { operation ->
                val thrown = assertThrows<FileStorageException> { operation() }
                assertTrue(thrown.message!!.contains("'$key'"), "message must name the key: ${thrown.message}")
                assertFalse(thrown.message!!.contains(root.toString()), "message must not reveal the root")
            }
            assertEquals(emptyList(), filesOnDisk(), "nothing may have been written anywhere")
        }

        @Test
        fun `should accept keys that merely look unusual`() {
            listOf("a..b.pdf", ".hidden", "x/.fileforge", "dir.with.dots/file", "mezera a diakritika ž.pdf")
                .forEach { key ->
                    put(key)
                    assertTrue(backend.exists(key), key)
                }
        }

        @Test
        fun `should never list the reserved folder`() {
            put("a.pdf")
            Files.writeString(tmp.resolve("leftover.tmp"), "x")

            val page = backend.list("", 1000, null, null)
            val dotPage = backend.list(".", 1000, null, "/")

            assertEquals(listOf("a.pdf"), page.keys)
            assertEquals(emptyList(), dotPage.keys + dotPage.commonPrefixes)
        }

        @Test
        fun `should refuse to store where a file already occupies a folder`() {
            put("a")

            val thrown = assertThrows<FileStorageException> { put("a/b.pdf") }

            assertTrue(thrown.message!!.contains("'a/b.pdf'"), thrown.message)
            assertTrue(backend.exists("a"), "the existing object is untouched")
        }

        @Test
        fun `should refuse to store where a folder occupies the key`() {
            put("a/b.pdf")

            assertThrows<FileStorageException> { put("a") }
            assertTrue(backend.exists("a/b.pdf"))
        }

        @Test
        fun `should report a folder as no object`() {
            put("a/b.pdf")

            assertFalse(backend.exists("a"))
            assertThrows<FileNotFoundStorageException> { backend.get("a") }
            assertFalse(backend.delete("a"))
            assertTrue(backend.exists("a/b.pdf"))
        }
    }

    @Nested
    inner class SymbolicLinks {

        @TempDir
        lateinit var outside: Path

        private fun linkOrSkip(link: Path, target: Path) {
            try {
                Files.createSymbolicLink(link, target)
            } catch (e: Exception) {
                assumeTrue(false, "symbolic links are not available here: $e")
            }
        }

        @Test
        fun `should not read through a folder link that escapes the root`() {
            Files.writeString(outside.resolve("secret.txt"), "secret")
            linkOrSkip(root.resolve("escape"), outside)

            assertThrows<FileStorageException> { backend.get("escape/secret.txt") }
            assertThrows<FileStorageException> { backend.head("escape/secret.txt") }
            assertThrows<FileStorageException> { backend.delete("escape/secret.txt") }
            assertTrue(outside.resolve("secret.txt").exists(), "nothing outside the root is deleted")
        }

        @Test
        fun `should not write through a folder link that escapes the root`() {
            linkOrSkip(root.resolve("escape"), outside)

            assertThrows<FileStorageException> { put("escape/planted.pdf") }

            assertEquals(emptyList(), outside.listDirectoryEntries())
        }

        @Test
        fun `should treat a file link as no object`() {
            Files.writeString(outside.resolve("secret.txt"), "secret")
            linkOrSkip(root.resolve("secret.txt"), outside.resolve("secret.txt"))

            assertFalse(backend.exists("secret.txt"))
            assertThrows<FileNotFoundStorageException> { backend.get("secret.txt") }
        }

        @Test
        fun `should not list links of either kind`() {
            Files.writeString(outside.resolve("secret.txt"), "secret")
            put("real.pdf")
            linkOrSkip(root.resolve("dir-link"), outside)
            linkOrSkip(root.resolve("file-link"), outside.resolve("secret.txt"))

            assertEquals(listOf("real.pdf"), backend.list("", 1000, null, null).keys)
            assertEquals(emptyList(), backend.list("", 1000, null, "/").commonPrefixes)
        }

        @Test
        fun `should accept a root that is itself a link`() {
            val real = outside.resolve("real-root").createDirectories()
            val link = root.resolve("root-link")
            linkOrSkip(link, real)

            val linked = FilesystemStorageBackend(link)
            linked.put(BackendPutRequest("a.pdf", ByteArrayInputStream(Fixtures.PDF), Fixtures.PDF.size.toLong(), "application/pdf"))

            assertTrue(real.resolve("a.pdf").exists())
            assertContentEquals(Fixtures.PDF, linked.get("a.pdf").use { it.stream.readBytes() })
        }
    }

    @Nested
    inner class FailedWrites {

        @Test
        fun `should leave nothing behind when the source stream fails`() {
            val failing = object : InputStream() {
                var served = 0

                override fun read(): Int = if (served++ < 10_000) 7 else throw IOException("client went away")
            }

            val thrown = assertThrows<FileStorageException> {
                backend.put(BackendPutRequest("a/b.pdf", failing, 20_000, "application/pdf"))
            }

            assertFalse(thrown is StorageUnavailableException, "a failing source is not the storage failing")
            assertFalse(backend.exists("a/b.pdf"))
            assertEquals(emptyList(), filesOnDisk(), "no partial file under the key, no temp file")
        }

        @Test
        fun `should keep the previous object when an overwrite fails while streaming`() {
            put("a.pdf", Fixtures.PDF)
            val failing = object : InputStream() {
                override fun read(): Int = throw IOException("client went away")
            }

            assertThrows<FileStorageException> {
                backend.put(BackendPutRequest("a.pdf", failing, 10, "application/pdf"))
            }

            assertContentEquals(Fixtures.PDF, backend.get("a.pdf").use { it.stream.readBytes() })
            assertEquals("application/pdf", backend.head("a.pdf").contentType)
            assertEquals(emptyList(), tmp.listDirectoryEntries())
        }

        @Test
        fun `should reject content shorter than declared`() {
            assertThrows<FileStorageException> {
                backend.put(BackendPutRequest("a.pdf", ByteArrayInputStream(Fixtures.PDF), 1_000, "application/pdf"))
            }

            assertEquals(emptyList(), filesOnDisk())
        }

        @Test
        fun `should close the source stream on success and on failure`() {
            val ok = ClosableStream(Fixtures.PDF)
            backend.put(BackendPutRequest("ok.pdf", ok, Fixtures.PDF.size.toLong(), "application/pdf"))
            assertTrue(ok.closed)

            val invalid = ClosableStream(Fixtures.PDF)
            assertThrows<FileStorageException> {
                backend.put(BackendPutRequest("../bad.pdf", invalid, Fixtures.PDF.size.toLong(), "application/pdf"))
            }
            assertTrue(invalid.closed)
        }

        @Test
        fun `should report a storage failure as unavailable, without revealing the root`() {
            // The temp folder replaced by a file: every write fails with an I/O error.
            backend.exists("warm-up")
            Files.delete(tmp)
            Files.writeString(tmp, "in the way")

            val thrown = assertThrows<StorageUnavailableException> { put("a.pdf") }

            assertTrue(thrown.message!!.contains("'a.pdf'"), thrown.message)
            assertFalse(thrown.message!!.contains(root.toString()), thrown.message)
            assertTrue(thrown.cause is IOException)
            assertFalse(root.resolve("a.pdf").exists())
        }
    }

    @Nested
    inner class MissingSidecar {

        @Test
        fun `should derive what it can when the sidecar is gone`() {
            put("docs/report.pdf")
            Files.delete(meta.resolve("docs/report.pdf.properties"))

            val head = backend.head("docs/report.pdf")

            assertEquals("application/pdf", head.contentType, "from the extension")
            assertNull(head.checksum)
            assertEquals(emptyMap(), head.metadata)
            assertEquals(Fixtures.PDF.size.toLong(), head.size)
            assertContentEquals(Fixtures.PDF, backend.get("docs/report.pdf").use { it.stream.readBytes() })
        }

        @Test
        fun `should serve a file copied in by hand`() {
            root.resolve("scans").createDirectories()
            root.resolve("scans/page.jpg").writeBytes(Fixtures.JPEG)
            root.resolve("scans/blob").writeBytes(byteArrayOf(1, 2, 3))

            assertEquals("image/jpeg", backend.head("scans/page.jpg").contentType)
            assertEquals("application/octet-stream", backend.head("scans/blob").contentType)
            assertEquals(listOf("scans/blob", "scans/page.jpg"), backend.list("scans/", 10, null, null).keys)
        }

        @Test
        fun `should report missing content as not found even when a sidecar exists`() {
            put("a.pdf")
            Files.delete(root.resolve("a.pdf"))

            assertThrows<FileNotFoundStorageException> { backend.get("a.pdf") }
            assertThrows<FileNotFoundStorageException> { backend.head("a.pdf") }
            assertFalse(backend.exists("a.pdf"))
            assertFalse(backend.delete("a.pdf"))
            assertFalse(meta.resolve("a.pdf.properties").exists(), "the orphaned sidecar is cleaned up")
        }

        @Test
        fun `should ignore a corrupt sidecar`() {
            put("a.pdf")
            Files.writeString(meta.resolve("a.pdf.properties"), "contentType=\\uZZZZ")

            assertEquals("application/pdf", backend.head("a.pdf").contentType)
        }
    }

    @Nested
    inner class Startup {

        @Test
        fun `should remove unfinished writes older than the configured age`() {
            val now = Instant.parse("2026-12-14T12:00:00Z")
            tmp.createDirectories()
            val stale = tmp.resolve("write-stale.tmp").also { Files.writeString(it, "x") }
            val fresh = tmp.resolve("write-fresh.tmp").also { Files.writeString(it, "x") }
            Files.setLastModifiedTime(stale, FileTime.from(now.minus(Duration.ofMinutes(61))))
            Files.setLastModifiedTime(fresh, FileTime.from(now.minus(Duration.ofMinutes(59))))

            FilesystemStorageBackend(root, tempMaxAge = Duration.ofHours(1), clock = Clock.fixed(now, ZoneOffset.UTC))

            assertFalse(stale.exists())
            assertTrue(fresh.exists(), "possibly a write still in flight")
        }

        @Test
        fun `should create its own folders in an empty root`() {
            FilesystemStorageBackend(root)

            assertTrue(tmp.isDirectory())
            assertTrue(meta.isDirectory())
        }
    }

    @Nested
    inner class Permissions {

        private fun posixOrSkip() =
            assumeTrue("posix" in root.fileSystem.supportedFileAttributeViews(), "no POSIX permissions here")

        private fun permissionsOf(path: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

        @Test
        fun `should apply the configured permissions to everything it creates`() {
            posixOrSkip()
            val backend = FilesystemStorageBackend(
                root,
                directoryPermissions = PosixFilePermissions.fromString("rwxr-x---"),
                filePermissions = PosixFilePermissions.fromString("rw-r-----"),
            )

            backend.put(
                BackendPutRequest("a/b/c.pdf", ByteArrayInputStream(Fixtures.PDF), Fixtures.PDF.size.toLong(), "application/pdf"),
            )

            assertEquals("rwxr-x---", permissionsOf(root.resolve("a")))
            assertEquals("rwxr-x---", permissionsOf(root.resolve("a/b")))
            assertEquals("rw-r-----", permissionsOf(root.resolve("a/b/c.pdf")))
            assertEquals("rw-r-----", permissionsOf(meta.resolve("a/b/c.pdf.properties")))
        }

        @Test
        fun `should apply them regardless of the umask`() {
            posixOrSkip()
            val backend = FilesystemStorageBackend(
                root,
                directoryPermissions = PosixFilePermissions.fromString("rwxrwxrwx"),
                filePermissions = PosixFilePermissions.fromString("rw-rw-rw-"),
            )

            backend.put(BackendPutRequest("d/e.pdf", ByteArrayInputStream(Fixtures.PDF), Fixtures.PDF.size.toLong(), "application/pdf"))

            assertEquals("rwxrwxrwx", permissionsOf(root.resolve("d")))
            assertEquals("rw-rw-rw-", permissionsOf(root.resolve("d/e.pdf")))
        }
    }

    @Nested
    inner class LargeFiles {

        @Test
        fun `should stream a 50 MB file without holding it in memory`() {
            val size = 50L * 1024 * 1024
            val digest = MessageDigest.getInstance("SHA-256")
            val generated = GeneratedStream(size, digest)

            val result = backend.put(BackendPutRequest("big/file.bin", generated, size, "application/octet-stream"))

            assertEquals(size, result.size)
            assertEquals(HexFormat.of().formatHex(digest.digest()), result.checksum)
            assertEquals(size, Files.size(root.resolve("big/file.bin")))
            assertTrue(generated.largestRead <= 1024 * 1024, "read in chunks, not at once: ${generated.largestRead}")

            val readBack = MessageDigest.getInstance("SHA-256")
            backend.get("big/file.bin").use { content ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = content.stream.read(buffer)
                    if (read < 0) break
                    readBack.update(buffer, 0, read)
                }
            }
            assertEquals(result.checksum, HexFormat.of().formatHex(readBack.digest()))
        }
    }

    @Nested
    inner class Ordering {

        @Test
        fun `should order keys by UTF-8 bytes, not by UTF-16 units`() {
            // U+FFFD is EF BF BD in UTF-8, U+1F600 is F0 9F 98 80: the emoji sorts
            // last by bytes, but first by UTF-16 units (D83D < FFFD).
            put("x-�")
            put("x-😀")
            put("x-z")

            assertEquals(
                listOf("x-z", "x-�", "x-😀"),
                backend.list("x-", 10, null, null).keys,
            )
            assertTrue(KeyListing.compareKeys("�", "😀") < 0)
            assertTrue("�" > "😀", "the trap this guards against")
        }

        @Test
        fun `should page with a non-slash delimiter`() {
            listOf("a_1/x", "a_1/y", "a_2", "b").forEach { put(it) }

            val first = backend.list("", 1, null, "_")
            val second = backend.list("", 1, first.nextPageToken, "_")

            assertEquals(listOf("a_"), first.commonPrefixes)
            assertEquals(listOf("b"), second.keys)
            assertNull(second.nextPageToken)
        }

        @Test
        fun `should skip empty folders left behind by something else`() {
            put("a.pdf")
            root.resolve("empty/deeper").createDirectories()

            val page = backend.list("", 10, null, "/")

            assertEquals(listOf("a.pdf"), page.keys)
            assertEquals(emptyList(), page.commonPrefixes)
        }
    }

    private class ClosableStream(bytes: ByteArray) : InputStream() {
        private val delegate = ByteArrayInputStream(bytes)
        var closed = false

        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

        override fun close() {
            closed = true
        }
    }

    /** [size] pseudo-random bytes, produced on demand and fed to [digest] as they go. */
    private class GeneratedStream(private val size: Long, private val digest: MessageDigest) : InputStream() {
        private var position = 0L
        var largestRead = 0

        override fun read(): Int {
            val buffer = ByteArray(1)
            return if (read(buffer, 0, 1) < 0) -1 else buffer[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= size) return -1
            val count = minOf(len.toLong(), size - position).toInt()
            for (i in 0 until count) b[off + i] = ((position + i) * 31 % 251).toByte()
            digest.update(b, off, count)
            position += count
            largestRead = maxOf(largestRead, count)
            return count
        }
    }

    private companion object {
        fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}
