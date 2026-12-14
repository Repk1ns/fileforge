package net.mimochodek.fileforge.model

import java.time.Instant

/**
 * Metadata about a stored object, without transferring its content.
 *
 * @property checksum the S3 ETag on S3, the lowercase SHA-256 hex of the content
 *   on the filesystem backend; `null` when the backend has none (on the
 *   filesystem, for a file placed in the root by hand).
 */
public data class FileMetadata(
    val key: String,
    val contentType: String,
    val size: Long,
    val checksum: String?,
    val lastModified: Instant?,
    val metadata: Map<String, String> = emptyMap(),
)
