package net.mimochodek.fileforge.autoconfigure

import org.springframework.boot.context.properties.ConfigurationProperties
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration

/**
 * Local-disk storage, bound to `fileforge.filesystem`. Read only when
 * `fileforge.provider` is `filesystem`.
 *
 * ```yaml
 * fileforge:
 *   provider: filesystem
 *   filesystem:
 *     root: /var/lib/my-app/files
 * ```
 *
 * Everything except [root] has a default suited to documents of record.
 *
 * @property root the directory objects are stored under. Required. Typically a
 *   mounted volume; must be writable by the application.
 * @property createRoot create [root] at startup when it is missing. Off by
 *   default, so that a mistyped or unmounted path fails the startup instead of
 *   silently filling the container's own filesystem.
 * @property fsync force every write to disk before reporting it stored.
 * @property directoryPermissions POSIX permissions of directories the storage
 *   creates, as in `ls -l`. Ignored on filesystems without POSIX permissions.
 * @property filePermissions POSIX permissions of files the storage creates.
 *   Ignored on filesystems without POSIX permissions.
 * @property tempMaxAge unfinished writes older than this are removed at startup;
 *   they are what a process killed mid-upload leaves behind.
 */
@ConfigurationProperties(prefix = "fileforge.filesystem")
public class FilesystemProperties(
    public val root: Path? = null,
    public val createRoot: Boolean = false,
    public val fsync: Boolean = true,
    public val directoryPermissions: String = "rwxr-x---",
    public val filePermissions: String = "rw-r-----",
    public val tempMaxAge: Duration = Duration.ofHours(1),
) {
    internal val directoryPermissionSet: Set<PosixFilePermission> =
        parsePermissions(directoryPermissions, "fileforge.filesystem.directory-permissions")

    internal val filePermissionSet: Set<PosixFilePermission> =
        parsePermissions(filePermissions, "fileforge.filesystem.file-permissions")

    init {
        require(root != null && root.toString().isNotBlank()) {
            "fileforge.filesystem.root must be configured when fileforge.provider is 'filesystem'"
        }
        require(!tempMaxAge.isNegative && !tempMaxAge.isZero) {
            "fileforge.filesystem.temp-max-age must be positive but was $tempMaxAge"
        }
    }

    /**
     * Checks the root and creates it when asked to - each failure naming the
     * property to fix, because this runs at startup and nowhere else (I10).
     */
    internal fun prepareRoot(): Path {
        val root = checkNotNull(root)
        if (!Files.exists(root)) {
            require(createRoot) {
                "fileforge.filesystem.root '$root' does not exist; create it (for example by mounting the volume) " +
                    "or set fileforge.filesystem.create-root=true"
            }
            try {
                Files.createDirectories(root)
            } catch (e: Exception) {
                throw IllegalArgumentException(
                    "fileforge.filesystem.root '$root' does not exist and could not be created: $e",
                    e,
                )
            }
        }
        require(Files.isDirectory(root)) { "fileforge.filesystem.root '$root' is not a directory" }
        require(Files.isWritable(root)) {
            "fileforge.filesystem.root '$root' is not writable by the application"
        }
        return root
    }

    private companion object {
        fun parsePermissions(value: String, property: String): Set<PosixFilePermission> =
            try {
                PosixFilePermissions.fromString(value)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException(
                    "$property must be nine characters as in 'ls -l', such as 'rwxr-x---', but was '$value'",
                    e,
                )
            }
    }
}
