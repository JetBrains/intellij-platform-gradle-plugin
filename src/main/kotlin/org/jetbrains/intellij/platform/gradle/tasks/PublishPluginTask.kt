// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.intellij.platform.gradle.tasks

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.Option
import org.gradle.kotlin.dsl.named
import org.jetbrains.intellij.platform.gradle.Constants.Plugin
import org.jetbrains.intellij.platform.gradle.Constants.Tasks
import org.jetbrains.intellij.platform.gradle.extensions.IntelliJPlatformExtension
import org.jetbrains.intellij.platform.gradle.utils.*
import org.jetbrains.intellij.pluginRepository.PluginRepository
import org.jetbrains.intellij.pluginRepository.PluginRepositoryFactory
import org.jetbrains.intellij.pluginRepository.model.ProductFamily
import org.jetbrains.intellij.pluginRepository.model.StringPluginId

/**
 * Publishes the plugin to the remote plugins repository, such as [JetBrains Marketplace](https://plugins.jetbrains.com).
 *
 * @see <a href="https://plugins.jetbrains.com/docs/intellij/publishing-plugin.html#uploading-a-plugin-to-jetbrains-marketplace">Uploading a Plugin to JetBrains Marketplace</a>
 * @see <a href="https://plugins.jetbrains.com/docs/marketplace/plugin-upload.html">Plugin upload API</a>
 * @see <a href="https://plugins.jetbrains.com/docs/intellij/publishing-plugin.html#publishing-plugin-with-gradle">Publishing Plugin With Gradle</a>
 */
@UntrackedTask(because = "Output stored remotely")
abstract class PublishPluginTask : DefaultTask() {

    /**
     * Specifies the ZIP archive file to be published to the remote repository.
     * By default, it uses the output [SignPluginTask.archiveFile] if plugin signing is configured, otherwise the [BuildPluginTask.archiveFile].
     *
     * Default value: [SignPluginTask.archiveFile] if plugin signing is configured, otherwise [BuildPluginTask.archiveFile].
     *
     * @see SignPluginTask.archiveFile
     * @see BuildPluginTask.archiveFile
     * @see IntelliJPlatformExtension.Signing
     */
    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val archiveFiles: ConfigurableFileCollection

    /**
     * Specifies the URL host of a plugin repository.
     *
     * Default value: [IntelliJPlatformExtension.Publishing.host]
     */
    @get:Input
    @get:Optional
    abstract val host: Property<String>

    /**
     * Specifies the authorization token.
     *
     * Default value: [IntelliJPlatformExtension.Publishing.token]
     * Required.
     */
    @get:Input
    @get:Optional
    abstract val token: Property<String>

    /**
     * Specifies a list of [JetBrains Marketplace](https://plugins.jetbrains.com) channel names used as destination for the plugin upload.
     *
     * Default value: [IntelliJPlatformExtension.Publishing.channels]
     */
    @get:Input
    @get:Optional
    abstract val channels: ListProperty<String>

    /**
     * Controls publishing when the packaged plugin version already exists in a destination channel.
     *
     * Default value: [IntelliJPlatformExtension.Publishing.existingVersionStrategy]
     */
    @get:Input
    @get:Optional
    @get:Option(option = "existing-version-strategy", description = "How to handle existing plugin versions: fail (default) or skip.")
    abstract val existingVersionStrategy: Property<ExistingVersionStrategy>

    /**
     * Publishes the plugin update and marks it a [hidden](https://plugins.jetbrains.com/docs/marketplace/hidden-plugin.html) to prevent public visibility after approval.
     *
     * Default value: [IntelliJPlatformExtension.Publishing.hidden]
     */
    @get:Input
    @get:Optional
    abstract val hidden: Property<Boolean>

    /**
     * Specifies if the IDE Services plugin repository service should be used.
     *
     * Default value: [IntelliJPlatformExtension.Publishing.ideServices]
     */
    @get:Input
    @get:Optional
    abstract val ideServices: Property<Boolean>

    private val log = Logger(javaClass)

    @TaskAction
    fun publishPlugin() {
        val resolvedToken = token.orNull
        if (resolvedToken.isNullOrEmpty()) {
            throw GradleException("'token' property must be specified for plugin publishing")
        }

        val paths = archiveFiles.files.map { it.toPath() }

        val resolvedHost = host.get()
        val useIdeServices = ideServices.get()
        val isHidden = hidden.get()
        val resolvedChannels = channels.get()
        val skipExisting = existingVersionStrategy.orNull == ExistingVersionStrategy.SKIP
        if (skipExisting && useIdeServices) {
            throw GradleException("existingVersionStrategy=SKIP is not supported for IDE Services")
        }

        val repositoryClient = when (useIdeServices) {
            true -> PluginRepositoryFactory.createWithImplementationClass(
                resolvedHost,
                resolvedToken,
                "Automation",
                IdeServicesPluginRepositoryService::class.java,
            )

            false -> PluginRepositoryFactory.create(resolvedHost, resolvedToken)
        }

        val confirmedByVersion = mutableMapOf<Pair<StringPluginId, String>, MutableSet<String>>()
        paths.forEach { path ->
            val (pluginId, pluginVersion) = withIdePluginManager(temporaryDir.toPath()) { manager ->
                val plugin = manager.safelyCreatePlugin(path, suppressPluginProblems = false).getOrThrow()
                val id = requireNotNull(plugin.pluginId) { "Missing plugin ID in '$path'" }
                val version = if (skipExisting) requireNotNull(plugin.pluginVersion) { "Missing plugin version in '$path'" } else null
                id to version
            }
            val confirmedChannels = pluginVersion?.let { version ->
                confirmedByVersion.getOrPut(pluginId to version) {
                    repositoryClient.findConfirmedChannels(pluginId, version)
                }
            }

            for (channel in resolvedChannels) {
                val uploadChannel = channel.takeUnless { it == "default" }
                if (confirmedChannels != null && uploadChannel.orEmpty() in confirmedChannels) {
                    log.lifecycle("Skipping plugin '$pluginId' version '$pluginVersion': already present in channel '$channel'")
                    continue
                }

                log.info("Uploading plugin '$pluginId' from '$path' to '$resolvedHost', channel: '$channel'")
                try {
                    repositoryClient.uploader.uploadUpdateByXmlIdAndFamily(
                        id = pluginId,
                        family = ProductFamily.INTELLIJ,
                        file = path.toFile(),
                        channel = uploadChannel,
                        notes = null,
                        isHidden = isHidden,
                    )
                    confirmedChannels?.add(uploadChannel.orEmpty())
                    log.info("Uploaded successfully")
                } catch (exception: Exception) {
                    if (useIdeServices && exception.isIdeServicesUploadResponseParsingFailure()) {
                        log.warn("Uploaded successfully; ignoring IDE Services upload response parsing failure.")
                        log.debug("IDE Services upload response parsing failure", exception)
                    } else {
                        throw GradleException("Failed to upload plugin: ${exception.message}", exception)
                    }
                }
            }
        }
    }

    private fun PluginRepository.findConfirmedChannels(pluginId: StringPluginId, version: String) = try {
        pluginUpdateManager.getUpdatesByVersionAndFamily(pluginId, version, ProductFamily.INTELLIJ)
            .asSequence()
            .filter { it.version == version }
            .mapNotNullTo(mutableSetOf()) { it.channel }
    } catch (exception: Exception) {
        throw GradleException("Failed to look up plugin '$pluginId' version '$version': ${exception.message}", exception)
    }

    private fun Throwable.isIdeServicesUploadResponseParsingFailure(): Boolean {
        val message = message.orEmpty()
        return (javaClass.name == "com.fasterxml.jackson.databind.exc.InvalidFormatException" &&
                "Cannot deserialize value of type `int` from String" in message &&
                """PluginUpdateBean["id"]""" in message) ||
                cause?.isIdeServicesUploadResponseParsingFailure() == true ||
                suppressed.any { it.isIdeServicesUploadResponseParsingFailure() }
    }

    init {
        group = Plugin.GROUP_NAME
        description = "Publishes the plugin to the remote plugins repository."
    }

    /** Strategy for publishing an archive to a channel that already contains its plugin version. */
    enum class ExistingVersionStrategy {
        /** Upload without a lookup and propagate any rejection from the repository. */
        FAIL,

        /** Skip only if Marketplace confirms the packaged plugin ID and exact version in the channel, without comparing archive contents. */
        SKIP,
    }

    companion object : Registrable {
        override fun register(project: Project) =
            project.registerTask<PublishPluginTask>(Tasks.PUBLISH_PLUGIN) {
                val publishingProvider = project.extensionProvider.map { it.publishing }
                val buildPluginTaskProvider = project.tasks.named<BuildPluginTask>(Tasks.BUILD_PLUGIN)
                val buildPluginVariantsTaskProvider = project.tasks.named<BuildPluginVariantsTask>(Tasks.BUILD_PLUGIN_VARIANTS)
                val signPluginTaskProvider = project.tasks.named<SignPluginTask>(Tasks.SIGN_PLUGIN)
                val nativeVariantsEnabledProvider = project.extensionProvider.flatMap { it.nativeVariants.enabled }

                val isOffline = project.gradle.startParameter.isOffline

                token.convention(publishingProvider.flatMap { it.token })
                host.convention(publishingProvider.flatMap { it.host })
                ideServices.convention(publishingProvider.flatMap { it.ideServices })
                channels.convention(publishingProvider.flatMap { it.channels })
                existingVersionStrategy.convention(publishingProvider.flatMap { it.existingVersionStrategy })
                hidden.convention(publishingProvider.flatMap { it.hidden })

                archiveFiles.from(
                    nativeVariantsEnabledProvider.flatMap { enabled ->
                        when (enabled) {
                            true -> buildPluginVariantsTaskProvider.map { it.archiveFiles }
                            else -> signPluginTaskProvider.map { it.didWork }.flatMap { signed ->
                                when {
                                    signed -> signPluginTaskProvider.flatMap { it.signedArchiveFile }
                                    else -> buildPluginTaskProvider.flatMap { it.archiveFile }
                                }
                            }
                        }
                    },
                )
                dependsOn(
                    nativeVariantsEnabledProvider.map { enabled ->
                        when (enabled) {
                            true -> listOf(buildPluginVariantsTaskProvider)
                            false -> listOf(buildPluginTaskProvider, signPluginTaskProvider)
                        }
                    },
                )

                onlyIf { !isOffline }
            }
    }
}
