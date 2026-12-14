package net.mimochodek.fileforge.autoconfigure

import net.mimochodek.fileforge.FileStorage
import net.mimochodek.fileforge.spi.StorageBackend
import net.mimochodek.fileforge.testsupport.InMemoryStorageBackend
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.isDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The `filesystem` provider's starter contract: activation by
 * `fileforge.provider`, fail-fast configuration errors, and staying out of the
 * way of S3 - in both directions.
 */
class FilesystemStorageAutoConfigurationTest {

    @TempDir
    lateinit var root: Path

    /** All backend auto-configurations, as in a consumer's application. */
    private val runner = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                S3StorageAutoConfiguration::class.java,
                FilesystemStorageAutoConfiguration::class.java,
                FileForgeAutoConfiguration::class.java,
            ),
        )

    private fun failureOf(vararg properties: String): String {
        var message = ""
        runner.withPropertyValues(*properties).run { context ->
            val failure = assertNotNull(context.startupFailure, "the context should have failed to start")
            message = failure.stackTraceToString()
        }
        return message
    }

    @Test
    fun `should wire the whole pipeline from a root alone`() {
        runner.withPropertyValues("fileforge.provider=filesystem", "fileforge.filesystem.root=$root").run { context ->
            context.startupFailure?.let { throw it }

            assertEquals("filesystem", context.getBean(StorageBackend::class.java).providerName)
            assertEquals(1, context.getBeanNamesForType(StorageBackend::class.java).size)
            assertEquals(1, context.getBeanNamesForType(FileStorage::class.java).size)
        }
    }

    @Test
    fun `should not build or bind anything of S3`() {
        // S3 properties that would fail binding if they were read at all.
        runner.withPropertyValues(
            "fileforge.provider=filesystem",
            "fileforge.filesystem.root=$root",
            "fileforge.s3.access-key=without-secret",
        ).run { context ->
            context.startupFailure?.let { throw it }

            assertTrue(context.getBeanNamesForType(S3Properties::class.java).isEmpty())
            assertTrue(context.getBeansOfType(S3StorageAutoConfiguration::class.java).isEmpty())
        }
    }

    @Test
    fun `should start without the AWS SDK on the classpath`() {
        runner.withClassLoader(FilteredClassLoader("software.amazon.awssdk"))
            .withPropertyValues("fileforge.provider=filesystem", "fileforge.filesystem.root=$root")
            .run { context ->
                context.startupFailure?.let { throw it }

                assertEquals("filesystem", context.getBean(StorageBackend::class.java).providerName)
            }
    }

    @Test
    fun `should stay inactive with the default provider`() {
        runner.withPropertyValues("fileforge.s3.bucket=my-bucket").run { context ->
            context.startupFailure?.let { throw it }

            assertEquals("s3", context.getBean(StorageBackend::class.java).providerName)
            assertTrue(context.getBeanNamesForType(FilesystemProperties::class.java).isEmpty())
        }
    }

    @Test
    fun `should bind every property`() {
        runner.withPropertyValues(
            "fileforge.provider=filesystem",
            "fileforge.filesystem.root=$root",
            "fileforge.filesystem.fsync=false",
            "fileforge.filesystem.directory-permissions=rwx------",
            "fileforge.filesystem.file-permissions=rw-------",
            "fileforge.filesystem.temp-max-age=30m",
        ).run { context ->
            context.startupFailure?.let { throw it }
            val properties = context.getBean(FilesystemProperties::class.java)

            assertEquals(root, properties.root)
            assertEquals(false, properties.fsync)
            assertEquals("rwx------", properties.directoryPermissions)
            assertEquals("rw-------", properties.filePermissions)
            assertEquals(Duration.ofMinutes(30), properties.tempMaxAge)
        }
    }

    @Test
    fun `should apply defaults suited to documents of record`() {
        runner.withPropertyValues("fileforge.provider=filesystem", "fileforge.filesystem.root=$root").run { context ->
            val properties = context.getBean(FilesystemProperties::class.java)

            assertEquals(false, properties.createRoot)
            assertEquals(true, properties.fsync)
            assertEquals("rwxr-x---", properties.directoryPermissions)
            assertEquals("rw-r-----", properties.filePermissions)
            assertEquals(Duration.ofHours(1), properties.tempMaxAge)
        }
    }

    @Test
    fun `should fail fast when the root is missing from the configuration`() {
        val message = failureOf("fileforge.provider=filesystem")

        assertTrue(message.contains("fileforge.filesystem.root must be configured"), message.take(500))
    }

    @Test
    fun `should fail fast when the root does not exist`() {
        val missing = root.resolve("not-mounted")

        val message = failureOf("fileforge.provider=filesystem", "fileforge.filesystem.root=$missing")

        assertTrue(message.contains("fileforge.filesystem.root '$missing' does not exist"), message.take(500))
        assertTrue(message.contains("fileforge.filesystem.create-root=true"), message.take(500))
    }

    @Test
    fun `should create the root when asked to`() {
        val missing = root.resolve("created/on/startup")

        runner.withPropertyValues(
            "fileforge.provider=filesystem",
            "fileforge.filesystem.root=$missing",
            "fileforge.filesystem.create-root=true",
        ).run { context ->
            context.startupFailure?.let { throw it }

            assertTrue(missing.isDirectory())
        }
    }

    @Test
    fun `should fail fast when the root is a file`() {
        val file = Files.writeString(root.resolve("a-file"), "x")

        val message = failureOf("fileforge.provider=filesystem", "fileforge.filesystem.root=$file")

        assertTrue(message.contains("fileforge.filesystem.root '$file' is not a directory"), message.take(500))
    }

    @Test
    fun `should fail fast on an invalid permission string`() {
        val message = failureOf(
            "fileforge.provider=filesystem",
            "fileforge.filesystem.root=$root",
            "fileforge.filesystem.file-permissions=rw-r--r",
        )

        assertTrue(message.contains("fileforge.filesystem.file-permissions must be nine characters"), message.take(500))
    }

    @Test
    fun `should fail fast on a non-positive temp age`() {
        val message = failureOf(
            "fileforge.provider=filesystem",
            "fileforge.filesystem.root=$root",
            "fileforge.filesystem.temp-max-age=0s",
        )

        assertTrue(message.contains("fileforge.filesystem.temp-max-age must be positive"), message.take(500))
    }

    @Test
    fun `should back off when the consumer publishes a backend`() {
        runner.withPropertyValues("fileforge.provider=filesystem")
            .withUserConfiguration(CustomBackend::class.java)
            .run { context ->
                context.startupFailure?.let { throw it }

                assertSame(CustomBackend.backend, context.getBean(StorageBackend::class.java))
                // No root needed - the filesystem backend never gets built.
                assertTrue(context.getBeanNamesForType(FilesystemProperties::class.java).isEmpty())
            }
    }

    @Configuration(proxyBeanMethods = false)
    class CustomBackend {

        @Bean
        fun storageBackend(): StorageBackend = backend

        companion object {
            val backend: StorageBackend = InMemoryStorageBackend()
        }
    }
}
