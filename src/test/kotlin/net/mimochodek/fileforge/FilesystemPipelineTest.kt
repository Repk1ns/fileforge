package net.mimochodek.fileforge

import net.mimochodek.fileforge.autoconfigure.FileForgeAutoConfiguration
import net.mimochodek.fileforge.autoconfigure.FilesystemStorageAutoConfiguration
import net.mimochodek.fileforge.autoconfigure.S3StorageAutoConfiguration
import net.mimochodek.fileforge.exception.ContentMismatchException
import net.mimochodek.fileforge.exception.FileNotFoundStorageException
import net.mimochodek.fileforge.exception.PresignNotSupportedException
import net.mimochodek.fileforge.exception.UnsupportedFileTypeException
import net.mimochodek.fileforge.testsupport.Fixtures
import net.mimochodek.fileforge.web.store
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.mock.web.MockMultipartFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A consumer with nothing but the configuration the filesystem provider was
 * built for - and no code of its own - stores, reads, lists and deletes files
 * on disk, and is protected exactly as on S3.
 *
 * The whole pipeline runs: profile, size limit, whitelist, magic bytes, key
 * generation, the `MultipartFile` entry point.
 */
class FilesystemPipelineTest {

    @TempDir
    lateinit var root: Path

    /** The `application.yaml` of a consumer storing documents of record on a volume. */
    private val runner by lazy {
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    S3StorageAutoConfiguration::class.java,
                    FilesystemStorageAutoConfiguration::class.java,
                    FileForgeAutoConfiguration::class.java,
                ),
            )
            .withPropertyValues(
                "fileforge.provider=filesystem",
                "fileforge.filesystem.root=$root",
                "fileforge.validation.max-file-size=20MB",
                "fileforge.validation.allowed-mime-types=" + listOf(
                    "application/pdf", "image/jpeg", "image/png", DOC, DOCX,
                ).joinToString(","),
                "fileforge.profiles.documents.folder=documents",
            )
    }

    private fun withStorage(block: (FileStorage) -> Unit) {
        runner.run { context ->
            context.startupFailure?.let { throw it }
            block(context.getBean(FileStorage::class.java))
        }
    }

    @Test
    fun `should store the documented file types on disk under the profile folder`() = withStorage { storage ->
        val cases = listOf(
            Triple("statute.pdf", "application/pdf", Fixtures.PDF),
            Triple("photo.jpg", "image/jpeg", Fixtures.JPEG),
            Triple("plan.png", "image/png", Fixtures.PNG),
            Triple("minutes.doc", DOC, Fixtures.OLE2),
            Triple("minutes.docx", DOCX, Fixtures.ZIP),
        )

        cases.forEach { (name, type, bytes) ->
            val stored = storage.store(MockMultipartFile("file", name, type, bytes), profile = "documents")

            assertTrue(stored.key.startsWith("documents/"), stored.key)
            assertEquals(type, stored.contentType)
            assertContentEquals(bytes, root.resolve(stored.key).readBytes(), "$name is a plain file on disk")
            assertEquals(64, stored.checksum!!.length, "SHA-256 hex")
        }
    }

    @Test
    fun `should detect Office types when the client declares none`() = withStorage { storage ->
        val docx = storage.store(MockMultipartFile("file", "minutes.docx", null, Fixtures.ZIP), profile = "documents")
        val doc = storage.store(MockMultipartFile("file", "minutes.doc", null, Fixtures.OLE2), profile = "documents")

        assertEquals(DOCX, docx.contentType)
        assertEquals(DOC, doc.contentType)
        assertEquals(DOCX, storage.metadata(docx.key).contentType, "the type survives on disk")
    }

    @Test
    fun `should read, list and delete what it stored`() = withStorage { storage ->
        val stored = storage.store(MockMultipartFile("file", "statute.pdf", "application/pdf", Fixtures.PDF), profile = "documents")

        assertContentEquals(Fixtures.PDF, storage.readBytes(stored.key))
        storage.read(stored.key) { content -> assertEquals("application/pdf", content.metadata.contentType) }
        assertEquals(stored.checksum, storage.metadata(stored.key).checksum)
        assertEquals(listOf(stored.key), storage.list("documents/").keys)
        assertEquals(listOf("documents/"), storage.list("", delimiter = "/").commonPrefixes)

        assertTrue(storage.delete(stored.key))
        assertFalse(storage.exists(stored.key))
        assertThrows<FileNotFoundStorageException> { storage.readBytes(stored.key) }
        assertFalse(root.resolve("documents").exists(), "no empty folder is left behind")
    }

    @Test
    fun `should reject a spoofed file exactly as on S3, writing nothing`() = withStorage { storage ->
        // A JPEG renamed to .pdf, and an executable-ish blob claiming to be a .docx.
        assertThrows<ContentMismatchException> {
            storage.store(MockMultipartFile("file", "invoice.pdf", "application/pdf", Fixtures.JPEG), profile = "documents")
        }
        assertThrows<ContentMismatchException> {
            storage.store(MockMultipartFile("file", "report.docx", DOCX, "MZ not a zip".toByteArray()), profile = "documents")
        }
        assertThrows<UnsupportedFileTypeException> {
            storage.store(MockMultipartFile("file", "notes.txt", "text/plain", "hello".toByteArray()), profile = "documents")
        }

        val written = Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) }.map { root.relativize(it).toString() }.toList()
        }
        assertEquals(emptyList(), written)
    }

    @Test
    fun `should refuse download URLs and point to streaming instead`() = withStorage { storage ->
        val stored = storage.store(MockMultipartFile("file", "statute.pdf", "application/pdf", Fixtures.PDF), profile = "documents")

        val thrown = assertThrows<PresignNotSupportedException> { storage.downloadUrl(stored.key) }

        assertEquals("filesystem", thrown.provider)
    }

    private companion object {
        const val DOC = "application/msword"
        const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    }
}
