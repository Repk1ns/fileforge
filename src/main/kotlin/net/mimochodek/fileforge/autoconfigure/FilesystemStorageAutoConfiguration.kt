package net.mimochodek.fileforge.autoconfigure

import net.mimochodek.fileforge.internal.filesystem.FilesystemStorageBackend
import net.mimochodek.fileforge.spi.StorageBackend
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Wires the local-disk backend when `fileforge.provider` is `filesystem`.
 *
 * Touches no AWS SDK type, so with this provider no S3 client is ever built and
 * no `fileforge.s3.*` property is read. Built exactly like
 * [S3StorageAutoConfiguration], with the same Spring Boot APIs, which exist in
 * Boot 3.5 and 4.x alike.
 *
 * To replace the wiring entirely, publish your own [StorageBackend] bean.
 */
@AutoConfiguration
@ConditionalOnProperty(
    prefix = "fileforge",
    name = ["provider"],
    havingValue = FileForgeProperties.PROVIDER_FILESYSTEM,
)
public class FilesystemStorageAutoConfiguration {

    /**
     * Nested so that the `fileforge.filesystem` properties are bound - and the
     * root checked - only when this backend is actually going to be built.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingBean(StorageBackend::class)
    @EnableConfigurationProperties(FilesystemProperties::class)
    public class FilesystemBackendConfiguration {

        @Bean
        public fun filesystemStorageBackend(properties: FilesystemProperties): StorageBackend =
            FilesystemStorageBackend(
                root = properties.prepareRoot(),
                fsync = properties.fsync,
                directoryPermissions = properties.directoryPermissionSet,
                filePermissions = properties.filePermissionSet,
                tempMaxAge = properties.tempMaxAge,
            )
    }
}
