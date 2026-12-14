package net.mimochodek.fileforge.model

import java.time.Instant

/**
 * The result of storing a file - everything a consuming application needs to
 * persist, without re-deriving any of it by hand.
 *
 * @property key the generated object key; this is the value to persist.
 * @property contentType the effective content type (declared or detected).
 * @property size the number of bytes actually written, not the caller's claim.
 * @property checksum what the backend reports, when it reports anything: the S3
 *   ETag on S3, the lowercase SHA-256 hex of the content on the filesystem backend.
 *   Compare it only with checksums from the same backend.
 * @property storedAt when the object was written.
 */
public data class StoredFile(
    val key: String,
    val contentType: String,
    val size: Long,
    val checksum: String?,
    val storedAt: Instant,
)
