// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.intellij.platform.gradle.services

import org.gradle.api.invocation.Gradle
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Property
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.Input
import org.gradle.kotlin.dsl.assign
import org.gradle.kotlin.dsl.newInstance
import org.gradle.kotlin.dsl.of
import org.jetbrains.intellij.platform.gradle.*
import org.jetbrains.intellij.platform.gradle.models.*
import org.jetbrains.intellij.platform.gradle.models.ProductRelease.Channel
import org.jetbrains.intellij.platform.gradle.providers.ProductReleasesFilterParameters
import org.jetbrains.intellij.platform.gradle.providers.ProductReleasesListingValueSource
import org.jetbrains.intellij.platform.gradle.utils.Logger
import org.jetbrains.intellij.platform.gradle.utils.Version
import org.jetbrains.intellij.platform.gradle.utils.safePathString
import org.jetbrains.intellij.platform.gradle.utils.toVersion
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

abstract class ProductReleasesService @Inject constructor(
    private val objectFactory: ObjectFactory,
    private val providerFactory: ProviderFactory,
) : BuildService<ProductReleasesService.Parameters> {

    interface Parameters : BuildServiceParameters {
        /**
         * The URL to the resource containing the JSON with JetBrains IDEs releases.
         *
         * @see GradleProperties.ProductsReleasesCdnBuildsUrl
         */
        @get:Input
        val jetbrainsIdesUrl: Property<String>

        /**
         * The URL to the resource containing the JSON with all Android Studio releases.
         *
         * @see GradleProperties.ProductsReleasesAndroidStudioUrl
         */
        @get:Input
        val androidStudioUrl: Property<String>

        /**
         * Directory used to cache raw product release JSON listings across Gradle invocations.
         */
        @get:Input
        val cacheDirectory: Property<String>

        /**
         * Whether Gradle runs in offline mode. Captured at configuration time from
         * [org.gradle.StartParameter.isOffline] so no consumer reads `gradle.startParameter` from within this service.
         */
        @get:Input
        val offline: Property<Boolean>
    }

    private val log = Logger(javaClass)
    private val productReleases = ConcurrentHashMap<String, List<ProductRelease>>()

    internal fun resolve(type: IntelliJPlatformType, version: Version) = resolve {
        types = listOf(type)
    }.map { productReleases ->
        productReleases.find { it.matchesVersion(version) }
    }

    internal fun resolve(
        cacheMaxAge: Duration? = null,
        configure: ProductReleasesFilterParameters.() -> Unit,
    ) =
        objectFactory.newInstance<ProductReleasesFilterParameters>()
            .apply(configure)
            .let { parameters ->
                providerFactory.provider {
                    if (cacheMaxAge == null) {
                        resolve(parameters)
                    } else {
                        resolve(parameters, cacheMaxAge)
                    }
                }
            }

    internal fun resolve(
        filter: ProductReleasesFilterParameters,
        loader: (String) -> String? = ::loadListing,
    ) = resolveWithLoader(filter, loader)

    internal fun resolve(
        filter: ProductReleasesFilterParameters,
        cacheMaxAge: Duration,
    ) = resolveWithLoader(filter) { url -> loadListing(url, cacheMaxAge) }

    private fun resolveWithLoader(
        filter: ProductReleasesFilterParameters,
        loader: (String) -> String?,
    ) = filter.types.get()
        .let { types ->
            buildSet {
                addAll(types)

                if (IntelliJPlatformType.IntellijIdeaCommunity in types) {
                    add(IntelliJPlatformType.IntellijIdea)
                }
                if (IntelliJPlatformType.PyCharmCommunity in types) {
                    add(IntelliJPlatformType.PyCharm)
                }
            }.distinctBy { it.code }
        }
        .flatMap { loadProductReleases(it, loader) }
        .run {
            val since = filter.sinceBuild.orNull?.ifBlank { "0" }?.toVersion()
            val until = filter.untilBuild.orNull?.ifBlank { null }?.replace("*", "99999")?.toVersion()

            fun ProductRelease.testVersion(): Boolean {
                fun getComparativeVersion(version: Version) = when (version.major) {
                    in 100..999 -> build
                    else -> this.version
                }
                return (since?.let { getComparativeVersion(it) >= it } != false) && (until?.let {
                    getComparativeVersion(
                        it,
                    ) <= it
                } != false)
            }

            val codes = filter.types.get().map { it.code }.toSet()
            val selectedChannels = filter.channels.get().toSet()
            fun ProductRelease.testType(): Boolean {
                if (type.code in codes) {
                    return true
                }

                // Allow IU if IC is present and version is 253+ (2025.3+)
                if (type.code == "IU" && "IC" in codes && build.major >= 253) {
                    return true
                }

                // Allow PY if PC is present and version is 253+ (2025.3+)
                if (type.code == "PY" && "PC" in codes && build.major >= 253) {
                    return true
                }

                return false
            }

            log.info(
                "Filtering releases with since='$since', until='$until', types='${codes.joinToString(",")}', channels='${
                    selectedChannels.joinToString(",")
                }'",
            )

            asSequence()
                .filter { it.testType() }
                .filter { selectedChannels.isEmpty() || it.channel in selectedChannels }
                .filter { it.testVersion() }
                .toSet()
        }

    private fun loadProductReleases(type: IntelliJPlatformType, loader: (String) -> String?): List<ProductRelease> {
        val url = when (type) {
            IntelliJPlatformType.AndroidStudio -> parameters.androidStudioUrl.orNull
            else -> parameters.jetbrainsIdesUrl.orNull?.replace("{type}", type.code)
        } ?: return emptyList()

        return productReleases.computeIfAbsent("${type.code}:$url") {
            loader(url)?.let { content ->
                when (type) {
                    IntelliJPlatformType.AndroidStudio -> decode<AndroidStudioReleases>(content).toProductReleases()
                    else -> decode<List<JetBrainsProductReleases>>(content, stringFormat = json)
                        .firstOrNull()
                        ?.toProductReleases()
                        .orEmpty()
                }
            }.orEmpty()
        }
    }

    private fun loadListing(url: String, cacheMaxAge: Duration? = null) =
        providerFactory.of(ProductReleasesListingValueSource::class) {
            parameters.url = url
            val configuredCacheDirectory = Path.of(this@ProductReleasesService.parameters.cacheDirectory.get())
            val refresh = configuredCacheDirectory.fileName.toString() == PRODUCT_RELEASES_REFRESH_MARKER
            val cacheDirectory = if (refresh) requireNotNull(configuredCacheDirectory.parent) else configuredCacheDirectory
            parameters.cacheDirectory = cacheDirectory.safePathString
            parameters.offline = this@ProductReleasesService.parameters.offline
            parameters.maxAgeSeconds = cacheMaxAge?.seconds ?: 0L
            parameters.refresh = refresh
        }.orNull
}

internal fun Gradle.productReleasesService(providers: ProviderFactory, rootProjectDirectory: Path) =
    registerClassLoaderScopedBuildService(ProductReleasesService::class) {
        val refresh = startParameter.isRefreshDependencies
        parameters {
            jetbrainsIdesUrl = providers[GradleProperties.ProductsReleasesCdnBuildsUrl]
            androidStudioUrl = providers[GradleProperties.ProductsReleasesAndroidStudioUrl]
            cacheDirectory = providers.intellijPlatformProductReleasesCachePath(rootProjectDirectory).map { path ->
                (if (refresh) path.resolve(PRODUCT_RELEASES_REFRESH_MARKER) else path).safePathString
            }
            // Captured at configuration time; reading `startParameter` from within a BuildService/ValueSource is
            // config-cache-illegal.
            offline = startParameter.isOffline
        }
    }

private const val PRODUCT_RELEASES_REFRESH_MARKER = ".refresh"

private val jetBrainsProductCodeAliases = mapOf(
    "IIC" to "IC",
    "IIU" to "IU",
    "PCC" to "PC",
    "PCP" to "PY",
    "DG" to "DB",
)

internal fun JetBrainsProductReleases.toProductReleases() =
    releases.mapNotNull { release ->
        val channel = runCatching {
            Channel.valueOf(release.type.uppercase())
        }.getOrNull() ?: return@mapNotNull null

        val platformType = runCatching {
            (jetBrainsProductCodeAliases[code] ?: code)
                .toIntelliJPlatformType(release.build)
                .validateVersion(release.build)
        }.getOrNull() ?: return@mapNotNull null

        ProductRelease(
            type = platformType,
            name = "...",
            channel = channel,
            version = release.version.toVersion(),
            build = release.build.toVersion(),
            downloads = release.downloads.map { (kind, download) ->
                ProductRelease.Download(
                    kind = kind,
                    link = download.link,
                    checksumLink = download.checksumLink,
                )
            },
        )
    }

internal fun AndroidStudioReleases.toProductReleases() =
    items.mapNotNull { item ->
        val channel = runCatching {
            Channel.valueOf(item.channel.uppercase())
        }.getOrNull() ?: return@mapNotNull null

        ProductRelease(
            type = IntelliJPlatformType.AndroidStudio,
            name = item.name,
            channel = channel,
            version = item.version.toVersion(),
            build = item.build.toVersion(),
            platformVersion = item.platformVersion.toVersion(),
            platformBuild = item.platformBuild.toVersion(),
            downloads = item.downloads.map { download ->
                ProductRelease.Download(
                    kind = null,
                    link = download.link,
                    checksum = download.checksum,
                )
            },
        )
    }

internal fun Set<ProductRelease>.latestReleases(): Set<ProductRelease> {
    val latestReleases = linkedMapOf<String, ProductRelease>()

    forEach { release ->
        val key = "${release.type.code}-${release.version.major}.${release.version.minor}"
        val current = latestReleases[key]
        if (current == null || release.build > current.build) {
            latestReleases[key] = release
        }
    }

    return latestReleases.values.toSet()
}
