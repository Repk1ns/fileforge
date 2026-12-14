# TASK: Add a filesystem storage backend to FileForge (release 2.2.0)

You are working in the **FileForge** repository (`net.mimochodek:fileforge`, currently 2.1.0).
Read [README.md](../README.md) and [DOKUMENTACE-VYVOJARE.md](../DOKUMENTACE-VYVOJARE.md) first,
especially section 2 (invariants I1–I10), section 7 (`spi/`), section 13 (`autoconfigure/`) and
section 16 (tests). Everything below assumes them.

## Why

A new consumer, **svjlorencova.cz** (Spring Boot 4.2, Kotlin 2.4, Java 25), runs on a single VPS
with k3s. Its files (documents up to 20 MB: PDF, JPEG, PNG, DOC, DOCX) must live **on the VPS disk**
(a Kubernetes PersistentVolume mounted into the backend pod), **not** in S3: there is no NAS and no
object store next to that VPS, and running an S3 gateway only to write to a local disk is extra
moving parts, extra credentials, and object metadata in extended attributes that backups must
preserve.

The consumer still wants everything FileForge gives above the SPI: size limits, MIME whitelist,
magic-byte verification, profiles, generated keys, the `MultipartFile` extension and the error
hierarchy. So the change is exactly what the README promises under *Extending*: a new
`StorageBackend`, this time **shipped in the library** so other projects can use it as well.

## Outcome

```yaml
fileforge:
  provider: filesystem
  filesystem:
    root: /var/lib/svj/files      # REQUIRED for this provider
  validation:
    max-file-size: 20MB
    allowed-mime-types: [...]
  profiles:
    documents: { folder: documents }
```

With this configuration and no other change in consumer code, `FileStorage.store/read/metadata/
exists/delete/deleteAll/list` work against the local filesystem. No AWS SDK client is created and
no `fileforge.s3.*` property is required or bound.

## Scope

### 1. `FilesystemStorageBackend` (implements `spi.StorageBackend`)

Place it in `internal/filesystem/` next to `internal/s3/` (internal, not public API).
`providerName = "filesystem"`.

**Layout under `root`:**

```
<root>/
├── <key>                         content, e.g. documents/2026_1f7a….pdf
├── .fileforge/tmp/               in-flight writes (never visible as objects)
└── .fileforge/meta/<key>.properties   sidecar: content type, user metadata, checksum
```

- The `.fileforge/` directory is reserved: keys starting with `.fileforge/` are rejected, and
  `list` never returns anything under it.
- Sidecar format: `java.util.Properties` in UTF-8 (`contentType`, `checksum`, `meta.<name>`).
  **Do not add a JSON or any other dependency**: the library deliberately has none.

**Key → path (security, defence in depth even though keys are generated, invariant I4):**
- Keys always use `/` as separator, independent of the OS.
- Reject (with a `FileStorageException` that names the key) empty keys, absolute keys, keys with
  `\`, empty segments (`a//b`), `.` or `..` segments, and keys under `.fileforge/`.
- After resolving, `path.normalize()` must still start with the normalized root; otherwise reject.
- Never follow symlinks out of the root (`LinkOption.NOFOLLOW_LINKS` where relevant, and check the
  real path of the parent directory against the real root).

**`put`:**
1. Stream `request.content` into a new temp file in `.fileforge/tmp/` (same filesystem as the target,
   so the final move is atomic) while computing **SHA-256** and counting bytes. Do not load the
   content into memory. Close the input stream (I3).
2. `FileChannel.force(true)` before closing (configurable, default on: these are documents of record).
3. Create parent directories, then `Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)`
   (S3 put semantics: overwrite). Write the sidecar the same way (temp + atomic move).
4. Return `BackendPutResult(size = <bytes actually written>, checksum = <sha256 hex, lowercase>)`.
5. On any failure, delete the temp file and translate the error (see *Errors*). A failed put must
   never leave a partial file under the key.

**`get` / `head`:** content file is the source of truth. Missing content →
`FileNotFoundStorageException(key)`, even if a sidecar exists. Missing sidecar (e.g. a file copied in
by hand or a crash between the two moves) is **not** an error: fall back to the content type derived
from the key's extension (reuse the library's extension ↔ MIME knowledge, `application/octet-stream`
otherwise), `checksum = null`, empty metadata. `size` and `lastModified` come from the filesystem.

**`exists`:** content file exists (regular file).

**`delete` / `deleteAll`:** delete content and sidecar, idempotent, `true` when the content existed.
Remove now-empty parent directories up to (not including) the root, so `list` with a delimiter does
not report empty "folders".

**`list(prefix, limit, pageToken, delimiter)`** must behave like the S3 backend (same tests, see below):
- `prefix` is a **string prefix of the key**, not a directory (`documents/2026_1` is valid).
- Keys come in **S3 order**: ascending by the UTF-8 bytes of the full key. Careful: a naive sorted
  directory walk is wrong, because `a-b` < `a/b` as strings while a walk visits directory `a` first.
  Sort the entries of each directory by `name` for files and `name + "/"` for directories, and walk
  depth-first lazily; that yields exact key order.
- Never materialize the whole tree (I7): stop the walk once `limit` items are collected, and prune
  directories that cannot match the prefix.
- `pageToken`: opaque to callers; use the last returned key and continue strictly after it.
- With `delimiter`, keys containing the delimiter after the prefix roll up into `commonPrefixes`
  (each once), and **keys + prefixes together count towards `limit`**, as on S3. Paging must work
  with a delimiter too (the in-memory test backend does not page there; this one must).
- Skip `.fileforge/` and anything that is not a regular file or directory.

**`presignGet`:** a local disk has no URL to hand out. Throw a dedicated
`PresignNotSupportedException` (new subclass of `FileStorageException`, message names the provider
and says to stream through the application instead). Update the KDoc of `FileStorage.downloadUrl`
and the README section *Serving files: presigned URLs or streaming?*.

**Permissions:** when the filesystem supports POSIX attributes, create directories `rwxr-x---` and
files `rw-r-----` (configurable). On non-POSIX filesystems skip silently.

**Leftovers:** at startup, delete files in `.fileforge/tmp/` older than a configurable age
(default 1 hour). The library has no scheduler and must not add one.

### 2. Configuration and auto-configuration

- `FileForgeProperties.PROVIDER_FILESYSTEM = "filesystem"`; update the KDoc of `provider`.
- `FilesystemProperties` bound to `fileforge.filesystem`:
  `root: Path` (required for this provider), `createRoot: Boolean = false`,
  `fsync: Boolean = true`, `directoryPermissions: String = "rwxr-x---"`,
  `filePermissions: String = "rw-r-----"`, `tempMaxAge: Duration = 1h`.
- **Fail fast with a readable message naming the key (I10)**: missing `root`; root does not exist
  and `create-root` is false; root is not a directory or not writable; invalid permission string.
- `FilesystemStorageAutoConfiguration`, built like `S3StorageAutoConfiguration`:
  `@ConditionalOnProperty(fileforge.provider = filesystem)`, nested configuration with
  `@ConditionalOnMissingBean(StorageBackend::class)` and `@EnableConfigurationProperties`, so the
  properties are bound only when this backend is actually built. Register it in
  `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.
- It must not touch any AWS SDK type, and with `provider: filesystem` the S3 auto-configuration must
  stay inactive (existing behaviour; cover it with a test).
- Update `spring-configuration-metadata.json` by hand (I9, `ConfigurationMetadataTest` must pass).

### 3. Errors

All failures surface as the library's hierarchy, never raw `IOException` / `NoSuchFileException`
(the filesystem equivalent of I5): not found → `FileNotFoundStorageException`; I/O errors, disk
full, permission denied → `StorageUnavailableException` (or the existing closest type) with the key
and a cause; invalid key → `FileStorageException`. Messages must not reveal the absolute root path to
API clients (the web advice maps them; keep paths out of `message`, put them in the log/cause only).

### 4. Tests

- **Backend contract suite.** Extract what `S3StorageBackendTest` and `FileForgeIntegrationTest`
  check about SPI *behaviour* into an abstract `StorageBackendContractTest` (round-trip, overwrite,
  metadata and content type round-trip, not-found on get/head, idempotent delete, deleteAll, list
  ordering, prefix that is not a directory, paging, delimiter + paging, closing of streams). Run it
  against `InMemoryStorageBackend`, the new backend (JUnit `@TempDir`) and the real S3 gateway
  (existing Testcontainers setup). Fix the in-memory backend if the suite exposes gaps (e.g. paging
  with a delimiter); it is a test double that must keep its promise.
- **Filesystem-specific:** traversal and invalid keys (table-driven), symlink escaping the root,
  reserved `.fileforge/` prefix, a failing input stream leaves no file under the key and no temp
  file, missing sidecar fallback, temp cleanup at startup, POSIX permissions (assume POSIX only when
  supported), large file streamed without loading into memory (e.g. 50 MB from a generated stream).
- **Auto-configuration:** activation by `provider`, fail-fast messages, no S3 beans or S3 properties
  bound, `@ConditionalOnMissingBean` back-off, imports file lists the new class.
- **Pipeline end-to-end:** `DefaultFileStorage` + filesystem backend with profiles, including an
  Office file and a spoofed file rejected by magic bytes (like `OfficeUploadTest`).
- Extend `ReadmeSetupTest` with the filesystem recipe from the README.
- Everything must pass on Linux. Run Gradle in Docker as the user prefers no local JDK
  (`docker run --rm -v "$PWD:/w" -w /w -v /var/run/docker.sock:/var/run/docker.sock
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal eclipse-temurin:21-jdk ./gradlew build`;
  keep the existing `api.version` pin for Docker Engine 29+).

### 5. Compatibility

- Additive, minor release **2.2.0**: no change to the public API of `FileStorage` other than the
  documented `downloadUrl` behaviour on this provider, no change for existing S3 consumers, the
  default provider stays `s3`.
- Keep the current build targets (JVM 21 bytecode, Kotlin API level as today, Spring as
  `compileOnly`). The new consumer runs **Spring Boot 4.2 / Java 25 / Kotlin 2.4**, existing ones
  Boot 3.5 and 4.1: use only auto-configuration APIs that exist in both 3.5 and 4.x (as the S3
  configuration already does) and say in the README which Boot versions are verified.

### 6. Documentation

- README: a *Choosing a backend* section (S3 vs filesystem, when each fits, that the filesystem
  backend is single-node: one pod with a ReadWriteOnce volume, no sharing between replicas), the
  filesystem integration recipe, configuration reference for `fileforge.filesystem.*`, backups
  (plain directory, sidecars included, exclude `.fileforge/tmp/`), presign limitation.
- DOKUMENTACE-VYVOJARE.md (Czech): new section for `internal/filesystem/`, test table, new
  invariants (no partial file under a key; no path outside the root; `.fileforge/` reserved),
  update version and test counts.
- KDoc of `StoredFile.checksum` and `FileMetadata.checksum`: S3 ETag *or* SHA-256 hex, depending on
  the backend.

### 7. Release

Bump `version` to `2.2.0` in `build.gradle.kts`, merge, publish a GitHub Release `v2.2.0`
(the existing `publish.yml` pushes to Maven Central). Ask the user before creating the release.

## Out of scope

- Range / partial reads (`get(key, range)`) – possible later SPI extension, not needed now.
- Any scheduler, quota or disk-usage monitoring.
- Changes to validation, naming or profiles.
- Changes in the consuming project (svjlorencova.cz wires it in its own phase 4).

## Done when

- `./gradlew build` is green (all existing tests plus the new ones, none skipped because Docker was
  unreachable).
- The contract suite runs against all three backends.
- A consumer with only the YAML from *Outcome* stores, reads, lists and deletes files on disk,
  and a spoofed file is rejected exactly as with S3.
- README, DOKUMENTACE-VYVOJARE.md and the configuration metadata describe the new provider.
- Show the user a summary of the changed public surface (new property keys, new exception) before
  the release.
