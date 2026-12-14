package net.mimochodek.fileforge.internal.filesystem

import net.mimochodek.fileforge.spi.StorageBackend
import net.mimochodek.fileforge.spi.StorageBackendContractTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class FilesystemStorageBackendContractTest : StorageBackendContractTest() {

    @TempDir
    lateinit var root: Path

    override fun backend(): StorageBackend = FilesystemStorageBackend(root)
}
