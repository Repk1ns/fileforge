package net.mimochodek.fileforge

import net.mimochodek.fileforge.exception.ContentMismatchException
import net.mimochodek.fileforge.exception.FileSizeExceededException
import net.mimochodek.fileforge.exception.UnsupportedFileTypeException
import net.mimochodek.fileforge.model.ContentSource
import net.mimochodek.fileforge.model.FileUpload
import net.mimochodek.fileforge.naming.YearUuidKeyGenerator
import net.mimochodek.fileforge.spi.BackendPutRequest
import net.mimochodek.fileforge.testsupport.Fixtures
import net.mimochodek.fileforge.testsupport.VersityGateway
import net.mimochodek.fileforge.validation.DefaultFileValidator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.testcontainers.junit.jupiter.Testcontainers
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.time.Duration
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The whole pipeline against a real S3-compatible endpoint (`versity/versitygw`),
 * plus what only S3 does: multipart uploads and presigned URLs.
 *
 * What a backend does with exact keys - existence, deletion, listing, not-found -
 * is the backend contract and lives in `S3StorageBackendContractTest`, which
 * runs the same suite as every other backend.
 *
 * Every test is self-contained in its own folder, so tests run in isolation and
 * in any order - a failure no longer cascades through the rest of the class.
 *
 * Requires a running Docker daemon; skipped otherwise.
 */
@Testcontainers(disabledWithoutDocker = true)
class FileForgeIntegrationTest {

    private val backend = VersityGateway.backend()

    private val storage = DefaultFileStorage(
        backend = backend,
        keyGenerator = YearUuidKeyGenerator(),
        validator = DefaultFileValidator(MAX_SIZE, listOf("application/pdf", "image/jpeg")),
        maxFileSize = MAX_SIZE,
        inMemoryThreshold = 128,
    )

    private fun folder(name: String) = "$name-${UUID.randomUUID()}"

    private fun store(folder: String, fileName: String = "report.pdf") =
        storage.store(FileUpload(fileName, ContentSource.Bytes(Fixtures.PDF), folder = folder))

    @Test
    fun `should store and report everything the consumer persists`() {
        val folder = folder("store")

        val stored = store(folder)

        assertTrue(Regex("${folder}/\\d{4}_$UUID_PATTERN\\.pdf").matches(stored.key), stored.key)
        assertEquals("application/pdf", stored.contentType)
        assertEquals(Fixtures.PDF.size.toLong(), stored.size)
        assertTrue(!stored.checksum.isNullOrBlank(), "the backend should report a checksum")
    }

    @Test
    fun `should round-trip content and metadata`() {
        val stored = store(folder("read"))

        val metadata = storage.metadata(stored.key)
        assertEquals("application/pdf", metadata.contentType)
        assertEquals(Fixtures.PDF.size.toLong(), metadata.size)
        assertContentEquals(Fixtures.PDF, storage.readBytes(stored.key))
    }

    @Test
    fun `should store a stream that spills to disk`() {
        val payload = Fixtures.PDF + ByteArray(4_096) { (it % 251).toByte() }

        val stored = storage.store(
            FileUpload("big.pdf", ContentSource.Stream(ByteArrayInputStream(payload), length = 1)),
        )

        assertEquals(payload.size.toLong(), stored.size)
        assertContentEquals(payload, storage.readBytes(stored.key))
    }

    @Test
    fun `should upload a large object in parts`() {
        // S3 rejects a single PutObject above 5 GiB. Exercised here with the real
        // 5 MiB minimum part size against a real endpoint, rather than a 5 GiB fixture.
        val partSize = 5L * 1024 * 1024
        val multipart = VersityGateway.backend(multipartThreshold = partSize, uploadPartSize = partSize)
        val payload = Fixtures.PDF + ByteArray((partSize + 1_024).toInt()) { (it % 251).toByte() }
        val key = "${folder("multipart")}/big.pdf"

        val result = multipart.put(
            BackendPutRequest(
                key = key,
                content = ByteArrayInputStream(payload),
                contentLength = payload.size.toLong(),
                contentType = "application/pdf",
            ),
        )

        assertEquals(payload.size.toLong(), result.size)
        assertEquals(payload.size.toLong(), storage.metadata(key).size)
        assertContentEquals(payload, storage.readBytes(key))
    }

    @Test
    fun `should serve a presigned download url`() {
        val stored = store(folder("presign"))

        val url = storage.downloadUrl(stored.key, Duration.ofMinutes(5))

        assertContentEquals(Fixtures.PDF, url.toURL().openStream().use { it.readBytes() })
    }

    @Test
    fun `should make a presigned url download under a name the caller chooses`() {
        // The library does not keep the uploaded name, so the download name comes
        // from the application's own record - which is the only place it lives.
        val stored = store(folder("disposition"))

        val url = storage.downloadUrl(stored.key, Duration.ofMinutes(5), downloadAs = "report.pdf")

        val connection = url.toURL().openConnection() as HttpURLConnection
        try {
            assertEquals(200, connection.responseCode)
            val disposition = connection.getHeaderField("Content-Disposition")
            assertTrue(disposition != null && disposition.contains("report.pdf"), "got: $disposition")
        } finally {
            connection.disconnect()
        }
    }

    @Test
    fun `should reject an upload that violates the policy`() {
        assertThrows<UnsupportedFileTypeException> {
            storage.store(FileUpload("notes.txt", ContentSource.Bytes("plain text".toByteArray())))
        }
        assertThrows<ContentMismatchException> {
            storage.store(FileUpload("fake.pdf", ContentSource.Bytes(Fixtures.JPEG), "application/pdf"))
        }
        assertThrows<FileSizeExceededException> {
            storage.store(FileUpload("huge.pdf", ContentSource.Bytes(Fixtures.PDF + ByteArray(MAX_SIZE.toInt()))))
        }
    }

    private companion object {
        const val MAX_SIZE = 64L * 1024
        const val UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    }
}
