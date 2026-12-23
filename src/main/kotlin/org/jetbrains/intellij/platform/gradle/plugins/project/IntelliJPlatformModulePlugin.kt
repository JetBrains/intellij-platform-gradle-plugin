// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.

package org.jetbrains.intellij.platform.gradle.plugins.project

import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.Dependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.component.ProjectComponentSelector
import org.gradle.api.attributes.*
import org.gradle.api.attributes.java.TargetJvmVersion
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.kotlin.dsl.*
import org.jetbrains.intellij.platform.gradle.Constants.Configurations
import org.jetbrains.intellij.platform.gradle.Constants.Configurations.Attributes
import org.jetbrains.intellij.platform.gradle.Constants.Plugins
import org.jetbrains.intellij.platform.gradle.Constants.Tasks
import org.jetbrains.intellij.platform.gradle.attributes.ComposedJarRule
import org.jetbrains.intellij.platform.gradle.attributes.DistributionRule
import org.jetbrains.intellij.platform.gradle.extensions.IntelliJPlatformTestingExtension
import org.jetbrains.intellij.platform.gradle.services.IntelliJPlatformProjectsService
import org.jetbrains.intellij.platform.gradle.services.RequestedIntelliJPlatformsService
import org.jetbrains.intellij.platform.gradle.services.registerClassLoaderScopedBuildService
import org.jetbrains.intellij.platform.gradle.tasks.*
import org.jetbrains.intellij.platform.gradle.tasks.aware.SplitModeAware.PluginInstallationTarget
import org.jetbrains.intellij.platform.gradle.tasks.aware.asExplicitPluginInstallationTarget
import org.jetbrains.intellij.platform.gradle.tasks.aware.asPluginInstallationTarget
import org.jetbrains.intellij.platform.gradle.tasks.companion.JarCompanion
import org.jetbrains.intellij.platform.gradle.tasks.companion.TestCompanion
import org.jetbrains.intellij.platform.gradle.utils.Logger
import org.jetbrains.intellij.platform.gradle.utils.create
import org.jetbrains.intellij.platform.gradle.utils.dependenciesHelper
import org.jetbrains.intellij.platform.gradle.utils.extensionProvider
import java.util.concurrent.ConcurrentHashMap

abstract class IntelliJPlatformModulePlugin : Plugin<Project> {

    private val log = Logger(javaClass)

    companion object {
        private const val ROOT_PROJECT_PATH = ":"

        /**
         * Declarable configurations on which a project dependency pointing at another IntelliJ Platform module can be
         * registered. The [Attributes.COMPOSED_JAR_NAME] request is attached to those project dependencies directly,
         * rather than to the resolvable compile/test classpaths, so it never reaches arbitrary third-party modules.
         *
         * See: https://github.com/JetBrains/intellij-platform-gradle-plugin/issues/1889
         */
        private val COMPOSED_JAR_PROJECT_DEPENDENCY_CONFIGURATIONS = setOf(
            JavaPlugin.API_CONFIGURATION_NAME,
            JavaPlugin.COMPILE_ONLY_API_CONFIGURATION_NAME,
            JavaPlugin.COMPILE_ONLY_CONFIGURATION_NAME,
            JavaPlugin.IMPLEMENTATION_CONFIGURATION_NAME,
            JavaPlugin.RUNTIME_ONLY_CONFIGURATION_NAME,
            "testFixturesApi",
            "testFixturesImplementation",
            "testFixturesCompileOnly",
            "testFixturesRuntimeOnly",
        )
    }

    override fun apply(project: Project) {
        log.info("Configuring plugin: ${Plugins.MODULE}")

        val dependenciesHelper = project.dependenciesHelper

        with(project.plugins) {
            apply(IntelliJPlatformBasePlugin::class)
        }

        dependenciesHelper.registerPlatformPathProvider()

        val intellijPlatformProjects = project.gradle
            .registerClassLoaderScopedBuildService(IntelliJPlatformProjectsService::class)
            .get()
            .also { it.markModuleProject(project.path) }
        intellijPlatformProjects.registerModulePluginInstallationTarget(
            project.path,
            project.extensionProvider.flatMap {
                it.pluginInstallationTarget.orElse(it.splitModeTarget.asExplicitPluginInstallationTarget())
            },
        )

        // To understand what is going on below read & watch this:
        // https://youtu.be/2gPJD0mAres?t=461
        // https://www.youtube.com/watch?v=8z5KFCLZDd0
        // https://docs.gradle.org/current/userguide/variant_attributes.html#sec:standard_attributes
        // https://docs.gradle.org/current/userguide/cross_project_publications.html#sec:variant-aware-sharing
        val compileJavaTaskProvider = project.tasks.named<JavaCompile>(Tasks.External.COMPILE_JAVA)
        with(project.configurations) configurations@{
            fun Configuration.applyVariantCommonAttributes(block: AttributeContainer.() -> Unit = {}) {
                attributes {
                    attribute(Bundling.BUNDLING_ATTRIBUTE, project.objects.named(Bundling.EXTERNAL))
                    attribute(Category.CATEGORY_ATTRIBUTE, project.objects.named(Category.LIBRARY))

                    // https://github.com/JetBrains/intellij-platform-gradle-plugin/issues/1772
                    // https://docs.gradle.org/current/userguide/cross_project_publications.html#targeting-different-platforms
                    // > By default, the org.gradle.jvm.version is set to the value of the release property
                    // > (or as fallback to the targetCompatibility value) of the main compilation task of the source set.
                    attributeProvider(
                        TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE,
                        compileJavaTaskProvider.map { task ->
                            task.options.release.orNull
                                ?: JavaVersion.toVersion(task.targetCompatibility).majorVersion.toInt()
                        },
                    )

                    attributes.attribute(Attributes.jvmEnvironment, "standard-jvm")
                    attributes.attribute(Attributes.kotlinJPlatformType, "jvm")

                    block()
                }
            }

            create(
                name = Configurations.INTELLIJ_PLATFORM_COMPOSED_JAR_API,
                description = "IntelliJ Platform final composed Jar archive Api",
            ) {
                /**
                 * Setting both flags to `true` is deprecated:
                 *
                 * > For backwards compatibility, both flags have a default value of true, but as a plugin author,
                 * > you should always determine the right values for those flags, or you might accidentally introduce resolution errors.
                 *
                 * See: https://docs.gradle.org/current/userguide/declaring_dependencies_adv.html#sec:resolvable-consumable-configs
                 */
                isCanBeConsumed = true
                isCanBeResolved = false

                // TODO: a possible fix for #1892
                // applyVariantCommonAttributes {
                //     attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage.JAVA_API))
                //     attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, project.objects.named(Attributes.COMPOSED_JAR_NAME))
                // }

                /**
                 * A separate consumable [Configurations.INTELLIJ_PLATFORM_COMPOSED_JAR_API] configuration is necessary so that we can register
                 * a separate outgoing variant with `attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage.JAVA_API))` so that custom
                 * configurations `api` & `compileOnlyApi` created by the `java-library` plugin can actually work.
                 * See: https://docs.gradle.org/current/userguide/java_library_plugin.html
                 *
                 * We can't extend here from `apiElements` because then we will inherit its `-base.jar` registered
                 * by the java plugin by default, which we don't want.
                 */
                extendsFrom(
                    this@configurations[Configurations.External.API],
                    this@configurations[Configurations.External.COMPILE_ONLY_API],
                )
            }

            create(
                name = Configurations.INTELLIJ_PLATFORM_COMPOSED_JAR,
                description = "IntelliJ Platform final composed Jar archive",
            ) {
                isCanBeConsumed = true
                isCanBeResolved = true

                applyVariantCommonAttributes {
                    attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage.JAVA_RUNTIME))
                    attribute(
                        LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                        project.objects.named(Attributes.COMPOSED_JAR_NAME),
                    )
                }

                /**
                 * We can't extend here from [Configurations.External.RUNTIME_ELEMENTS] because then
                 * we will inherit its `-base.jar` registered by the java plugin by default, which we don't want.
                 */
                extendsFrom(
                    this@configurations[Configurations.External.IMPLEMENTATION],
                    this@configurations[Configurations.External.RUNTIME_ONLY],
                )
            }
            create(
                name = Configurations.INTELLIJ_PLATFORM_DISTRIBUTION,
                description = "IntelliJ Platform distribution Zip archive",
            ) {
                /**
                 * Setting both flags to `true` is deprecated:
                 *
                 * > For backwards compatibility, both flags have a default value of true, but as a plugin author,
                 * > you should always determine the right values for those flags, or you might accidentally introduce resolution errors.
                 *
                 * See: https://docs.gradle.org/current/userguide/declaring_dependencies_adv.html#sec:resolvable-consumable-configs
                 */
                isCanBeConsumed = true
                isCanBeResolved = false

                applyVariantCommonAttributes {
                    attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage.JAVA_RUNTIME))
                }
            }

            create(
                name = Configurations.INTELLIJ_PLATFORM_PLUGIN_MODULE,
                description = "IntelliJ Platform plugin module",
            ) { isTransitive = false }

            create(
                name = Configurations.INTELLIJ_PLATFORM_PLUGIN_COMPOSED_MODULE,
                description = "IntelliJ Platform plugin composed module",
            ) { isTransitive = false }

            val composedJarLibraryElements = project.objects.named<LibraryElements>(Attributes.COMPOSED_JAR_NAME)
            val requestComposedJar: AttributeContainer.() -> Unit = {
                attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, composedJarLibraryElements)
            }

            listOf(
                Configurations.INTELLIJ_PLATFORM_TEST_CLASSPATH,
                Configurations.INTELLIJ_PLATFORM_TEST_RUNTIME_CLASSPATH,
                Configurations.INTELLIJ_PLATFORM_RUNTIME_CLASSPATH,
                Configurations.INTELLIJ_PLATFORM_SANDBOX_RUNTIME_CLASSPATH,
                Configurations.INTELLIJ_PLATFORM_TEST_SANDBOX_RUNTIME_CLASSPATH,
                // The user-facing compile/test classpaths are intentionally NOT forced here anymore.
                // Forcing the attribute on the whole configuration made Gradle apply it to every resolved
                // component, including arbitrary third-party modules, which collapsed a module pulled both
                // plain and via a transitive classifier into a single composed-jar node and dropped the
                // classifier artifact. See: https://github.com/JetBrains/intellij-platform-gradle-plugin/issues/1889
                Configurations.INTELLIJ_PLATFORM_PLUGIN_MODULE,
                Configurations.INTELLIJ_PLATFORM_PLUGIN_COMPOSED_MODULE,
            ).forEach {
                named(it) {
                    attributes(requestComposedJar)
                }
            }

            // Instead of forcing `composed-jar` on the whole compile/test classpath, request it per project
            // dependency. Own IntelliJ Platform modules travel as project dependencies, so tagging those keeps
            // the instrumented and module-composed output on the classpath, while external modules resolve with
            // standard Gradle variant selection again (fixing #1889). Attaching the attribute to every project
            // dependency is safe: the previous configuration-wide forcing already requested `composed-jar` for
            // every project dependency reaching these classpaths, and `ComposedJarRule` keeps a plain `jar`
            // produced by a non-plugin project compatible with the request.
            matching { it.name in COMPOSED_JAR_PROJECT_DEPENDENCY_CONFIGURATIONS }.configureEach {
                dependencies.withType<ProjectDependency>().configureEach {
                    // Explicit targets and artifacts forbid attributes (#2247).
                    if (targetConfiguration == null && artifacts.isEmpty()) {
                        attributes(requestComposedJar)
                    }
                }
            }

            // JVM test suites finalize their dependencies before adding them (#2310). Request
            // the variant at resolution without mutating or replacing the declared dependencies.
            val testProjects = listOf(
                JavaPlugin.TEST_IMPLEMENTATION_CONFIGURATION_NAME,
                JavaPlugin.TEST_COMPILE_ONLY_CONFIGURATION_NAME,
                JavaPlugin.TEST_RUNTIME_ONLY_CONFIGURATION_NAME,
            ).associateWith { configurationName ->
                val paths = ConcurrentHashMap.newKeySet<String>()
                named(configurationName) {
                    dependencies.withType<ProjectDependency>().configureEach {
                        if (targetConfiguration == null && artifacts.isEmpty()) {
                            paths += path
                        }
                    }
                }
                paths
            }
            val currentBuildPath = project.rootProject.buildTreePath
            configureEach {
                val targets = mutableListOf<Set<String>>()
                incoming.beforeResolve {
                    // Suite dependencies can be realized during resolution, so keep the sets live.
                    hierarchy.mapNotNullTo(targets) { testProjects[it.name] }
                }
                // Register before the consumer's own substitution rules so those take precedence.
                resolutionStrategy.dependencySubstitution {
                    all {
                        val selector = requested as? ProjectComponentSelector ?: return@all
                        // Explicit capabilities (e.g. test fixtures) select their own variant.
                        // Do not force composed JARs on those variants.
                        if (selector.capabilitySelectors.isNotEmpty()) return@all
                        if (selector.buildPath != currentBuildPath || targets.none { selector.projectPath in it }) {
                            return@all
                        }
                        useTarget(variant(selector) {
                            attributes {
                                // Gradle supplies an empty container for a substituted variant.
                                fun <T : Any> copyAttribute(key: Attribute<T>) {
                                    selector.attributes.getAttribute(key)?.let { attribute(key, it) }
                                }
                                selector.attributes.keySet().forEach { copyAttribute(it) }
                                requestComposedJar()
                            }
                        })
                    }
                }
            }

            listOf(
                Configurations.INTELLIJ_PLATFORM_DISTRIBUTION,
                Configurations.INTELLIJ_PLATFORM_PLUGIN_LOCAL,
                Configurations.INTELLIJ_PLATFORM_PLUGIN,
            ).forEach {
                named(it) {
                    attributes {
                        attribute(
                            LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                            project.objects.named(Attributes.DISTRIBUTION_NAME),
                        )
                    }
                }
            }

            named(Configurations.INTELLIJ_PLATFORM_PLUGIN_ELEMENTS) {
                isCanBeConsumed = true
            }
        }

        with(project.dependencies) {
            attributesSchema {
                attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE) {
                    compatibilityRules.add(ComposedJarRule::class)
                    compatibilityRules.add(DistributionRule::class)
                }
            }
        }

        if (project.path != ROOT_PROJECT_PATH) {
            val rootRequestedIntelliJPlatforms = project.gradle
                .registerClassLoaderScopedBuildService(RequestedIntelliJPlatformsService::class, ROOT_PROJECT_PATH) {
                    parameters.useInstaller = true
                }
                .get()

            dependenciesHelper.registerIntelliJPlatformRequestProvider(
                requestProvider = project.provider {
                    when {
                        dependenciesHelper.hasExplicitIntelliJPlatformDependency() -> null
                        !intellijPlatformProjects.isPluginProject(ROOT_PROJECT_PATH) -> null
                        !rootRequestedIntelliJPlatforms.hasExplicit() -> null
                        else -> rootRequestedIntelliJPlatforms[Configurations.INTELLIJ_PLATFORM_DEPENDENCY].orNull
                    }
                },
                isExplicit = false,
            )

            dependenciesHelper.addIntelliJPlatformLocalDependency(
                localPathProvider = project.provider {
                    when {
                        dependenciesHelper.hasExplicitIntelliJPlatformDependency() -> null
                        !intellijPlatformProjects.isPluginProject(ROOT_PROJECT_PATH) -> null
                        !rootRequestedIntelliJPlatforms.hasExplicit() -> null
                        else -> intellijPlatformProjects.getPlatformPathProvider(ROOT_PROJECT_PATH)?.orNull?.toFile()
                    }
                },
                isExplicit = false,
            )
        }

        val intellijPlatformPluginModuleConfiguration =
            project.configurations[Configurations.INTELLIJ_PLATFORM_PLUGIN_MODULE]
        val intellijPlatformPluginComposedModuleConfiguration =
            project.configurations[Configurations.INTELLIJ_PLATFORM_PLUGIN_COMPOSED_MODULE]

        fun createPluginModuleDependenciesConfiguration(name: String, description: String) =
            project.configurations.create(name, description) {
                attributes {
                    attribute(Attributes.extracted, true)
                    attribute(Attributes.pluginLibrariesFiltered, true)
                    attribute(Attributes.localPluginsNormalized, true)
                    attribute(
                        LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                        project.objects.named(Attributes.DISTRIBUTION_NAME),
                    )
                }
            }

        val intellijPlatformBackendPluginModuleDependenciesConfiguration = createPluginModuleDependenciesConfiguration(
            name = Configurations.INTELLIJ_PLATFORM_BACKEND_PLUGIN_MODULE_DEPENDENCIES,
            description = "IntelliJ Platform backend plugin dependencies inherited from plugin modules",
        )
        val intellijPlatformFrontendPluginModuleDependenciesConfiguration = createPluginModuleDependenciesConfiguration(
            name = Configurations.INTELLIJ_PLATFORM_FRONTEND_PLUGIN_MODULE_DEPENDENCIES,
            description = "IntelliJ Platform frontend plugin dependencies inherited from plugin modules",
        )
        val intellijPlatformPluginModuleDependenciesConfiguration = createPluginModuleDependenciesConfiguration(
            name = Configurations.INTELLIJ_PLATFORM_PLUGIN_MODULE_DEPENDENCIES,
            description = "IntelliJ Platform plugin dependencies inherited from plugin modules",
        ).apply {
            extendsFrom(
                intellijPlatformBackendPluginModuleDependenciesConfiguration,
                intellijPlatformFrontendPluginModuleDependenciesConfiguration,
            )
        }

        project.configurations[Configurations.INTELLIJ_PLATFORM_PLUGIN_ELEMENTS].extendsFrom(
            intellijPlatformPluginModuleDependenciesConfiguration,
        )

        val pluginDependencyModuleDependencies = ConcurrentHashMap<String, ProjectDependency>()
        fun inheritPluginDependencies(dependency: ProjectDependency) {
            pluginDependencyModuleDependencies.putIfAbsent(dependency.path, dependency)
        }

        val pluginModuleDependencyPaths = ConcurrentHashMap.newKeySet<String>()
        intellijPlatformPluginModuleConfiguration.dependencies.whenObjectAdded(
            Unit.closureOf<Dependency> {
                if (this is ProjectDependency) {
                    pluginModuleDependencyPaths += path
                    inheritPluginDependencies(this)
                }
            },
        )
        val pluginComposedModuleDependencyPaths = ConcurrentHashMap.newKeySet<String>()
        intellijPlatformPluginComposedModuleConfiguration.dependencies.whenObjectAdded(
            Unit.closureOf<Dependency> {
                if (this is ProjectDependency) {
                    pluginComposedModuleDependencyPaths += path
                    inheritPluginDependencies(this)
                }
            },
        )

        val rootPluginInstallationTargetProvider = project.extensionProvider.flatMap {
            it.pluginInstallationTarget
                .orElse(it.splitModeTarget.asPluginInstallationTarget())
                .orElse(PluginInstallationTarget.BACKEND)
        }

        fun modulePluginInstallationTarget(dependency: ProjectDependency): PluginInstallationTarget {
            val rootTarget = rootPluginInstallationTargetProvider.get()

            return intellijPlatformProjects.resolveModulePluginInstallationTarget(dependency.path, rootTarget)
        }

        fun Configuration.addPluginModuleDependenciesFor(target: PluginInstallationTarget) {
            dependencies.addAllLater(
                project.provider {
                    pluginDependencyModuleDependencies.values
                        .asSequence()
                        .filter { intellijPlatformProjects.isPureModuleProject(it.path) }
                        .filter { modulePluginInstallationTarget(it).includes(target) }
                        .sortedBy { it.path }
                        .map {
                            project.dependencies.project(
                                mapOf(
                                    "path" to it.path,
                                    "configuration" to Configurations.INTELLIJ_PLATFORM_PLUGIN_ELEMENTS,
                                ),
                            )
                        }
                        .toList()
                },
            )
        }

        project.tasks.withType<PrepareSandboxTask>().configureEach {
            pluginsClasspath.from(
                project.provider {
                    when (effectivePluginInstallationTarget.get()) {
                        PluginInstallationTarget.BACKEND -> intellijPlatformBackendPluginModuleDependenciesConfiguration
                        PluginInstallationTarget.FRONTEND -> intellijPlatformFrontendPluginModuleDependenciesConfiguration
                        PluginInstallationTarget.BOTH -> intellijPlatformPluginModuleDependenciesConfiguration
                    }
                },
            )
        }

        intellijPlatformBackendPluginModuleDependenciesConfiguration.addPluginModuleDependenciesFor(
            PluginInstallationTarget.BACKEND,
        )
        intellijPlatformFrontendPluginModuleDependenciesConfiguration.addPluginModuleDependenciesFor(
            PluginInstallationTarget.FRONTEND,
        )

        val inferredPluginModuleDependencies = ConcurrentHashMap<String, ProjectDependency>()
        fun addInferredPluginModuleDependency(dependency: ProjectDependency) {
            inferredPluginModuleDependencies.putIfAbsent(dependency.path, dependency)
        }

        listOf(
            Configurations.External.API,
            Configurations.External.IMPLEMENTATION,
            Configurations.External.RUNTIME_ONLY,
        ).forEach { configurationName ->
            project.configurations[configurationName].dependencies
                .withType<ProjectDependency>()
                .all(::addInferredPluginModuleDependency)
        }

        // Dependency iteration during project configuration must not freeze inference before module plugins are applied.
        intellijPlatformPluginModuleConfiguration.withDependencies {
            val inferredDependencies = inferredPluginModuleDependencies.values
                .asSequence()
                .filterNot { it.path in pluginModuleDependencyPaths }
                .filterNot { it.path in pluginComposedModuleDependencyPaths }
                .filter { intellijPlatformProjects.isPureModuleProject(it.path) }
                .sortedBy { it.path }
                .toList()
            addAllLater(project.provider { inferredDependencies })
        }

        IntelliJPlatformTestingExtension.register(
            project = project,
            dependenciesHelper = dependenciesHelper,
            target = project,
        )

        listOf(
            // Build Module
            GenerateManifestTask,
            JarCompanion,
            InstrumentCodeTask,
            InstrumentedJarTask,
            ComposedJarTask,
            PrepareSandboxTask,
            CleanSandboxTask,

            // Test Module
            PrepareTestTask,
            TestCompanion,
            TestIdeTask,

            // Verify Module
            VerifyPluginProjectConfigurationTask,
        ).forEach {
            it.register(project)
        }
    }
}
