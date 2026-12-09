// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.intellij.platform.gradle.extensions

import groovy.lang.Closure
import groovy.lang.DelegatesTo
import org.gradle.api.Action
import org.gradle.api.Incubating
import org.gradle.api.Project
import org.gradle.api.artifacts.ConfigurationContainer
import org.gradle.api.artifacts.Dependency
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.ProjectLayout
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.plugins.ExtensionAware
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import org.gradle.kotlin.dsl.assign
import org.gradle.kotlin.dsl.get
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.newInstance
import org.gradle.kotlin.dsl.property
import org.jetbrains.intellij.platform.gradle.*
import org.jetbrains.intellij.platform.gradle.Constants.Configurations
import org.jetbrains.intellij.platform.gradle.Constants.EnvironmentVariables
import org.jetbrains.intellij.platform.gradle.Constants.Extensions
import org.jetbrains.intellij.platform.gradle.Constants.Locations
import org.jetbrains.intellij.platform.gradle.Constants.Sandbox
import org.jetbrains.intellij.platform.gradle.models.ProductInfo
import org.jetbrains.intellij.platform.gradle.models.productInfo
import org.jetbrains.intellij.platform.gradle.plugins.configureExtension
import org.jetbrains.intellij.platform.gradle.providers.ProductReleasesFilterParameters
import org.jetbrains.intellij.platform.gradle.services.RequestedIntelliJPlatform
import org.jetbrains.intellij.platform.gradle.tasks.BuildSearchableOptionsTask
import org.jetbrains.intellij.platform.gradle.tasks.PatchPluginXmlTask
import org.jetbrains.intellij.platform.gradle.tasks.PublishPluginTask
import org.jetbrains.intellij.platform.gradle.tasks.PublishPluginTask.ExistingVersionStrategy
import org.jetbrains.intellij.platform.gradle.tasks.SignPluginTask
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.*
import org.jetbrains.intellij.platform.gradle.tasks.aware.PluginVerifierAware
import org.jetbrains.intellij.platform.gradle.tasks.aware.SigningAware
import org.jetbrains.intellij.platform.gradle.tasks.aware.SplitModeAware
import org.jetbrains.intellij.platform.gradle.tasks.aware.conventionFrom
import org.jetbrains.intellij.platform.gradle.utils.*
import java.io.File
import java.nio.file.Path
import javax.inject.Inject

/**
 * The IntelliJ Platform Gradle Plugin extension.
 */
@Suppress("unused", "MemberVisibilityCanBePrivate")
@IntelliJPlatform
abstract class IntelliJPlatformExtension @Inject constructor(
    configurations: ConfigurationContainer,
    providers: ProviderFactory,
) : ExtensionAware {

    private val intelliJPlatformConfiguration = configurations[Configurations.INTELLIJ_PLATFORM_DEPENDENCY].asLenient

    /**
     * Provides read-only access to the IntelliJ Platform dependency artifact path.
     */
    val platformPath: Path
        get() = intelliJPlatformConfiguration.platformPath()

    /**
     * Provides read-only access to the [ProductInfo] object associated with the IntelliJ Platform dependency configured for the current project.
     */
    val productInfo: ProductInfo
        get() = platformPath.productInfo()

    /**
     * Enables auto-reload of dynamic plugins.
     * Dynamic plugin will be reloaded automatically when its content is modified.
     * This allows a much faster development cycle by avoiding a full restart of the development instance after code changes.
     *
     * Default value: `true`
     */
    abstract val autoReload: Property<Boolean>

    /**
     * Builds an index of UI components (searchable options) for the plugin.
     * Controls the execution of the [BuildSearchableOptionsTask] task.
     *
     * Default value: `true`
     */
    abstract val buildSearchableOptions: Property<Boolean>

    /**
     * Enables the compiled classes instrumentation.
     * The compiled code will be enhanced with:
     * - nullability assertions
     * - post-processing of forms created by IntelliJ GUI Designer
     *
     * Default value: `true`
     */
    abstract val instrumentCode: Property<Boolean>

    /**
     * Taken into account only if [splitMode] is set to `true` and specifies in which part of the IDE the plugin
     * should be installed when `runIde` task is executed: the backend process, the frontend process, or both.
     *
     * Effective default value: [SplitModeAware.PluginInstallationTarget.BACKEND]
     */
    abstract val pluginInstallationTarget: Property<SplitModeAware.PluginInstallationTarget>

    /**
     * Defines the project name, which is used for creating file structure and the build archive.
     *
     * Default value: [Project.getName]
     */
    abstract val projectName: Property<String>

    /**
     * The path to the sandbox container where tests and IDE instances read and write data.
     *
     * Default value: [Constants.CACHE_DIRECTORY]/[Sandbox.CONTAINER]/
     */
    abstract val sandboxContainer: DirectoryProperty

    /**
     * Specifies the IntelliJ IDEA subscription key file used by sandbox-producing tasks.
     * The key is copied to `config/idea.key`, and `com.intellij.modules.ultimate` is removed from
     * `config/disabled_plugins.txt` in each prepared sandbox.
     *
     * This value can be overridden for an individual sandbox task with [org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask.subscriptionKey].
     *
     * Default value: [GradleProperties.SubscriptionKey]
     */
    @get:Incubating
    abstract val subscriptionKey: RegularFileProperty

    /**
     * Enables Split Mode when running the IDE.
     *
     * When you develop a plugin, you may want to check how it works in remote development mode, when one machine is running the backend part and another
     * is running a frontend part (JetBrains Client) which connects to the backend.
     *
     * This property allows running the IDE with backend and frontend parts running in separate processes.
     * The developed plugin installation target can be configured with [pluginInstallationTarget].
     *
     * Default value: `false`
     */
    abstract val splitMode: Property<Boolean>

    /**
     * Deprecated alias for [pluginInstallationTarget].
     *
     * Effective default value: [SplitModeAware.PluginInstallationTarget.BACKEND]
     */
    @Deprecated(
        message = "Use pluginInstallationTarget instead.",
        replaceWith = ReplaceWith("pluginInstallationTarget"),
    )
    abstract val splitModeTarget: Property<SplitModeAware.SplitModeTarget>


    val pluginConfiguration
        get() = extensions.getByType<PluginConfiguration>()

    fun pluginConfiguration(action: Action<in PluginConfiguration>) {
        action.execute(pluginConfiguration)
    }

    fun pluginConfiguration(
        @DelegatesTo(
            value = PluginConfiguration::class,
            strategy = Closure.DELEGATE_FIRST
        ) action: Closure<*>,
    ) {
        action.delegate = pluginConfiguration
        action.resolveStrategy = Closure.DELEGATE_FIRST
        action.call()
    }


    val caching
        get() = extensions.getByType<Caching>()

    fun caching(action: Action<in Caching>) {
        action.execute(caching)
    }

    fun caching(@DelegatesTo(value = Caching::class, strategy = Closure.DELEGATE_FIRST) action: Closure<*>) {
        action.delegate = caching
        action.resolveStrategy = Closure.DELEGATE_FIRST
        action.call()
    }


    val publishing
        get() = extensions.getByType<Publishing>()

    fun publishing(action: Action<in Publishing>) {
        action.execute(publishing)
    }

    fun publishing(@DelegatesTo(value = Publishing::class, strategy = Closure.DELEGATE_FIRST) action: Closure<*>) {
        action.delegate = publishing
        action.resolveStrategy = Closure.DELEGATE_FIRST
        action.call()
    }


    val signing
        get() = extensions.getByType<Signing>()

    fun signing(action: Action<in Signing>) {
        action.execute(signing)
    }

    fun signing(@DelegatesTo(value = Signing::class, strategy = Closure.DELEGATE_FIRST) action: Closure<*>) {
        action.delegate = signing
        action.resolveStrategy = Closure.DELEGATE_FIRST
        action.call()
    }

    val pluginVerification
        get() = extensions.getByType<PluginVerification>()

    fun pluginVerification(action: Action<in PluginVerification>) {
        action.execute(pluginVerification)
    }

    fun pluginVerification(
        @DelegatesTo(
            value = PluginVerification::class,
            strategy = Closure.DELEGATE_FIRST
        ) action: Closure<*>,
    ) {
        action.delegate = pluginVerification
        action.resolveStrategy = Closure.DELEGATE_FIRST
        action.call()
    }

    val nativeVariants
        get() = extensions.getByType<NativeVariants>()

    fun nativeVariants(action: Action<in NativeVariants>) {
        action.execute(nativeVariants)
    }

    fun nativeVariants(
        @DelegatesTo(
            value = NativeVariants::class,
            strategy = Closure.DELEGATE_FIRST
        ) action: Closure<*>,
    ) {
        action.delegate = nativeVariants
        action.resolveStrategy = Closure.DELEGATE_FIRST
        action.call()
    }

    @IntelliJPlatform
    abstract class Caching : ExtensionAware {

        /**
         * The extension to define caching related to resolving IntelliJ Platform dependencies.
         *
         * @see Ides
         */
        val ides
            get() = extensions.getByType<Ides>()

        fun ides(action: Action<in Ides>) {
            action.execute(ides)
        }

        fun ides(@DelegatesTo(value = Ides::class, strategy = Closure.DELEGATE_FIRST) action: Closure<*>) {
            action.delegate = ides
            action.resolveStrategy = Closure.DELEGATE_FIRST
            action.call()
        }


        /**
         * Provides read-only access to the IntelliJ Platform project cache location.
         *
         * @see GradleProperties.IntellijPlatformCache
         */
        abstract val path: DirectoryProperty

        /**
         * Represents the configuration for caching IntelliJ Platform IDEs.
         */
        @IntelliJPlatform
        interface Ides {

            /**
             * Indicates whether caching for IntelliJ Platform IDEs is enabled globally.
             *
             * This property can still be overwritten locally with [IntelliJPlatformDependencyConfiguration.useCache].
             */
            val enabled: Property<Boolean>

            /**
             * The IntelliJ Platform Gradle Plugin cache root directory for the current project for storing content
             * produced by the plugin, such as local artifact details, Java Agent file, extracted IDEs, etc.
             *
             * @see GradleProperties.IntellijPlatformIdesCache
             */
            val path: DirectoryProperty

            /**
             * Function that returns a cache directory name for a given IntelliJ Platform artifact.
             *
             * By default, split-mode requests include the product mode in the directory name so backend and frontend
             * processes do not reuse the same writable IDE home.
             */
            val name: Property<(RequestedIntelliJPlatform) -> String>

            companion object : Registrable<Ides> {
                override fun register(project: Project, target: Any) =
                    target.configureExtension<Ides>(Extensions.IDES) {
                        enabled.convention(
                            project.providers[GradleProperties.IntellijPlatformIdesCacheEnabled]
                        )
                        path.convention(
                            project.layout.dir(
                                project.providers.intellijPlatformIdesCachePath(project.rootProjectPath).map { it.toFile() }
                            )
                        )
                        name.convention {
                            buildString {
                                append("${it.type}-${it.version}")
                                if (it.productMode != ProductMode.MONOLITH) {
                                    append("-")
                                    append(it.productMode.name.lowercase())
                                }
                            }
                        }
                    }
            }
        }

        companion object : Registrable<Caching> {
            override fun register(project: Project, target: Any) =
                target.configureExtension<Caching>(Extensions.CACHING) {
                    path.convention(
                        project.layout.dir(
                            project.providers.intellijPlatformCachePath(project.rootProjectPath).map { it.toFile().also(File::mkdirs) }
                        )
                    ).finalizeValue()
                }
        }
    }

    /**
     * Configures the plugin definition and stores in the `plugin.xml` file.
     */
    @IntelliJPlatform
    interface PluginConfiguration : ExtensionAware {

        val productDescriptor
            get() = extensions.getByType<ProductDescriptor>()

        fun productDescriptor(action: Action<in ProductDescriptor>) {
            action.execute(productDescriptor)
        }

        fun productDescriptor(
            @DelegatesTo(
                value = ProductDescriptor::class,
                strategy = Closure.DELEGATE_FIRST
            ) action: Closure<*>,
        ) {
            action.delegate = productDescriptor
            action.resolveStrategy = Closure.DELEGATE_FIRST
            action.call()
        }


        val ideaVersion
            get() = extensions.getByType<IdeaVersion>()

        fun ideaVersion(action: Action<in IdeaVersion>) {
            action.execute(ideaVersion)
        }

        fun ideaVersion(
            @DelegatesTo(
                value = IdeaVersion::class,
                strategy = Closure.DELEGATE_FIRST
            ) action: Closure<*>,
        ) {
            action.delegate = ideaVersion
            action.resolveStrategy = Closure.DELEGATE_FIRST
            action.call()
        }


        val vendor
            get() = extensions.getByType<Vendor>()

        fun vendor(action: Action<in Vendor>) {
            action.execute(vendor)
        }

        fun vendor(@DelegatesTo(value = Vendor::class, strategy = Closure.DELEGATE_FIRST) action: Closure<*>) {
            action.delegate = vendor
            action.resolveStrategy = Closure.DELEGATE_FIRST
            action.call()
        }


        /**
         * The plugin's unique identifier.
         * This should mirror the structure of fully qualified Java packages and must remain distinct from the IDs of existing plugins.
         * This ID is a technical descriptor used not only within the IDE but also on [JetBrains Marketplace](https://plugins.jetbrains.com/).
         *
         * Please restrict input to characters, numbers, and `.`/`-`/`_` symbols , and aim for a concise length.
         *
         * The entered value will populate the `<id>` element.
         *
         * @see PatchPluginXmlTask.pluginId
         * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__id">Plugin Configuration File: `id`</a>
         */
        val id: Property<String>

        /**
         * The plugin display name, visible to users (Title Case).
         *
         * The inputted value will be used to populate the `<name>` element.
         *
         * @see PatchPluginXmlTask.pluginName
         * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__name">Plugin Configuration File: `name`</a>
         */
        val name: Property<String>

        /**
         * The plugin version, presented in the Plugins settings dialog and on its JetBrains Marketplace page.
         *
         * For plugins uploaded to the JetBrains Marketplace, semantic versioning must be adhered to.
         *
         * The specified value will be used as an `<version>` element.
         *
         * @see PatchPluginXmlTask.pluginVersion
         * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__version">Plugin Configuration File: `version`</a>
         */
        val version: Property<String>

        /**
         * The plugin description, which is presented on the JetBrains Marketplace plugin page and in the Plugins settings dialog.
         * Basic HTML elements such as text formatting, paragraphs, and lists are permitted.
         *
         * The description content is automatically enclosed by `<![CDATA[... ]]>`.
         *
         * The supplied value will populate the `<description>` element.
         *
         * @see PatchPluginXmlTask.pluginDescription
         * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__description">Plugin Configuration File: `description`</a>
         */
        val description: Property<String>

        /**
         * A concise summary of new features, bug fixes, and alterations provided in the latest plugin version.
         * These change notes will be displayed on the JetBrains Marketplace plugin page and in the Plugins settings dialog.
         * Basic HTML elements such as text formatting, paragraphs, and lists are permitted.
         *
         * The change notes content is automatically encapsulated in `<![CDATA[... ]]>`.
         *
         * The inputted value will populate the `<change-notes>` element.
         *
         * @see PatchPluginXmlTask.changeNotes
         * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__change-notes">Plugin Configuration File: `change-notes`</a>
         */
        val changeNotes: Property<String>

        /**
         * Configures the `product-descriptor` section of the plugin.
         *
         * @see <a href="https://plugins.jetbrains.com/docs/marketplace/add-required-parameters.html">How to add required parameters for paid plugins</a>
         */
        @IntelliJPlatform
        interface ProductDescriptor {

            /**
             * The product code for the plugin, used in the JetBrains Sales System, needs to be pre-approved by JetBrains and must adhere to [specified requirements](https://plugins.jetbrains.com/docs/marketplace/obtain-a-product-code-from-jetbrains.html).
             *
             * The given value will be utilized as a `<product-descriptor code="">` element attribute.
             *
             * @see PatchPluginXmlTask.productDescriptorCode
             * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__product-descriptor">Plugin Configuration File: `product-descriptor`</a>
             */
            val code: Property<String>

            /**
             * The release date of the major version, formatted as `YYYYMMDD`.
             *
             * The supplied value will be used to populate the `<product-descriptor release-date="">` element attribute.
             *
             * @see PatchPluginXmlTask.productDescriptorReleaseDate
             * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__product-descriptor">Plugin Configuration File: `product-descriptor`</a>
             */
            val releaseDate: Property<String>

            /**
             * The major version, represented in a specific numerical format.
             *
             * The given value will be used as the `<product-descriptor release-version="">` element attribute.
             *
             * @see PatchPluginXmlTask.productDescriptorReleaseVersion
             * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__product-descriptor">Plugin Configuration File: `product-descriptor`</a>
             */
            val releaseVersion: Property<String>

            /**
             * The boolean value that indicates if the plugin is a [Freemium](https://plugins.jetbrains.com/docs/marketplace/freemium.html) plugin.
             *
             * The inputted value will be used for the `<product-descriptor optional="">` element attribute.
             *
             * Default value: `false`.
             *
             * @see PatchPluginXmlTask.productDescriptorOptional
             * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__product-descriptor">Plugin Configuration File: `product-descriptor`</a>
             */
            val optional: Property<Boolean>

            /**
             * Specifies the boolean value determining whether the plugin is an EAP release.
             *
             * The provided value will be assigned to the [`<product-descriptor eap="">`](https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__product-descriptor) element attribute.
             *
             * Default value: `false`.
             *
             * @see PatchPluginXmlTask.productDescriptorEap
             * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__product-descriptor">Plugin Configuration File: `product-descriptor`</a>
             */
            val eap: Property<Boolean>

            companion object : Registrable<ProductDescriptor> {
                override fun register(project: Project, target: Any) =
                    target.configureExtension<ProductDescriptor>(Extensions.PRODUCT_DESCRIPTOR)
            }
        }

        /**
         * Configures the `idea-version` section of the plugin.
         */
        @IntelliJPlatform
        interface IdeaVersion {

            /**
             * The earliest IDE version that is compatible with the plugin.
             *
             * The supplied value will be utilized as the `<idea-version since-build=""/>` element attribute.
             *
             * The default value is set to the `MAJOR` version based on the currently selected IntelliJ Platform, like `233`.
             *
             * @see PatchPluginXmlTask.sinceBuild
             * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__idea-version">Plugin Configuration File: `idea-version`</a>
             */
            val sinceBuild: Property<String>

            /**
             * The latest IDE version that is compatible with the plugin. An undefined value signifies compatibility with all IDEs starting from the version mentioned in `since-build`, including potential future builds that may cause compatibility issues.
             *
             * The given value will be assigned to the `<idea-version until-build=""/>` element attribute.
             *
             * The default value is set to the `MAJOR.*` version based on the currently selected IntelliJ Platform, such as `233.*`.
             *
             * The `until-build` attribute can be unset by setting `provider { null }` as a value.
             * Note that passing only `null` will make Gradle use a default value instead.
             *
             * @see PatchPluginXmlTask.untilBuild
             * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__idea-version">Plugin Configuration File: `idea-version`</a>
             */
            val untilBuild: Property<String>

            companion object : Registrable<IdeaVersion> {
                override fun register(project: Project, target: Any) =
                    target.configureExtension<IdeaVersion>(Extensions.IDEA_VERSION) {
                        val buildVersion = project.extensionProvider.map {
                            it.runCatching { productInfo.buildNumber.toVersion() }.getOrDefault(Version())
                        }
                        sinceBuild.convention(buildVersion.map { "${it.major}" })
                    }
            }
        }

        /**
         * Configures the `vendor` section of the plugin.
         */
        @IntelliJPlatform
        interface Vendor {

            /**
             * The name of the vendor or the organization ID (if created), as displayed in the Plugins settings dialog and on the JetBrains Marketplace plugin page.
             *
             * The supplied value will be used as the value for the `<vendor>` element.
             *
             * @see PatchPluginXmlTask.vendorName
             * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__vendor">Plugin Configuration File: `vendor`</a>
             */
            val name: Property<String>

            /**
             * The email address of the vendor.
             *
             * The given value will be utilized as the `<vendor email="">` element attribute.
             *
             * @see PatchPluginXmlTask.vendorEmail
             * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__vendor">Plugin Configuration File</a>
             */
            val email: Property<String>

            /**
             * The URL to the vendor's homepage.
             *
             * The supplied value will be assigned to the `<vendor url="">` element attribute.
             *
             * @see PatchPluginXmlTask.vendorUrl
             * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html#idea-plugin__vendor">Plugin Configuration File</a>
             */
            val url: Property<String>

            companion object : Registrable<Vendor> {
                override fun register(project: Project, target: Any) =
                    target.configureExtension<Vendor>(Extensions.VENDOR)
            }
        }

        companion object : Registrable<PluginConfiguration> {
            override fun register(project: Project, target: Any) =
                target.configureExtension<PluginConfiguration>(Extensions.PLUGIN_CONFIGURATION) {
                    version.convention(
                        project.provider {
                            project.version.toString().takeIf { it != "unspecified" }.orEmpty()
                        },
                    )
                }
        }
    }

    /**
     * Plugin publishing configuration.
     */
    @IntelliJPlatform
    interface Publishing {

        /**
         * The hostname used for publishing the plugin.
         *
         * Default value: [Locations.JETBRAINS_MARKETPLACE]
         *
         * @see PublishPluginTask.host
         */
        val host: Property<String>

        /**
         * Authorization token.
         *
         * @see PublishPluginTask.token
         */
        val token: Property<String>

        /**
         * A list of channel names to upload the plugin to.
         *
         * Default value: `listOf("default")`
         *
         * @see PublishPluginTask.channels
         */
        val channels: ListProperty<String>

        /**
         * Controls publishing when the packaged plugin version already exists in a destination channel.
         * [ExistingVersionStrategy.SKIP] is supported for JetBrains Marketplace, not IDE Services.
         * Override for one run with `publishPlugin --existing-version-strategy=skip`.
         *
         * Default value: [ExistingVersionStrategy.FAIL]
         *
         * @see PublishPluginTask.existingVersionStrategy
         */
        val existingVersionStrategy: Property<ExistingVersionStrategy>

        /**
         * Specifies if the IDE Services plugin repository service should be used.
         *
         * Default value: `false`
         *
         * @see PublishPluginTask.ideServices
         */
        val ideServices: Property<Boolean>

        /**
         * Publish the plugin update and mark it as hidden to prevent public release after approval.
         *
         * Default value: `false`
         *
         * @see PublishPluginTask.hidden
         * @see <a href="https://plugins.jetbrains.com/docs/marketplace/hidden-plugin.html">Hidden release</a>
         */
        val hidden: Property<Boolean>

        companion object : Registrable<Publishing> {
            override fun register(project: Project, target: Any) =
                target.configureExtension<Publishing>(Extensions.PUBLISHING) {
                    host.convention(Locations.JETBRAINS_MARKETPLACE)
                    token.convention(project.providers.environmentVariable(EnvironmentVariables.PUBLISH_TOKEN))
                    ideServices.convention(false)
                    channels.convention(listOf("default"))
                    existingVersionStrategy.convention(ExistingVersionStrategy.FAIL)
                    hidden.convention(false)
                }
        }
    }

    /**
     * Plugin signing configuration.
     *
     * @see SignPluginTask
     * @see <a href="https://plugins.jetbrains.com/docs/intellij/plugin-signing.html">Plugin Signing</a>
     */
    @IntelliJPlatform
    interface Signing {

        /**
         * A path to the local Marketplace ZIP Signer CLI tool to be used.
         *
         * @see SigningAware
         */
        val cliPath: RegularFileProperty

        /**
         * KeyStore file.
         * Refers to `ks` CLI option.
         *
         * @see SignPluginTask.keyStore
         */
        val keyStore: RegularFileProperty

        /**
         * KeyStore password.
         * Refers to `ks-pass` CLI option.
         *
         * @see SignPluginTask.keyStorePassword
         */
        val keyStorePassword: Property<String>

        /**
         * KeyStore key alias.
         * Refers to `ks-key-alias` CLI option.
         *
         * @see SignPluginTask.keyStoreKeyAlias
         */
        val keyStoreKeyAlias: Property<String>

        /**
         * KeyStore type.
         * Refers to `ks-type` CLI option.
         *
         * @see SignPluginTask.keyStoreType
         */
        val keyStoreType: Property<String>

        /**
         * JCA KeyStore Provider name.
         * Refers to `ks-provider-name` CLI option.
         *
         * @see SignPluginTask.keyStoreProviderName
         */
        val keyStoreProviderName: Property<String>

        /**
         * Encoded private key in the PEM format.
         * Refers to `key` CLI option.
         *
         * Takes precedence over the [privateKeyFile] property.
         *
         * @see SignPluginTask.privateKey
         */
        val privateKey: Property<String>

        /**
         * A file with an encoded private key in the PEM format.
         * Refers to `key-file` CLI option.
         *
         * @see SignPluginTask.privateKeyFile
         */
        val privateKeyFile: RegularFileProperty

        /**
         * Password required to decrypt the private key.
         * Refers to `key-pass` CLI option.
         *
         * @see SignPluginTask.password
         */
        val password: Property<String>

        /**
         * A string containing X509 certificates.
         * The first certificate from the chain will be used as a certificate authority (CA).
         * Refers to `cert` CLI option.
         *
         * Takes precedence over the [certificateChainFile] property.
         *
         * @see SignPluginTask.certificateChain
         */
        val certificateChain: Property<String>

        /**
         * Path to the file containing X509 certificates.
         * The first certificate from the chain will be used as a certificate authority (CA).
         * Refers to `cert-file` CLI option.
         *
         * @see SignPluginTask.certificateChainFile
         */
        val certificateChainFile: RegularFileProperty

        companion object : Registrable<Signing> {
            override fun register(project: Project, target: Any) =
                target.configureExtension<Signing>(Extensions.SIGNING) {
                    certificateChain.convention(project.providers.provider {
                        certificateChainFile.orNull?.let { return@provider null }
                        project.providers.environmentVariable(EnvironmentVariables.CERTIFICATE_CHAIN).orNull
                    })
                    privateKey.convention(project.providers.provider {
                        privateKeyFile.orNull?.let { return@provider null }
                        project.providers.environmentVariable(EnvironmentVariables.PRIVATE_KEY).orNull
                    })
                    password.convention(project.providers.environmentVariable(EnvironmentVariables.PRIVATE_KEY_PASSWORD))
                }
        }
    }

    /**
     * IntelliJ Plugin Verifier CLI tool configuration.
     *
     * @see PluginVerifierAware
     */
    @IntelliJPlatform
    interface PluginVerification : ExtensionAware {

        /**
         * The extension to define the IDEs to be used along with the IntelliJ Plugin Verifier CLI tool for the binary plugin verification.
         *
         * @see Ides
         */
        val ides
            get() = extensions.getByType<Ides>()

        fun ides(action: Action<in Ides>) {
            action.execute(ides)
        }

        fun ides(@DelegatesTo(value = Ides::class, strategy = Closure.DELEGATE_FIRST) action: Closure<*>) {
            action.delegate = ides
            action.resolveStrategy = Closure.DELEGATE_FIRST
            action.call()
        }


        /**
         * A path to the local IntelliJ Plugin Verifier CLI tool to be used.
         *
         * @see PluginVerifierAware
         */
        val cliPath: RegularFileProperty

        /**
         * The list of class prefixes from the external libraries.
         * The Plugin Verifier will not report `No such class` for classes of these packages.
         *
         * @see PluginVerification.externalPrefixes
         */
        val externalPrefixes: ListProperty<String>

        /**
         * Defines the verification level at which the task should fail if any reported issue matches.
         *
         * Default value: [FailureLevel.COMPATIBILITY_PROBLEMS]
         *
         * @see FailureLevel
         * @see PluginVerification.failureLevel
         */
        val failureLevel: ListProperty<FailureLevel>

        /**
         * The list of free arguments is passed directly to the IntelliJ Plugin Verifier CLI tool.
         *
         * They can be used in addition to the arguments that are provided by dedicated options.
         *
         * @see PluginVerification.freeArgs
         */
        val freeArgs: ListProperty<String>

        /**
         * A file that contains a list of problems that will be ignored in a report.
         *
         * @see PluginVerification.ignoredProblemsFile
         */
        val ignoredProblemsFile: RegularFileProperty

        /**
         * Specifies which subsystems of the IDE should be checked.
         *
         * Default value: [Subsystems.ALL]
         *
         * @see Subsystems
         * @see PluginVerification.subsystemsToCheck
         */
        val subsystemsToCheck: Property<Subsystems>

        /**
         * A flag that controls the output format - if set to `true`, the TeamCity compatible output will be returned to stdout.
         *
         * Default value: `false`
         *
         * @see PluginVerification.teamCityOutputFormat
         */
        val teamCityOutputFormat: Property<Boolean>

        /**
         * The path to the directory where verification reports will be saved.
         *
         * Default value: [ProjectLayout.getBuildDirectory]/reports/pluginVerifier
         *
         * @see PluginVerification.verificationReportsDirectory
         */
        val verificationReportsDirectory: DirectoryProperty

        /**
         * The output formats of the verification reports.
         *
         * When [failureLevel] contains [FailureLevel.NOT_DYNAMIC], the [VerificationReportsFormats.MARKDOWN] report is
         * requested additionally, as it is the only report the IntelliJ Plugin Verifier persists the dynamic plugin
         * eligibility status into.
         *
         * Default value: ([VerificationReportsFormats.PLAIN], [VerificationReportsFormats.HTML])
         *
         * @see VerificationReportsFormats
         * @see PluginVerification.verificationReportsFormats
         */
        val verificationReportsFormats: ListProperty<VerificationReportsFormats>

        /**
         * Determines whether the IntelliJ Plugin Verifier resolves plugin classes against the JetBrains Runtime (JBR)
         * bundled with each verified IDE, instead of a single runtime shared across all verified IDEs.
         *
         * When enabled (default), the `-runtime-dir` option is not passed to the Plugin Verifier, so it resolves classes
         * against the JBR bundled within each target IDE. The runtime associated with the IntelliJ Platform used to build
         * the plugin is still exposed through the `JAVA_HOME` environment variable and used only as a fallback for IDEs
         * that don't ship a bundled JBR.
         *
         * When disabled, the runtime associated with the IntelliJ Platform used to build the plugin is forced for all
         * verified IDEs via the `-runtime-dir` option — the behavior from before this option was introduced.
         *
         * Default value: `true`
         *
         * @see org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.useBundledRuntime
         * @see <a href="https://github.com/JetBrains/intellij-platform-gradle-plugin/issues/1611">#1611</a>
         */
        val useBundledRuntime: Property<Boolean>

        /**
         * The extension to define the IDEs to be used along with the IntelliJ Plugin Verifier CLI tool for the binary plugin verification.
         *
         * It provides a set of helpers which add relevant entries to the configuration, which later is used to resolve IntelliJ-based IDE binary releases.
         *
         * @param dependenciesHelper IntelliJ Platform dependencies helper instance
         * @param extensionProvider IntelliJ Platform extension instance provider
         */
        @IntelliJPlatform
        abstract class Ides @Inject constructor(
            private val dependenciesHelper: IntelliJPlatformDependenciesHelper,
            private val extensionProvider: Provider<IntelliJPlatformExtension>,
            private val objects: ObjectFactory,
            private val providers: ProviderFactory,
        ) {
            private val userConfigured = objects.property<Boolean>().convention(false)

            /**
             * Creates a configuration for the IntelliJ-based IDE with the specified type and version.
             *
             * @param configure IntelliJ Platform dependency configuration.
             */
            private fun createConfiguration(configure: IntelliJPlatformDependencyConfiguration.() -> Unit) =
                objects.newInstance<IntelliJPlatformDependencyConfiguration>(objects, extensionProvider)
                    .apply(configure)

            /**
             * Creates and configures an instance of [IntelliJPlatformDependencyConfiguration] and
             * adds an IntelliJ Platform dependency based on the provided configuration.
             *
             * @param configure IntelliJ Platform dependency configuration.
             */
            fun create(configure: IntelliJPlatformDependencyConfiguration.() -> Unit) {
                userConfigured.set(true)
                val configuration = createConfiguration(configure)
                dependenciesHelper.recordDeclaredIntelliJPlatforms(
                    listOf(configuration),
                    Configurations.INTELLIJ_PLUGIN_VERIFIER_IDES_DEPENDENCY,
                )
                val configurationsProvider = dependenciesHelper.provider { listOf(configuration) }
                createDependencies(configurationsProvider)
            }

            /**
             * Adds a dependency on the IntelliJ Platform.
             *
             * @param type The type of the IntelliJ Platform dependency.
             * @param version The version of the IntelliJ Platform dependency.
             * @param configure IntelliJ Platform dependency configuration.
             */
            @JvmOverloads
            fun create(
                type: Any,
                version: String,
                configure: IntelliJPlatformDependencyConfiguration.() -> Unit = {},
            ) = create {
                this.type = type.toIntelliJPlatformType(version)
                this.version = version
                configure()
            }

            /**
             * Adds a dependency on the IntelliJ Platform.
             *
             * @param type The type of the IntelliJ Platform dependency.
             * @param version The version of the IntelliJ Platform dependency.
             * @param configure IntelliJ Platform dependency configuration.
             */
            @JvmOverloads
            fun create(
                type: Any,
                version: Provider<String>,
                configure: IntelliJPlatformDependencyConfiguration.() -> Unit = {},
            ) = create {
                this.type = version.map { type.toIntelliJPlatformType(it) }
                this.version = version
                configure()
            }

            /**
             * Adds a dependency on the IntelliJ Platform.
             *
             * @param type The type of the IntelliJ Platform dependency.
             * @param version The version of the IntelliJ Platform dependency.
             * @param configure IntelliJ Platform dependency configuration.
             */
            @JvmOverloads
            fun create(
                type: Provider<*>,
                version: Provider<String>,
                configure: IntelliJPlatformDependencyConfiguration.() -> Unit = {},
            ) = create {
                this.type = type.zip(version) { typeValue, versionValue ->
                    typeValue.toIntelliJPlatformType(versionValue)
                }
                this.version = version
                configure()
            }

            /**
             * Adds a dependency on the IntelliJ Platform using a [Provider].
             *
             * @param provider The provider of an item to be mapped to the IntelliJ Platform dependency.
             * @param configure The configuration block to be applied to each created [IntelliJPlatformDependencyConfiguration].
             */
            @JvmName("createFromStringProvider")
            fun create(
                provider: Provider<String>,
                configure: IntelliJPlatformDependencyConfiguration.(String) -> Unit,
            ) = create(provider.map { listOf(it) }, configure)

            /**
             * Adds multiple dependencies on the IntelliJ Platform using a [Provider].
             *
             * @param provider The provider of a collection of items to be mapped to the IntelliJ Platform dependencies.
             * @param configure The configuration block to be applied to each created [IntelliJPlatformDependencyConfiguration].
             */
            fun create(
                provider: Provider<List<String>>,
                configure: IntelliJPlatformDependencyConfiguration.(String) -> Unit = { notation ->
                    val (type, version) = notation.parseIdeNotation()
                    this.type = type
                    this.version = version
                },
            ) = create(provider, isExplicit = true, configure = configure)

            private fun create(
                provider: Provider<List<String>>,
                isExplicit: Boolean,
                dependenciesEnabled: Provider<Boolean> = dependenciesHelper.provider { true },
                configure: IntelliJPlatformDependencyConfiguration.(String) -> Unit,
            ) {
                if (isExplicit) {
                    userConfigured.set(true)
                }
                val configurationsProvider = provider.map { items ->
                    items.map { item ->
                        createConfiguration { configure(item) }
                    }
                }
                createDependencies(configurationsProvider, dependenciesEnabled)
            }

            /**
             * Creates and configures dependencies for IntelliJ platform components.
             *
             * @param configurationsProvider A provider that supplies a list of IntelliJ platform dependency configurations to be used for setting up the required dependencies.
             * @param dependenciesEnabled Whether generated platform dependencies are needed for this configuration.
             */
            private fun createDependencies(
                configurationsProvider: Provider<List<IntelliJPlatformDependencyConfiguration>>,
                dependenciesEnabled: Provider<Boolean> = dependenciesHelper.provider { true },
            ) {
                dependenciesHelper.addPluginVerifierIdeDependencies(
                    configurationsProvider = configurationsProvider,
                    dependenciesEnabled = dependenciesEnabled,
                )
            }

            internal fun resolve(dependency: Dependency) = dependenciesHelper.resolvePluginVerifierIde(dependency)

            private fun createInstallerDependencies(
                notationsProvider: Provider<List<String>>,
                isExplicit: Boolean = true,
                dependenciesEnabled: Provider<Boolean> = dependenciesHelper.provider { true },
            ) = create(notationsProvider, isExplicit, dependenciesEnabled) { notation ->
                val (type, version) = notation.parseIdeNotation()
                this.type = type
                this.version = version
                this.useInstaller = true
            }

            private fun defaultRecommended() {
                val dependenciesEnabled = providers[GradleProperties.VerifyPluginDefaultRecommendedIdes]
                    .zip(userConfigured) { enabled, configured ->
                        enabled && !configured
                    }

                createInstallerDependencies(
                    notationsProvider = productReleaseNotations(),
                    isExplicit = false,
                    dependenciesEnabled = dependenciesEnabled,
                )
            }

            /**
             * Adds the local IDE to be used for testing with the IntelliJ Plugin Verifier.
             *
             * @param localPath The provider for the type of the IntelliJ Platform dependency. Accepts either [String], [File], or [Directory].
             */
            fun local(localPath: Provider<*>) {
                userConfigured.set(true)
                dependenciesHelper.addIntelliJPlatformLocalDependency(
                    localPathProvider = localPath,
                    configurationName = Configurations.INTELLIJ_PLUGIN_VERIFIER_IDES_LOCAL_INSTANCE,
                    intellijPlatformConfigurationName = Configurations.INTELLIJ_PLUGIN_VERIFIER_IDES.withRandomSuffix,
                )
            }

            /**
             * Adds the local IDE to be used for testing with the IntelliJ Plugin Verifier.
             *
             * @param localPath The IntelliJ Platform dependency.
             */
            fun local(localPath: String) = local(dependenciesHelper.provider { localPath })

            /**
             * Adds the local IDE to be used for testing with the IntelliJ Plugin Verifier.
             *
             * @param localPath The IntelliJ Platform dependency.
             */
            fun local(localPath: File) = local(dependenciesHelper.provider { localPath })

            /**
             * Adds the local IDE to be used for testing with the IntelliJ Plugin Verifier.
             *
             * @param localPath The IntelliJ Platform dependency.
             */
            fun local(localPath: Directory) = local(dependenciesHelper.provider { localPath })

            /**
             * Adds the currently targeted IntelliJ Platform to be used for testing with the IntelliJ Plugin Verifier.
             */
            fun current() = local(
                dependenciesHelper.platformPathProvider(Configurations.INTELLIJ_PLATFORM_DEPENDENCY).map { it.toFile() },
            )


            /**
             * Adds the latest available IntelliJ Platform of the currently used type to be used for testing with the IntelliJ Plugin Verifier.
             *
             * @see ProductReleasesFilterParameters
             */
            fun latest(configure: ProductReleasesFilterParameters.() -> Unit = {}) = createInstallerDependencies(
                productReleaseNotations(configure).map { notations ->
                    notations
                        .map { it.parseIdeNotation() }
                        .distinctBy { (type, _) -> type.code }
                        .map { (type, version) -> "${type.code}-$version" }
                },
            )

            /**
             * Retrieves matching IDEs using the default configuration based on the currently used IntelliJ Platform and applies them
             * for IntelliJ Platform Verifier.
             *
             * @see ProductReleasesFilterParameters
             */
            fun recommended() = createInstallerDependencies(productReleaseNotations())

            /**
             * Helper to fall back to the [recommended] IDE list when the receiver provider is absent.
             */
            @JvmName("orRecommendedFromStringProvider")
            fun Provider<String>.orRecommended() = map { listOf(it) }.orRecommended()

            /**
             * Helper to fall back to the [recommended] IDE list when the receiver provider is absent.
             */
            fun Provider<List<String>>.orRecommended() = orElse(productReleaseNotations())

            /**
             * Retrieves matching IDEs using custom filter parameters.
             *
             * @see ProductReleasesFilterParameters
             */
            fun select(configure: ProductReleasesFilterParameters.() -> Unit = {}) =
                createInstallerDependencies(productReleaseNotations(configure))

            /**
             * Provides IDE release notations using [ProductReleasesFilterParameters].
             */
            private fun productReleaseNotations(configure: ProductReleasesFilterParameters.() -> Unit = {}) =
                dependenciesHelper.createRecommendedPluginVerifierIdesProvider(configure)

            companion object {
                fun register(
                    dependenciesHelper: IntelliJPlatformDependenciesHelper,
                    extensionProvider: Provider<IntelliJPlatformExtension>,
                    objects: ObjectFactory,
                    providers: ProviderFactory,
                    target: Any,
                ) =
                    target.configureExtension<Ides>(
                        Extensions.IDES,
                        dependenciesHelper,
                        extensionProvider,
                        objects,
                        providers,
                    ).also {
                        it.defaultRecommended()
                    }
            }
        }

        companion object : Registrable<PluginVerification> {
            override fun register(project: Project, target: Any) =
                target.configureExtension<PluginVerification>(Extensions.PLUGIN_VERIFICATION) {
                    failureLevel.convention(listOf(
                        FailureLevel.COMPATIBILITY_PROBLEMS,
                        FailureLevel.INTERNAL_API_USAGES,
                        FailureLevel.OVERRIDE_ONLY_API_USAGES,
                ))
                    verificationReportsDirectory.convention(project.layout.buildDirectory.dir("reports/pluginVerifier"))
                    verificationReportsFormats.convention(
                        listOf(
                            VerificationReportsFormats.PLAIN,
                            VerificationReportsFormats.HTML,
                        )
                    )
                    teamCityOutputFormat.convention(false)
                    subsystemsToCheck.convention(Subsystems.ALL)
                    useBundledRuntime.convention(true)
                }
        }
    }

    @IntelliJPlatform
    abstract class NativeVariants @Inject constructor(
        objects: ObjectFactory,
    ) : ExtensionAware {

        val linux = objects.newInstance<Platform>()
        val mac = objects.newInstance<Platform>()
        val windows = objects.newInstance<Platform>()

        fun linux(action: Action<in Platform>) {
            action.execute(linux)
        }

        fun linux(@DelegatesTo(value = Platform::class, strategy = Closure.DELEGATE_FIRST) action: Closure<*>) {
            action.delegate = linux
            action.resolveStrategy = Closure.DELEGATE_FIRST
            action.call()
        }

        fun mac(action: Action<in Platform>) {
            action.execute(mac)
        }

        fun mac(@DelegatesTo(value = Platform::class, strategy = Closure.DELEGATE_FIRST) action: Closure<*>) {
            action.delegate = mac
            action.resolveStrategy = Closure.DELEGATE_FIRST
            action.call()
        }

        fun windows(action: Action<in Platform>) {
            action.execute(windows)
        }

        fun windows(@DelegatesTo(value = Platform::class, strategy = Closure.DELEGATE_FIRST) action: Closure<*>) {
            action.delegate = windows
            action.resolveStrategy = Closure.DELEGATE_FIRST
            action.call()
        }

        /**
         * Publish the plugin update in multiple variants for different OSes and architectures.
         *
         * Requires plugin compatibility to start at IntelliJ Platform 2026.1 (`since-build` 261) or later.
         *
         * Default value: `false`
         */
        abstract val enabled: Property<Boolean>

        internal operator fun get(variant: Variant) = with(variant) {
            when (os) {
                "linux" -> linux
                "mac" -> mac
                "windows" -> windows
                else -> error("Unsupported operating system: $os")
            }.let { platform ->
                when (arch) {
                    "x86_64" -> platform.x86_64
                    "arm64" -> platform.arm64
                    else -> error("Unsupported architecture: $arch")
                }
            }
        }

        abstract class Platform {
            abstract val x86_64: ConfigurableFileCollection
            abstract val arm64: ConfigurableFileCollection
        }

        companion object : Registrable<NativeVariants> {
            override fun register(project: Project, target: Any) =
                target.configureExtension<NativeVariants>(Extensions.NATIVE_VARIANTS) {
                    enabled.convention(false)
                }
        }
    }

    companion object : Registrable<IntelliJPlatformExtension> {
        override fun register(project: Project, target: Any) =
            target.configureExtension<IntelliJPlatformExtension>(
                Extensions.INTELLIJ_PLATFORM,
                project.configurations,
                project.providers,
            ) {
                autoReload.convention(true)
                buildSearchableOptions.convention(true)
                instrumentCode.convention(true)
                projectName.convention(project.name)
                sandboxContainer.convention(project.extensionProvider.flatMap { it.caching.path.dir(Sandbox.CONTAINER) })
                val projectDirectory = project.layout.projectDirectory.asFile
                subscriptionKey.convention(
                    project.layout.file(
                        project.providers[GradleProperties.SubscriptionKey].map { path ->
                            path.takeUnless(String::isBlank)?.let {
                                File(it.expandUserHome).let { file ->
                                    when {
                                        file.isAbsolute -> file
                                        else -> projectDirectory.resolve(file.path)
                                    }
                                }
                            }
                        },
                    ),
                )
                splitMode.convention(false)
                splitModeTarget.conventionFrom(pluginInstallationTarget)
            }
    }
}
