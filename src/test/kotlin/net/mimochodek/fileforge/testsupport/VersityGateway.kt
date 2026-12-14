package net.mimochodek.fileforge.testsupport

import net.mimochodek.fileforge.internal.s3.S3StorageBackend
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.HttpWaitStrategy
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.CreateBucketRequest
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import java.net.URI
import java.time.Duration

/**
 * One real S3-compatible endpoint (`versity/versitygw`) shared by every test
 * class that needs one, started on first use and stopped by Testcontainers when
 * the JVM exits.
 *
 * Shared because the gateway is the slow part, and because each test isolates
 * itself in its own key prefix anyway.
 */
object VersityGateway {

    const val BUCKET: String = "integration-test-bucket"
    private const val S3_PORT = 7070
    private const val ACCESS_KEY = "testAccessKey"
    private const val SECRET_KEY = "testSecretKey"
    private const val REGION = "us-east-1"

    /**
     * Pinned tag - `latest` would make the build non-reproducible.
     *
     * Readiness is probed over HTTP: the gateway answers an anonymous request
     * once the S3 API is actually serving, which an open port does not imply.
     */
    private val container: GenericContainer<*> by lazy {
        GenericContainer(DockerImageName.parse("versity/versitygw:v1.8.0"))
            .withExposedPorts(S3_PORT)
            .withEnv("ROOT_ACCESS_KEY", ACCESS_KEY)
            .withEnv("ROOT_SECRET_KEY", SECRET_KEY)
            .withCommand("posix", "/tmp/vgw")
            .waitingFor(
                HttpWaitStrategy()
                    .forPort(S3_PORT)
                    .forPath("/")
                    .forStatusCodeMatching { it in 200..499 }
                    .withStartupTimeout(Duration.ofSeconds(60)),
            )
            .also { it.start() }
    }

    private val endpoint: URI by lazy {
        URI.create("http://${container.host}:${container.getMappedPort(S3_PORT)}")
    }

    private val credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY))

    /** A client on the gateway; the bucket exists by the time it is returned. */
    val client: S3Client by lazy {
        S3Client.builder()
            .endpointOverride(endpoint)
            .region(Region.of(REGION))
            .credentialsProvider(credentials)
            .forcePathStyle(true)
            .build()
            .also { it.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build()) }
    }

    val presigner: S3Presigner by lazy {
        S3Presigner.builder()
            .endpointOverride(endpoint)
            .region(Region.of(REGION))
            .credentialsProvider(credentials)
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .build()
    }

    /**
     * A backend on the shared bucket. Not to be closed by the caller: it shares
     * the client and presigner with every other test.
     */
    internal fun backend(
        multipartThreshold: Long = 5L * 1024 * 1024 * 1024,
        uploadPartSize: Long = 512L * 1024 * 1024,
    ): S3StorageBackend = S3StorageBackend(client, presigner, BUCKET, multipartThreshold, uploadPartSize)
}
