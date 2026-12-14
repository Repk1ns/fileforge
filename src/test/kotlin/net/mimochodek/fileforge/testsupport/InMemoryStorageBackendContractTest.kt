package net.mimochodek.fileforge.testsupport

import net.mimochodek.fileforge.spi.StorageBackend
import net.mimochodek.fileforge.spi.StorageBackendContractTest

/**
 * The test double is held to the same contract as the real backends: tests
 * that run against it are only worth something if it behaves like them.
 */
class InMemoryStorageBackendContractTest : StorageBackendContractTest() {

    override fun backend(): StorageBackend = InMemoryStorageBackend()
}
