# GitHub Workflows

## Matrix testing

After wrapper validation, [`build.yml`](build.yml) starts one [test workflow](reusable-tests.yml) per OS:
Ubuntu, Windows, and macOS. As soon as that OS's cache prime finishes, its unit and integration suites can run
in parallel. A slow or failed prime does not hold up the other operating systems.

Each suite tests the minimum Gradle version (`9.0.0`), the current release (`9.9.3`), and `nightly`, including on
pull requests: 9 unit jobs and 9 integration jobs. [`integration-tests.yml`](integration-tests.yml) runs only
the 9 integration jobs on manual dispatch. [`single-unitTest.yml`](single-unitTest.yml) runs one selected unit test
configuration, optionally filtered by test name.

When updating the current Gradle version, update the [unit](reusable-unitTests.yml) and
[integration](reusable-integrationTests.yml) matrices, the [prime version](reusable-tests.yml),
and the [manual unit-test default](single-unitTest.yml).

The build calls the OS workflows separately so the release draft can check each OS's unit result. On pushes it waits
for the build and OS workflows to finish, but an integration-only failure does not block the draft.

## IntelliJ Platform test cache

The [prime job](reusable-prime-intellij-platform-test-cache.yml) looks up the exact keys for both `.intellijPlatform`
and `.testKit` under `.gradle/testGradleHome`. On two hits it finishes after checkout and lookup, without freeing disk
space, setting up Java/Gradle, or downloading cache archives. On either miss it restores available caches (including
same-OS fallbacks), runs the warmup test, and saves only missing, populated entries under their exact keys.

The [shared setup](../actions/setup-test-environment/action.yml) defines the cache keys and prepares test runners.
The IntelliJ Platform key changes with Gradle inputs and test fixtures, not ordinary production-source edits. The
TestKit key includes the OS, nested Gradle version, and Gradle input hash. Matrix jobs restore both caches read-only;
only the prime and writable single-test jobs save entries.
