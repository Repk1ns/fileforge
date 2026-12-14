# FileForge

A Spring Boot library that centralises file storage for an application. Add the
dependency, configure where files go, inject `FileStorage`. Two backends ship —
**S3** (any S3-compatible store) and **filesystem** (a local directory, e.g. a
mounted volume) — selected by one property, without changing consumer code.

It is a **plain library JAR** — no `main()`, no `@SpringBootApplication` —
consumed as a normal Maven dependency.

```kotlin
@Service
class DocumentService(private val storage: FileStorage) {

    fun upload(file: MultipartFile): String = storage.store(file, profile = "documents").key

    fun download(key: String): ByteArray = storage.readBytes(key)
}
```

Sanitization, size limits, MIME whitelisting, magic-byte verification and key
generation all happen inside `store()`. There is no path that writes
unvalidated content and nothing to remember at the call site.

- Built with Kotlin `2.3`, usable from Kotlin `2.1` and newer; JVM 21 bytecode
  (runs on Java 21 and newer, including 25), AWS SDK v2.
- Spring Boot: the test suite runs against Boot `3.5.6`. The auto-configuration
  uses only APIs that exist unchanged in Boot 3.5 and 4.x, and consuming
  applications run it on Boot 3.5 and 4.1; Boot 4.x itself is not part of this
  repository's test run.
- S3 backend: works against AWS S3, Versity Gateway, MinIO, Cloudflare R2 or LocalStack.
- Filesystem backend: a directory on the application's own disk, for a single
  node with no object store next to it. See [Choosing a backend](#choosing-a-backend).
- Adds **no Spring dependency** to your runtime classpath; the AWS SDK is not on
  your compile classpath.
- 155 kB jar, 37 artifacts / 10.7 MB resolved, almost all of it the AWS SDK.

---

> ## Integrating this library? Read this section, then stop.
>
> [**Integration guide**](#integration-guide) is a complete, ordered, copy-paste
> procedure. Everything below it is reference material you only need when you
> want something the guide does not cover.
>
> Four things are easy to get wrong and are called out in the guide:
> Spring Boot's own 1 MB upload limit, the required `import` for the
> `MultipartFile` extension, the fact that Office MIME types are not whitelisted
> by default, and that the library stores no file name.

---

## Contents

- [Integration guide](#integration-guide) — start here
- [Choosing a backend](#choosing-a-backend) — S3 or a local directory
- [Filesystem backend](#filesystem-backend) — recipe, configuration, backups
- [What the library does and does not do](#what-the-library-does-and-does-not-do)
- [API reference](#api-reference)
- [Configuration reference](#configuration-reference)
- [Supported file types](#supported-file-types)
- [Serving files: presigned URLs or streaming?](#serving-files-presigned-urls-or-streaming)
- [Troubleshooting](#troubleshooting)
- [Extending](#extending)
- [Commands and releasing](#commands-and-releasing)

---

# Integration guide

Follow these six steps in order. They assume a Spring Boot 3.5 web application
storing user-uploaded documents and photos.

## Step 1 — Add the dependency

Published to Maven Central. No repository declaration, no credentials.

```kotlin
// build.gradle.kts
dependencies {
    implementation("net.mimochodek:fileforge:3.0.0")
}
```

```xml
<!-- pom.xml -->
<dependency>
    <groupId>net.mimochodek</groupId>
    <artifactId>fileforge</artifactId>
    <version>3.0.0</version>
</dependency>
```

Nothing else. **Do not** add `@EnableFileForge`, `@Import`, a `@Configuration`
class, or an `S3Client` bean — none of those exist or are needed. The
auto-configuration activates on its own.

> If the version does not resolve, it has not been released yet. Build it from
> the FileForge checkout with `./gradlew publishToMavenLocal` and add
> `mavenLocal()` to your repositories.

## Step 2 — Configure `application.yaml`

This step configures **S3**. Storing on the application's own disk instead?
Use the block from [Filesystem backend](#filesystem-backend) in place of the
`s3:` block below; everything else in this guide stays the same, except that
there are no download URLs.

Copy this whole block and change `bucket`, `endpoint` and the credentials.

```yaml
fileforge:
  s3:
    bucket: my-app                 # REQUIRED — the only mandatory property
    endpoint: http://nas.local:7070   # self-hosted gateway; DELETE this line for real AWS
    access-key: ${S3_ACCESS_KEY}      # DELETE both keys for real AWS (uses the IAM role)
    secret-key: ${S3_SECRET_KEY}
    region: us-east-1
    path-style-access: true        # true for self-hosted gateways, false for real AWS

  validation:
    max-file-size: 20MB
    allowed-mime-types:            # NOTHING outside this list can be stored
      - image/jpeg
      - image/png
      - image/webp
      - application/pdf
      - application/vnd.openxmlformats-officedocument.wordprocessingml.document   # .docx
      - application/vnd.openxmlformats-officedocument.spreadsheetml.sheet         # .xlsx

  profiles:                        # named categories; use instead of hardcoding folders
    photos:
      folder: photos
      validation:
        max-file-size: 10MB
        allowed-mime-types: [image/jpeg, image/png, image/webp]
    attachments:
      folder: attachments
      validation:
        max-file-size: 20MB        # inherits the MIME whitelist above

# REQUIRED. Spring Boot's own limit is 1MB and is applied BEFORE FileForge sees
# the request. Without this, uploads over 1MB fail with Spring's
# MaxUploadSizeExceededException and FileForge never runs.
spring:
  servlet:
    multipart:
      max-file-size: 20MB          # must be >= fileforge.validation.max-file-size
      max-request-size: 25MB
```

Notes that change what you write:

- **`bucket` must already exist on the storage side.** The library does not
  create it.
- A profile that sets only `max-file-size` inherits the rest of the global
  policy. Above, `attachments` accepts all six types; `photos` accepts images.
- Startup fails with a message naming the key if configuration is missing or
  contradictory. That is intended — do not add `try/catch` around it.

## Step 3 — Create the entity

The library returns **one string: the key**. Everything a human reads is yours
to store.

```kotlin
@Entity
class Attachment(
    @Id @GeneratedValue
    val id: Long? = null,

    /** What storage.store() returned. All the library needs back. */
    val storageKey: String,

    /** Whatever your application calls this attachment: a title the user typed,
     *  the original file name, a label. The library stores none of these. */
    val name: String,

    val documentId: Long,
)
```

**Do not add columns for content type or size** unless you want to list them
without touching storage — `storage.metadata(key)` returns both.

**Do not expect the uploaded file name anywhere.** The library takes only the
extension from it and neither stores nor returns it. If your UI never shows an
uploaded file name, you need no `name` column at all.

## Step 4 — Write the service

```kotlin
import net.mimochodek.fileforge.FileStorage
import net.mimochodek.fileforge.model.FileMetadata
import net.mimochodek.fileforge.web.store        // REQUIRED for store(MultipartFile, …)
import org.springframework.stereotype.Service
import org.springframework.web.multipart.MultipartFile

@Service
class AttachmentService(
    private val storage: FileStorage,            // the only bean you inject
    private val repository: AttachmentRepository,
) {

    /** Validates, generates a key and writes — all inside store(). */
    fun upload(documentId: Long, name: String, file: MultipartFile): Attachment {
        val stored = storage.store(file, profile = "attachments")
        return repository.save(
            Attachment(storageKey = stored.key, name = name, documentId = documentId),
        )
    }

    fun uploadPhoto(documentId: Long, name: String, file: MultipartFile): Attachment {
        val stored = storage.store(file, profile = "photos")
        return repository.save(
            Attachment(storageKey = stored.key, name = name, documentId = documentId),
        )
    }

    fun describe(attachment: Attachment): FileMetadata =
        storage.metadata(attachment.storageKey)

    fun delete(attachment: Attachment) {
        storage.delete(attachment.storageKey)
        repository.delete(attachment)
    }

    fun deleteAll(attachments: List<Attachment>) {
        storage.deleteAll(attachments.map { it.storageKey })   // one request per 1000 keys
        repository.deleteAll(attachments)
    }
}
```

`import net.mimochodek.fileforge.web.store` is **not optional**.
`store(file, …)` is an extension function, not a member of the interface; the
code does not compile without it.

## Step 5 — Serve the bytes

Use this unless you have read
[Serving files](#serving-files-presigned-urls-or-streaming) and concluded
otherwise. It works in every deployment.

```kotlin
@RestController
@RequestMapping("/api/documents/{documentId}/attachments")
class AttachmentController(
    private val service: AttachmentService,
    private val storage: FileStorage,
    private val repository: AttachmentRepository,
) {

    @PostMapping(consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun upload(
        @PathVariable documentId: Long,
        @RequestParam name: String,
        @RequestPart("file") file: MultipartFile,
    ): AttachmentResponse = service.upload(documentId, name, file).toResponse()

    @GetMapping("/{id}")
    fun download(@PathVariable id: Long): ResponseEntity<StreamingResponseBody> {
        val attachment = repository.findById(id).orElseThrow()
        val meta = storage.metadata(attachment.storageKey)

        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType(meta.contentType))
            .contentLength(meta.size)
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(attachment.downloadName).build().toString(),
            )
            .body(
                StreamingResponseBody { out ->
                    storage.read(attachment.storageKey) { it.stream.copyTo(out) }
                },
            )
    }
}

/**
 * A user-typed title has no extension, so a PDF would download as "Smlouva"
 * with no suffix. The key ends in the extension, so take it from there.
 */
private val Attachment.downloadName: String
    get() = storageKey.substringAfterLast('.', "")
        .takeIf { it.isNotEmpty() }
        ?.let { "$name.$it" }
        ?: name
```

Read **only** with `storage.read(key) { … }` or `storage.readBytes(key)`. There
is no unscoped `read(key)` returning an open stream, by design.

## Step 6 — Decide on error responses

Rejected uploads throw. Either map them yourself, or let the library do it:

```yaml
fileforge:
  web:
    problem-details:
      enabled: true      # off by default
```

That publishes a `@RestControllerAdvice` turning every FileForge exception into
an RFC 7807 response — 413 too large, 415 wrong type, 404 missing, 503
unreachable. Leave it `false` if you already have your own advice, and map the
table in [Errors](#errors) yourself.

## Integration checklist

- [ ] `implementation("net.mimochodek:fileforge:3.0.0")` and nothing else added
- [ ] S3: `fileforge.s3.bucket` set, and that bucket exists on the storage side —
      or filesystem: `fileforge.provider: filesystem` and `fileforge.filesystem.root`
      set, and that directory exists and is writable
- [ ] `spring.servlet.multipart.max-file-size` ≥ `fileforge.validation.max-file-size`
- [ ] Every content type you will store is in `allowed-mime-types`
      (the default is images + PDF only — **no Office formats**)
- [ ] `import net.mimochodek.fileforge.web.store` in every file that uploads
- [ ] `FileStorage` injected; no `S3Client`, no `@Configuration` for FileForge
- [ ] Filesystem: downloads streamed through the app (Step 5), never `downloadUrl`
- [ ] `StoredFile.key` persisted; any human-readable name kept in your own row
- [ ] Reading via `read(key) { … }` or `readBytes(key)`
- [ ] `list()` calls wrapped in a pagination loop, if you use it at all

---

# Choosing a backend

One property decides, and nothing in your code changes with it:
`fileforge.provider: s3` (the default) or `fileforge.provider: filesystem`.

| | S3 | Filesystem |
| --- | --- | --- |
| Files live | in a bucket of an S3-compatible store | in a directory on the application's own disk |
| Application instances | any number | **exactly one** |
| On Kubernetes | any deployment | one pod, one `ReadWriteOnce` volume |
| Download URLs | presigned, offloading traffic | none — always streamed through the app |
| Extra infrastructure | the object store and its credentials | a volume |
| Backups | of the bucket | of a plain directory |
| `checksum` | the S3 ETag | SHA-256 of the content, hex |

**Choose S3** when more than one instance serves files, when you want browsers
to download directly from storage, or when an object store already exists.

**Choose filesystem** when the application runs on one node with no object
store next to it — a single VPS, a single-node k3s. Running an S3 gateway only
to write to the same local disk adds a process, credentials and a second thing
to back up, and buys nothing.

The filesystem backend is **single-node by design**. It is one directory owned
by one running application: no locking across machines, no sharing a volume
between replicas. If you will ever scale out, start with S3.

Everything above the backend is identical: size limits, the MIME whitelist,
magic-byte verification, profiles, generated keys, the `MultipartFile`
extension and the exceptions. A spoofed file is rejected the same way on both.

---

# Filesystem backend

## Recipe

Follow the [Integration guide](#integration-guide) with this block in place of
Step 2's `s3:` block:

```yaml
fileforge:
  provider: filesystem               # REQUIRED to select this backend
  filesystem:
    root: /var/lib/my-app/files      # REQUIRED — must exist and be writable

  validation:
    max-file-size: 20MB
    allowed-mime-types:
      - application/pdf
      - image/jpeg
      - image/png
      - application/msword                                                        # .doc
      - application/vnd.openxmlformats-officedocument.wordprocessingml.document   # .docx

  profiles:
    documents:
      folder: documents

spring:
  servlet:
    multipart:
      max-file-size: 20MB            # must be >= fileforge.validation.max-file-size
      max-request-size: 25MB
```

Then:

- **The root must exist when the application starts.** A missing root fails
  the startup with a message naming the property — that is what catches an
  unmounted volume before files land in the container's own filesystem. Set
  `create-root: true` only where creating it is genuinely right, e.g. local
  development.
- **No `fileforge.s3.*` property is read** and no AWS client is created.
- **Serve downloads by streaming** — Step 5 of the guide works unchanged.
  `downloadUrl` throws `PresignNotSupportedException`.
- `.fileforge/` directly under the root belongs to the library. Keys cannot
  start with it and listings never show it.

## On Kubernetes

One pod, one `ReadWriteOnce` volume mounted at the root:

```yaml
apiVersion: apps/v1
kind: Deployment
spec:
  replicas: 1                        # the filesystem backend is single-node
  strategy:
    type: Recreate                   # the old pod releases the volume first
  template:
    spec:
      securityContext:
        fsGroup: 1000                # the volume becomes writable by the app's group
      containers:
        - name: backend
          volumeMounts:
            - name: files
              mountPath: /var/lib/my-app/files
      volumes:
        - name: files
          persistentVolumeClaim:
            claimName: my-app-files
---
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  name: my-app-files
spec:
  accessModes: [ReadWriteOnce]
  resources:
    requests:
      storage: 20Gi
```

## What is on disk

```
/var/lib/my-app/files/
├── documents/2026_1f7a8b2c-….pdf                    the file, byte for byte
├── .fileforge/meta/documents/2026_1f7a8b2c-….pdf.properties
│                                                    content type, checksum, your metadata
└── .fileforge/tmp/                                  writes in progress
```

- Every file is written to `.fileforge/tmp/`, forced to disk and then moved
  into place atomically. A failed or interrupted upload never leaves a partial
  file under a key. Leftovers of a crash are removed at the next startup once
  older than `temp-max-age`.
- New directories get `rwxr-x---` and new files `rw-r-----` (configurable) on
  filesystems with POSIX permissions.
- Deleting the last file in a directory removes the directory, so listings never
  report empty folders.
- The file is the source of truth. A file without its `.properties` — copied in
  by hand, or written just before a crash — is still served: its content type
  comes from the extension, its `checksum` is `null`.

## Backups

The root is a plain directory: back it up with whatever backs up your disk.

- **Include `.fileforge/meta/`.** It holds the content type and the metadata you
  passed to `store()`. Without it files still read, with the type guessed from
  the extension and no metadata.
- **Exclude `.fileforge/tmp/`.** It holds only writes in progress.
- Restore by copying the directory back and keeping ownership and permissions
  readable by the application.

## Limits

- **Single node.** See [Choosing a backend](#choosing-a-backend).
- **No download URLs.** Stream through the application.
- **No range reads.** `read` returns the whole file as a stream.
- **A key cannot also be a folder.** `a` and `a/b` cannot both exist, because
  `a` would have to be a file and a directory at once. Generated keys never do
  this; storing such a pair throws a `FileStorageException`.

---

# What the library does and does not do

## Does

| | |
| --- | --- |
| Generates the object key | `documents/2026_1f7a8b2c-….pdf` — never derived from the upload |
| Measures the real size | the value you pass is a hint; the bytes are counted |
| Enforces a size limit | against the measured size, aborting the read when exceeded |
| Enforces a MIME whitelist | per profile or globally |
| Verifies magic bytes | content must match its declared type |
| Detects the content type | when you pass none, from magic bytes then extension |
| Buffers safely | in memory to 1 MB, spilled to a temp file beyond |
| Handles huge uploads | multipart above S3's 5 GiB single-request limit; streamed to disk on the filesystem |
| Writes atomically | filesystem: a failed write never leaves a partial file under a key |
| Translates failures | no AWS SDK type and no `IOException` escapes the abstraction |

## Does not

| | Do this instead |
| --- | --- |
| Store the uploaded file name | keep it in your own row, if you need it |
| Create the bucket | create it on the storage side |
| Create the filesystem root | mount or create it, or set `create-root: true` |
| Hand out URLs on the filesystem backend | stream through the app |
| Copy or move objects | to archive, flag the row in your database |
| Offer presigned uploads | upload through `store()` and keep the validation |
| Authorize anything | check permissions before you call |
| Scan for viruses, resize images, or keep an index | out of scope |

## The key

```
documents/2026_1f7a8b2c-9d4e-4f31-b0a7-5c6e2f1a3d90.pdf
└───┬───┘ └┬─┘ └──────────────────┬──────────────────┘└┬─┘
  folder   year          random UUID                extension
```

S3 has no real folders — the slashes are characters in the key. On the
filesystem backend they become real directories under the root. The folder
comes from the profile, or from `FileUpload.folder`.

The uploaded file name never appears. Only the extension carries over, and only
after it has been checked that it could be an extension at all — so a user
uploading `../../etc/passwd` cannot influence where the object lands, and two
uploads of the same file never collide.

---

# API reference

`FileStorage` has nine methods. That is the whole consumer API.

## Storing

```kotlin
// From a Spring MVC upload. Streams; never holds the whole file in memory.
fun FileStorage.store(
    file: MultipartFile,
    folder: String = "",
    profile: String? = null,
    metadata: Map<String, String> = emptyMap(),
): StoredFile

// Everything else.
fun store(upload: FileUpload): StoredFile

data class FileUpload(
    val fileName: String,                        // ONLY its extension is used
    val content: ContentSource,
    val contentType: String? = null,             // null = detect from the bytes
    val folder: String = "",                     // ignored if the profile sets one
    val metadata: Map<String, String> = emptyMap(),
    val profile: String? = null,
)

sealed interface ContentSource {
    class Bytes(val value: ByteArray)                        // whole file in memory
    class Stream(val stream: InputStream, val length: Long? = null)  // preferred
    class LocalFile(val path: Path)
}

data class StoredFile(
    val key: String,          // persist this
    val contentType: String,  // declared or detected
    val size: Long,           // bytes actually written
    val checksum: String?,    // S3: the ETag; filesystem: SHA-256 hex
    val storedAt: Instant,
)
```

**Prefer `ContentSource.Stream`.** It is buffered only to
`fileforge.buffering.in-memory-threshold` and spilled to a temporary file
beyond, so a 20 MB upload never sits whole in the heap. `Bytes` is for content
already in memory — a generated report, a thumbnail. `length` is a hint and is
never trusted for the size limit.

```kotlin
storage.store(
    FileUpload(
        fileName = "report.pdf",
        content = ContentSource.Stream(inputStream),   // unknown length is fine
        contentType = "application/pdf",
        profile = "attachments",
    ),
)
```

## Reading

```kotlin
fun <T> read(key: String, block: (FileContent) -> T): T   // always closes
fun readBytes(key: String): ByteArray                     // whole object into memory
fun metadata(key: String): FileMetadata                   // one HEAD request, no body

data class FileMetadata(
    val key: String,
    val contentType: String,
    val size: Long,
    val checksum: String?,
    val lastModified: Instant?,
    val metadata: Map<String, String>,   // the map you passed to FileUpload
)
```

`read` is scoped on purpose: the object holds a pooled HTTP connection on S3
and an open file on disk, and an API that hands that out unscoped leaks them the
first time someone forgets. `readBytes` loads everything — for large objects use `read(key) { }`
and copy in chunks.

## Managing

```kotlin
fun exists(key: String): Boolean
fun delete(key: String): Boolean              // idempotent; true if it existed
fun deleteAll(keys: Collection<String>)       // batched, 1000 per request on S3
fun list(prefix: String, limit: Int = 1000, pageToken: String? = null,
         delimiter: String? = null): FilePage
```

`list` returns **one page**. To walk everything:

```kotlin
var page = storage.list("attachments/", limit = 500)
while (true) {
    page.keys.forEach(::process)
    page = storage.list("attachments/", limit = 500, pageToken = page.nextPageToken ?: break)
}
```

With `delimiter = "/"`, `page.keys` holds only keys directly under the prefix
and `page.commonPrefixes` holds the "subfolders".

## Links

```kotlin
fun downloadUrl(key: String, ttl: Duration = Duration.ofMinutes(15),
                downloadAs: String? = null): URI
```

A time-limited signed link. See
[Serving files](#serving-files-presigned-urls-or-streaming) before using it —
whether it works depends on who fetches the bytes.

**S3 only.** The filesystem backend has no URL to give and throws
`PresignNotSupportedException`; stream the file through the application
instead (Step 5).

## Errors

Every failure is a `FileStorageException`. Subtypes carry the facts as
properties, so you never parse a message:

| Exception | Properties | Status |
| --- | --- | --- |
| `FileNotFoundStorageException` | `key` | 404 |
| `FileSizeExceededException` | `actualSize`, `maxSize` | 413 |
| `UnsupportedFileTypeException` | `contentType`, `allowedTypes` | 415 |
| `ContentMismatchException` | `declaredContentType`, `detectedContentType` | 415 |
| `StorageUnavailableException` | — (S3 unreachable, disk I/O error, disk full) | 503 |
| `PresignNotSupportedException` | `provider` | 501 (use streaming) |
| `UnknownStorageProfileException` | `profile`, `knownProfiles` | 500 (config bug) |

They live in `net.mimochodek.fileforge.exception`. With
`fileforge.web.problem-details.enabled: true` this table is mapped for you, with
the properties attached as RFC 7807 extension members:

```json
{
  "title": "Payload Too Large",
  "status": 413,
  "detail": "File size 9437184 bytes exceeds the maximum allowed size of 5242880 bytes",
  "maxSize": 5242880,
  "actualSize": 9437184
}
```

---

# Configuration reference

Every property. Exactly one is required: `fileforge.s3.bucket` for S3, or
`fileforge.filesystem.root` with `fileforge.provider: filesystem`.

| Key | Default | Description |
| --- | --- | --- |
| `fileforge.provider` | `s3` | `s3` or `filesystem`. Any other value deactivates the library. |
| `fileforge.s3.bucket` | — | **Required.** Must already exist. |
| `fileforge.s3.region` | `us-east-1` | |
| `fileforge.s3.endpoint` | — | S3-compatible endpoint. Omit for real AWS. |
| `fileforge.s3.access-key` | — | Omit with `secret-key` to use the AWS credential chain. |
| `fileforge.s3.secret-key` | — | Must be set together with `access-key`. |
| `fileforge.s3.path-style-access` | `true` | `false` for real AWS S3. |
| `fileforge.filesystem.root` | — | **Required** with `provider: filesystem`. Must exist and be writable. |
| `fileforge.filesystem.create-root` | `false` | Create `root` at startup when missing. |
| `fileforge.filesystem.fsync` | `true` | Force every write to disk before reporting it stored. |
| `fileforge.filesystem.directory-permissions` | `rwxr-x---` | For directories it creates. Ignored without POSIX permissions. |
| `fileforge.filesystem.file-permissions` | `rw-r-----` | For files it creates. Ignored without POSIX permissions. |
| `fileforge.filesystem.temp-max-age` | `1h` | Unfinished writes older than this are removed at startup. |
| `fileforge.naming.keep-extension` | `true` | Keep the original extension in the key. |
| `fileforge.validation.max-file-size` | `50MB` | Enforced against measured content. |
| `fileforge.validation.allowed-mime-types` | jpeg, png, webp, pdf | Must not be empty. |
| `fileforge.validation.verify-magic-bytes` | `true` | Content must match its declared type. |
| `fileforge.validation.unknown-type-policy` | `allow` | `reject` stores only verifiable content. |
| `fileforge.buffering.in-memory-threshold` | `1MB` | Larger uploads spill to a temp file. |
| `fileforge.buffering.temp-dir` | JVM temp dir | Where to spill. |
| `fileforge.web.problem-details.enabled` | `false` | Publish the RFC 7807 handler. |
| `fileforge.profiles.<name>.folder` | — | Folder for that profile. |
| `fileforge.profiles.<name>.validation.*` | inherits `fileforge.validation` | Per-profile overrides, field by field. |

## Real AWS S3

Delete `endpoint`, delete both keys, turn off path-style:

```yaml
fileforge:
  s3:
    bucket: my-app-prod
    region: eu-central-1
    path-style-access: false
```

Credentials then come from the AWS default chain, so IAM roles, instance
profiles, SSO and environment credentials all work. Moving from a self-hosted
gateway to AWS is these three lines and no code change.

## Profiles

A profile names a category of upload: where it goes and what is allowed in it.
Declare it once instead of writing `"documents/$name"` and a size check in every
service.

```kotlin
storage.store(file, profile = "attachments")
```

A profile's `validation` block overrides the global one **field by field** —
setting only `max-file-size` keeps the global whitelist. A profile that sets
only `folder` keeps the global policy entirely, including a custom
`FileValidator` bean if you published one. Naming a profile that is not
configured throws `UnknownStorageProfileException` listing the ones that are.

---

# Supported file types

`verify-magic-bytes` checks that content really is what it claims. Types with a
known signature are verified; whitelisted types without one are accepted unless
`unknown-type-policy: reject`.

| Type | MIME | Verified |
| --- | --- | --- |
| JPEG | `image/jpeg` | yes |
| PNG | `image/png` | yes |
| WebP | `image/webp` | yes |
| GIF | `image/gif` | yes |
| TIFF | `image/tiff` | yes |
| BMP | `image/bmp` | yes |
| PDF | `application/pdf` | yes |
| ZIP | `application/zip` | yes |
| GZIP | `application/gzip` | yes |
| Word | `application/vnd.openxmlformats-officedocument.wordprocessingml.document` | as a ZIP container |
| Excel | `application/vnd.openxmlformats-officedocument.spreadsheetml.sheet` | as a ZIP container |
| PowerPoint | `application/vnd.openxmlformats-officedocument.presentationml.presentation` | as a ZIP container |
| Word (legacy) | `application/msword` | as an OLE2 container |
| Excel (legacy) | `application/vnd.ms-excel` | as an OLE2 container |
| PowerPoint (legacy) | `application/vnd.ms-powerpoint` | as an OLE2 container |

**Only JPEG, PNG, WebP and PDF are whitelisted by default.** List anything else
you intend to store in `allowed-mime-types`.

`.docx` / `.xlsx` / `.pptx` are ZIP archives and `.doc` / `.xls` are OLE2
compound files, so magic bytes can only confirm the container. FileForge
verifies that much — an executable declared as `.docx` is rejected — and uses
the extension to resolve the container to the specific Office type. Detection
works whether or not the client declares a content type.

---

# Serving files: presigned URLs or streaming?

**Filesystem backend: always stream** (Step 5). A file on the application's
disk has no address of its own, so `downloadUrl` throws
`PresignNotSupportedException`. The rest of this section is about S3.

A presigned URL is a time-limited signed link that lets its holder read an
object without storage credentials. It contains the storage endpoint —
`http://nas.local:7070/…` — so it only works for a fetcher that can reach that
host.

| | Stream through the app | Presigned, fetched server-side | Presigned, fetched by the browser |
| --- | --- | --- | --- |
| Who fetches | your Spring app | another server (BFF, Next.js, worker) | the end user's browser |
| Storage reachable from | your app | that server | the public internet |
| Works with a LAN-only NAS | **yes** | **yes** | no |
| Bytes cross a server of yours | yes | yes, a different one | **no** |
| Needs storage credentials | yes | **no** | no |

**LAN-only gateway, browser outside it.** The browser cannot reach
`nas.local:7070`. Stream through the application — Step 5.

**LAN-only gateway with a server-side consumer on that LAN.** Presigned GET
works, and gives that consumer time-limited read access to one object without
ever holding S3 credentials. But the bytes still cross a server of yours; you
have moved the load, not removed it. It pays off when that server does
something with them — `next/image` fetching, optimizing and caching means your
app never touches image traffic.

> **The trap:** the URL must stay server-side. Render it into HTML —
> `<img src={presignedUrl}>` from a Server Component — and the browser becomes
> the fetcher, pointed at a host it cannot reach.

**Real AWS S3, or a gateway behind a public reverse proxy.** Presigned GET is
the right choice: no server of yours carries the traffic.

Two things either way. A presigned URL carries **no authorization** — check the
user may see this file before generating it. And **TTL trades cacheability
against exposure**: a URL that changes every request defeats HTTP and
`next/image` caching, because both key on the URL.

**There is no presigned PUT.** It would let a browser write straight into
storage, skipping every check this library performs. Upload through `store()`.

---

# Troubleshooting

| Symptom | Cause |
| --- | --- |
| `MaxUploadSizeExceededException` on anything over 1 MB | `spring.servlet.multipart.max-file-size` not raised. It applies before FileForge. |
| `store(file, …)` does not compile | Missing `import net.mimochodek.fileforge.web.store`. |
| `UnsupportedFileTypeException` for a `.docx` | Office MIME types are not in the default whitelist. Add them. |
| Startup fails: `fileforge.s3.bucket must be configured` | Set it, or set `fileforge.provider` to something other than `s3` to deactivate. |
| Startup fails: `access-key and secret-key must be set together` | Set both, or neither (then the AWS credential chain is used). |
| `NoSuchBucket` at runtime | The library does not create buckets. Create it. |
| `StorageUnavailableException` | S3: endpoint unreachable — wrong host/port, storage down, firewall. Filesystem: I/O error, disk full, or the root not writable; the cause says which. |
| Startup fails: `fileforge.filesystem.root must be configured` | `provider: filesystem` needs a root. |
| Startup fails: `fileforge.filesystem.root '…' does not exist` | Volume not mounted, or a typo. Fix the path, or set `create-root: true` if creating it is right. |
| `PresignNotSupportedException` | `downloadUrl` on the filesystem backend. Stream through the app (Step 5). |
| Presigned URL times out in the browser | The browser cannot reach the storage host. Stream through the app instead. |
| `list()` returns only 1000 keys | It returns one page. Loop over `nextPageToken`. |
| No bean of type `S3Client` | Correct — it is not published. Configure the endpoint and credentials instead. |
| Downloaded file has no extension | A user-typed name has none; append it from the key (Step 5). |

---

# Extending

Two interfaces, either replaceable.

`FileStorage` is what you inject. `StorageBackend` is what a backend implements
— eight methods over exact keys, with no validation, naming or policy, because
all of that lives above it and is shared:

```kotlin
@Bean
fun storageBackend(): StorageBackend = MyAzureBlobBackend(container)
```

Publish that and the whole pipeline — validation, key generation, the
`MultipartFile` extension, the error mapping — works unchanged, and no S3 or
filesystem configuration is required. `src/test/.../testsupport/InMemoryStorageBackend.kt`
is a complete example in about 130 lines, and `StorageBackendContractTest`
is the suite every backend — yours included — should pass: extend it and
return your backend.

`ObjectKeyGenerator` and `FileValidator` are replaceable the same way. The
`S3Client` and `S3Presigner` are deliberately **not** beans: a library should
not contribute generically-typed infrastructure it owns, because it silently
crosses wires with a consumer's own client. They are private to the backend and
closed with it.

---

# Commands and releasing

```bash
./gradlew build                  # compile + test
./gradlew test                   # integration tests need Docker; skipped otherwise
./gradlew publishToMavenLocal    # install into ~/.m2 for local consumption

# If Testcontainers cannot reach your Docker daemon:
./gradlew test -PdockerApiVersion=1.47
```

`.github/workflows/publish.yml` publishes to Maven Central when a **GitHub
Release is published** — pushing a tag alone does not trigger it:

1. Bump `version` in `build.gradle.kts` and merge it.
2. Publish a GitHub Release for the matching `vMAJOR.MINOR.PATCH` tag.

The artifact version comes from `build.gradle.kts`, not from the tag, so keep
the two in sync. Each version can be published only once.

Maintaining the library itself? See
[DOKUMENTACE-VYVOJARE.md](DOKUMENTACE-VYVOJARE.md) (Czech) — a per-file
walkthrough, the invariants that must keep holding, and a glossary.
Upgrading from `2.x`? Nothing to change: `3.0.0` adds the filesystem backend
and changes nothing for S3 consumers. Upgrading from `1.0.x`? See
[MIGRATION-2.0.md](MIGRATION-2.0.md).
