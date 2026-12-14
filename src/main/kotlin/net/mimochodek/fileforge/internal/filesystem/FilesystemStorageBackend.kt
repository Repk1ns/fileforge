package net.mimochodek.fileforge.internal.filesystem

import net.mimochodek.fileforge.exception.FileNotFoundStorageException
import net.mimochodek.fileforge.exception.FileStorageException
import net.mimochodek.fileforge.exception.PresignNotSupportedException
import net.mimochodek.fileforge.exception.StorageUnavailableException
import net.mimochodek.fileforge.model.FileContent
import net.mimochodek.fileforge.model.FileMetadata
import net.mimochodek.fileforge.model.FilePage
import net.mimochodek.fileforge.spi.BackendPutRequest
import net.mimochodek.fileforge.spi.BackendPutResult
import net.mimochodek.fileforge.spi.StorageBackend
import net.mimochodek.fileforge.validation.ContentTypeDetector
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.HexFormat
import java.util.Properties

/**
 * [StorageBackend] on a local directory: one node, one disk, no object store.
 *
 * Layout under [root]:
 *
 * ```
 * <root>/
 * ├── <key>                              content, e.g. documents/2026_1f7a….pdf
 * ├── .fileforge/tmp/                    in-flight writes, never visible as objects
 * └── .fileforge/meta/<key>.properties   sidecar: content type, checksum, metadata
 * ```
 *
 * Guarantees, each of which a test holds it to:
 *
 * - **No partial file under a key.** Content is streamed into `.fileforge/tmp/`
 *   on the same filesystem, forced to disk, and moved into place atomically.
 * - **No path outside the root.** Keys are validated segment by segment, the
 *   resolved path must stay below the root, and symbolic links are never
 *   followed out of it.
 * - **`.fileforge/` is reserved**: no key can name it and no listing shows it.
 *
 * The content file is the source of truth. A missing sidecar - a file copied
 * in by hand, or a crash between the two moves - degrades to the type the
 * extension implies and no checksum, never to an error.
 *
 * Every failure surfaces as the library's exception hierarchy. Messages name the
 * key, never the absolute path: the root is an internal detail that has no
 * business in an HTTP response, so paths are left to the cause.
 */
internal class FilesystemStorageBackend(
    root: Path,
    private val fsync: Boolean = true,
    /** `null` leaves directory permissions to the umask. Ignored on non-POSIX filesystems. */
    private val directoryPermissions: Set<PosixFilePermission>? = null,
    /** `null` leaves file permissions to the defaults. Ignored on non-POSIX filesystems. */
    private val filePermissions: Set<PosixFilePermission>? = null,
    /** In-flight writes older than this are leftovers of a crash and removed on construction. */
    tempMaxAge: Duration = DEFAULT_TEMP_MAX_AGE,
    private val clock: Clock = Clock.systemUTC(),
) : StorageBackend {

    /** The real path: everything below is resolved against it and checked to stay in it. */
    private val root: Path = try {
        root.toRealPath()
    } catch (e: IOException) {
        throw StorageUnavailableException("The storage root is not accessible", e)
    }

    private val tmpDir: Path = this.root.resolve(RESERVED).resolve("tmp")

    private val metaDir: Path = this.root.resolve(RESERVED).resolve("meta")

    private val posix: Boolean = "posix" in this.root.fileSystem.supportedFileAttributeViews()

    override val providerName: String get() = PROVIDER

    init {
        storage("prepare the storage root", key = null) {
            createDirectories(tmpDir, key = null)
            createDirectories(metaDir, key = null)
        }
        removeStaleTempFiles(tempMaxAge)
    }

    // ---------------------------------------------------------------- writing

    override fun put(request: BackendPutRequest): BackendPutResult {
        val key = request.key
        // Closed here whatever happens (I3); the caller closing it again is harmless.
        request.content.use { input ->
            val target = contentPath(key)
            val sidecar = sidecarPath(key)
            return storage("store", key) {
                if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) throw conflict(key)

                val tmp = newTempFile()
                val written = try {
                    val copied = writeTo(tmp) { out -> copyWithDigest(input, out, key) }
                    if (copied.size != request.contentLength) {
                        throw FileStorageException(
                            "Content for '$key' was ${copied.size} bytes, but ${request.contentLength} were declared",
                        )
                    }
                    // The old sidecar describes the content about to be replaced:
                    // gone before the swap, so it can never describe the new one.
                    Files.deleteIfExists(sidecar)
                    moveIntoPlace(tmp, target, key)
                    copied
                } catch (e: Throwable) {
                    deleteQuietly(tmp)
                    throw e
                }

                try {
                    writeSidecar(sidecar, key, Sidecar(request.contentType, written.checksum, request.metadata))
                } catch (e: Throwable) {
                    // A put either stores the object with its description or
                    // reports failure with nothing under the key.
                    deleteQuietly(target)
                    throw e
                }
                BackendPutResult(size = written.size, checksum = written.checksum)
            }
        }
    }

    private class Written(val size: Long, val checksum: String)

    private fun copyWithDigest(input: InputStream, out: OutputStream, key: String): Written {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(COPY_BUFFER)
        var total = 0L
        while (true) {
            // A failing source is the caller's stream, not the storage: it must
            // not be reported as the storage being unavailable.
            val read = try {
                input.read(buffer)
            } catch (e: IOException) {
                throw FileStorageException("Failed to read the content to store under '$key'", e)
            }
            if (read < 0) break
            digest.update(buffer, 0, read)
            out.write(buffer, 0, read)
            total += read
        }
        return Written(total, HexFormat.of().formatHex(digest.digest()))
    }

    private fun newTempFile(): Path {
        val tmp = Files.createTempFile(tmpDir, "write-", ".tmp")
        applyPermissions(tmp, filePermissions)
        return tmp
    }

    /** Streams [write]'s output into [file] and forces it to disk before returning. */
    private fun <T> writeTo(file: Path, write: (OutputStream) -> T): T =
        FileChannel.open(file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
            val out = Channels.newOutputStream(channel).buffered(COPY_BUFFER)
            val result = write(out)
            out.flush()
            if (fsync) channel.force(true)
            result
        }

    /**
     * Atomically replaces [target] with [tmp], creating parent directories.
     *
     * Retried a few times on a vanished parent, because a concurrent delete
     * prunes directories it has just emptied - possibly the very one this move
     * is about to land in.
     */
    private fun moveIntoPlace(tmp: Path, target: Path, key: String) {
        var attempt = 1
        while (true) {
            createDirectories(target.parent, key)
            checkInsideRoot(target.parent, key)
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                break
            } catch (e: NoSuchFileException) {
                if (attempt++ >= MOVE_ATTEMPTS || !Files.exists(tmp, LinkOption.NOFOLLOW_LINKS)) throw e
            }
        }
        if (fsync) forceDirectory(target.parent)
    }

    /**
     * Makes the rename itself durable. Supported on Linux and macOS; elsewhere a
     * directory cannot be opened for this and the attempt is skipped.
     */
    private fun forceDirectory(dir: Path) {
        try {
            FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }
        } catch (e: IOException) {
            log.trace("Directory fsync is not supported here", e)
        }
    }

    private fun writeSidecar(sidecar: Path, key: String, value: Sidecar) {
        val properties = Properties()
        properties.setProperty(SIDECAR_CONTENT_TYPE, value.contentType)
        value.checksum?.let { properties.setProperty(SIDECAR_CHECKSUM, it) }
        value.metadata.forEach { (name, content) -> properties.setProperty(SIDECAR_META + name, content) }

        val tmp = newTempFile()
        try {
            writeTo(tmp) { out ->
                val writer = out.writer(StandardCharsets.UTF_8)
                properties.store(writer, "FileForge object metadata")
                writer.flush()
            }
            moveIntoPlace(tmp, sidecar, key)
        } catch (e: Throwable) {
            deleteQuietly(tmp)
            throw e
        }
    }

    // ---------------------------------------------------------------- reading

    override fun get(key: String): FileContent {
        val path = contentPath(key)
        return storage("read", key) {
            val attributes = objectAttributes(path, key) ?: throw FileNotFoundStorageException(key)
            val channel = try {
                Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            } catch (e: NoSuchFileException) {
                throw FileNotFoundStorageException(key, e)
            }
            try {
                // The size of what was opened: an overwrite in between replaces
                // the file, not the one this channel reads.
                val metadata = metadataOf(key, channel.size(), attributes)
                FileContent(metadata, BufferedInputStream(Channels.newInputStream(channel), COPY_BUFFER))
            } catch (e: Throwable) {
                channel.close()
                throw e
            }
        }
    }

    override fun head(key: String): FileMetadata {
        val path = contentPath(key)
        return storage("read metadata of", key) {
            val attributes = objectAttributes(path, key) ?: throw FileNotFoundStorageException(key)
            metadataOf(key, attributes.size(), attributes)
        }
    }

    override fun exists(key: String): Boolean {
        val path = contentPath(key)
        return storage("check existence of", key) { objectAttributes(path, key) != null }
    }

    /**
     * The attributes of the object under [key], or `null` when there is none: a
     * missing file, a directory or a symbolic link are all "no object".
     */
    private fun objectAttributes(path: Path, key: String): BasicFileAttributes? {
        if (!Files.isDirectory(path.parent)) return null
        checkInsideRoot(path.parent, key)
        val attributes = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (e: NoSuchFileException) {
            return null
        }
        return attributes.takeIf { it.isRegularFile }
    }

    private fun metadataOf(key: String, size: Long, attributes: BasicFileAttributes): FileMetadata {
        val sidecar = readSidecar(key)
        return FileMetadata(
            key = key,
            contentType = sidecar?.contentType ?: ContentTypeDetector.forExtension(key),
            size = size,
            checksum = sidecar?.checksum,
            lastModified = attributes.lastModifiedTime().toInstant(),
            metadata = sidecar?.metadata.orEmpty(),
        )
    }

    private class Sidecar(val contentType: String, val checksum: String?, val metadata: Map<String, String>)

    private fun readSidecar(key: String): Sidecar? {
        val path = sidecarPath(key)
        val properties = Properties()
        try {
            Files.newBufferedReader(path, StandardCharsets.UTF_8).use { properties.load(it) }
        } catch (e: NoSuchFileException) {
            return null
        } catch (e: IllegalArgumentException) {
            // Malformed escapes: treated like a missing sidecar rather than
            // making the content itself unreadable.
            log.warn("Ignoring the unreadable metadata of '{}'", key, e)
            return null
        }
        val metadata = properties.stringPropertyNames()
            .filter { it.startsWith(SIDECAR_META) }
            .associate { it.removePrefix(SIDECAR_META) to properties.getProperty(it) }
        return Sidecar(
            contentType = properties.getProperty(SIDECAR_CONTENT_TYPE) ?: ContentTypeDetector.forExtension(key),
            checksum = properties.getProperty(SIDECAR_CHECKSUM),
            metadata = metadata,
        )
    }

    // --------------------------------------------------------------- deleting

    override fun delete(key: String): Boolean {
        val path = contentPath(key)
        val sidecar = sidecarPath(key)
        return storage("delete", key) {
            val existed = objectAttributes(path, key) != null
            if (existed) Files.deleteIfExists(path)
            Files.deleteIfExists(sidecar)
            // S3 has no empty folders, so neither may a delimiter listing here.
            pruneEmptyDirectories(path.parent, root)
            pruneEmptyDirectories(sidecar.parent, metaDir)
            existed
        }
    }

    override fun deleteAll(keys: Collection<String>) {
        val failures = LinkedHashMap<String, FileStorageException>()
        val distinct = keys.distinct()
        distinct.forEach { key ->
            try {
                delete(key)
            } catch (e: FileStorageException) {
                failures[key] = e
            }
        }
        if (failures.isNotEmpty()) {
            val (key, first) = failures.entries.first()
            throw FileStorageException(
                "Failed to delete ${failures.size} of ${distinct.size} objects; first failure: '$key' (${first.message})",
                first,
            )
        }
    }

    /** Removes [from] and its ancestors while they are empty, stopping below [stopAt]. */
    private fun pruneEmptyDirectories(from: Path, stopAt: Path) {
        var dir: Path? = from
        while (dir != null && dir != stopAt && dir.startsWith(stopAt)) {
            try {
                Files.delete(dir)
            } catch (e: DirectoryNotEmptyException) {
                return
            } catch (e: NoSuchFileException) {
                // Already gone; keep climbing.
            } catch (e: IOException) {
                // Pruning is housekeeping: a directory that cannot be removed
                // must not fail a delete that has already succeeded.
                log.debug("Could not remove an empty directory below the storage root", e)
                return
            }
            dir = dir.parent
        }
    }

    // ---------------------------------------------------------------- listing

    override fun list(prefix: String, limit: Int, pageToken: String?, delimiter: String?): FilePage {
        require(limit > 0) { "limit must be positive but was $limit" }
        require(delimiter == null || delimiter.isNotEmpty()) { "delimiter must not be empty" }
        return storage("list objects with prefix '$prefix'", key = null) {
            KeyListing(root, RESERVED, prefix, delimiter, pageToken).page(limit)
        }
    }

    override fun presignGet(key: String, ttl: Duration, downloadAs: String?): URI =
        throw PresignNotSupportedException(PROVIDER)

    // ----------------------------------------------------------- maintenance

    /**
     * Deletes in-flight writes older than [maxAge]: leftovers of a process that
     * died mid-write. Called once on construction - the library has no scheduler.
     *
     * Never fails: a leftover that cannot be removed is logged and left alone.
     */
    fun removeStaleTempFiles(maxAge: Duration): Int {
        val cutoff = clock.instant().minus(maxAge)
        var removed = 0
        try {
            Files.newDirectoryStream(tmpDir).use { entries ->
                for (entry in entries) {
                    try {
                        val attributes = Files.readAttributes(
                            entry,
                            BasicFileAttributes::class.java,
                            LinkOption.NOFOLLOW_LINKS,
                        )
                        if (attributes.isRegularFile && attributes.lastModifiedTime().toInstant().isBefore(cutoff)) {
                            if (Files.deleteIfExists(entry)) removed++
                        }
                    } catch (e: IOException) {
                        log.warn("Could not remove a stale temporary file of the filesystem storage", e)
                    }
                }
            }
        } catch (e: IOException) {
            log.warn("Could not clean up temporary files of the filesystem storage", e)
        }
        if (removed > 0) log.info("Removed {} unfinished writes older than {} from the filesystem storage", removed, maxAge)
        return removed
    }

    // ------------------------------------------------------- keys and paths

    /**
     * Resolves [key] to its content path, rejecting anything that is not a plain
     * relative `/`-separated key below the root - whatever the OS separator is.
     *
     * Keys are generated, so none of this should ever trigger (I4); it is
     * defence in depth for keys arriving through `read`, `delete` and friends.
     */
    private fun contentPath(key: String): Path {
        validateKey(key)
        return resolveBelow(root, key, key)
    }

    private fun sidecarPath(key: String): Path = resolveBelow(metaDir, key + SIDECAR_SUFFIX, key)

    private fun resolveBelow(base: Path, relative: String, key: String): Path {
        val path = try {
            base.resolve(relative).normalize()
        } catch (e: InvalidPathException) {
            throw invalidKey(key, "it is not a valid path on this filesystem")
        }
        if (!path.startsWith(base) || path == base) throw invalidKey(key, "it resolves outside the storage root")
        return path
    }

    private fun validateKey(key: String) {
        when {
            key.isEmpty() -> throw invalidKey(key, "it is empty")
            key.startsWith("/") -> throw invalidKey(key, "it is absolute")
            '\\' in key -> throw invalidKey(key, "it contains a backslash; keys use '/' only")
            '\u0000' in key -> throw invalidKey(key, "it contains a NUL character")
        }
        val segments = key.split('/')
        segments.forEach { segment ->
            when (segment) {
                "" -> throw invalidKey(key, "it contains an empty segment")
                ".", ".." -> throw invalidKey(key, "it contains a '$segment' segment")
            }
        }
        if (segments.first() == RESERVED) throw invalidKey(key, "'$RESERVED/' is reserved for the storage itself")
    }

    /** Symbolic links inside the root are tolerated only as long as they lead nowhere else. */
    private fun checkInsideRoot(dir: Path, key: String) {
        val real = try {
            dir.toRealPath()
        } catch (e: NoSuchFileException) {
            return
        }
        if (!real.startsWith(root)) throw invalidKey(key, "it resolves outside the storage root")
    }

    /**
     * Creates [dir] and any missing parents below the root, each with
     * [directoryPermissions]. Hand-rolled rather than `Files.createDirectories`,
     * so that the permissions are set explicitly instead of being cut down by the
     * umask, and so that a symbolic link on the way is refused rather than followed.
     */
    private fun createDirectories(dir: Path, key: String?) {
        if (dir == root || Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
        if (!dir.startsWith(root)) throw invalidKey(key.orEmpty(), "it resolves outside the storage root")
        createDirectories(dir.parent, key)
        try {
            Files.createDirectory(dir)
            applyPermissions(dir, directoryPermissions)
        } catch (e: FileAlreadyExistsException) {
            // Created concurrently is fine; a file or a link in the way is not.
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                throw if (key == null) e else conflict(key)
            }
        }
    }

    private fun applyPermissions(path: Path, permissions: Set<PosixFilePermission>?) {
        if (posix && permissions != null) Files.setPosixFilePermissions(path, permissions)
    }

    private fun deleteQuietly(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (e: IOException) {
            log.warn("Could not remove a file of an unfinished write; it is removed at the next startup", e)
        }
    }

    // ---------------------------------------------------------------- errors

    private fun invalidKey(key: String, reason: String): FileStorageException =
        FileStorageException("Invalid object key '$key': $reason")

    private fun conflict(key: String): FileStorageException =
        FileStorageException(
            "Cannot store object '$key': a directory, a link or another object already occupies its path",
        )

    /**
     * Runs a filesystem operation, translating I/O failures into the library's
     * hierarchy. The message names the key and never the path.
     */
    private inline fun <T> storage(action: String, key: String?, block: () -> T): T =
        try {
            block()
        } catch (e: FileStorageException) {
            throw e
        } catch (e: IOException) {
            log.debug("Filesystem storage failed to {} {}", action, key ?: "", e)
            val subject = if (key == null) action else "$action object '$key'"
            throw StorageUnavailableException("The file storage failed to $subject", e)
        } catch (e: SecurityException) {
            val subject = if (key == null) action else "$action object '$key'"
            throw StorageUnavailableException("The file storage is not permitted to $subject", e)
        }

    companion object {
        const val PROVIDER: String = "filesystem"

        /** The directory below the root that belongs to the storage itself. */
        const val RESERVED: String = ".fileforge"

        val DEFAULT_TEMP_MAX_AGE: Duration = Duration.ofHours(1)

        private val log = LoggerFactory.getLogger(FilesystemStorageBackend::class.java)

        private const val COPY_BUFFER = 64 * 1024
        private const val MOVE_ATTEMPTS = 3
        private const val SIDECAR_SUFFIX = ".properties"
        private const val SIDECAR_CONTENT_TYPE = "contentType"
        private const val SIDECAR_CHECKSUM = "checksum"
        private const val SIDECAR_META = "meta."
    }
}
