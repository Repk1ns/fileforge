package net.mimochodek.fileforge.internal.s3

import net.mimochodek.fileforge.spi.StorageBackend
import net.mimochodek.fileforge.spi.StorageBackendContractTest
import net.mimochodek.fileforge.testsupport.VersityGateway
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * The contract against a real S3-compatible gateway - the reference every other
 * backend's behaviour is measured against.
 *
 * Requires a running Docker daemon; skipped otherwise.
 */
@Testcontainers(disabledWithoutDocker = true)
class S3StorageBackendContractTest : StorageBackendContractTest() {

    override fun backend(): StorageBackend = VersityGateway.backend()
}
