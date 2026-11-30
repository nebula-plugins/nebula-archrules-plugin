package com.netflix.nebula.archrules.gradle

import nebula.test.dsl.TestProjectRunner
import nebula.test.dsl.main
import nebula.test.dsl.plugins
import nebula.test.dsl.repositories
import nebula.test.dsl.run
import nebula.test.dsl.settings
import nebula.test.dsl.sourceSet
import nebula.test.dsl.src
import nebula.test.dsl.subProject
import nebula.test.dsl.test
import nebula.test.dsl.testProject
import nebula.test.dsl.withGradle
import org.assertj.core.api.Assertions.assertThat
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.io.ObjectInputStream
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

internal class ArchrulesTaskDependenciesTest {
    @TempDir
    lateinit var projectDir: File

    @ParameterizedTest(name = "Gradle {0}")
    @ValueSource(strings = ["9.2.0", "9.7.1", "9.8.2"])
    fun `jar and its archrules check can run together when a transitive dependency resolves to this project`(gradleVersion: String) {
        val runner = fixture()

        val result = runner.run(
            ":consumer:jar",
            ":consumer:checkArchRulesMain",
            "--configuration-cache", "--configuration-cache-problems=fail", "--no-build-cache", "--max-workers=2"
        ) {
            withGradle(nebula.test.dsl.Gradle.ofVersion(gradleVersion))
        }

        assertThat(result.task(":consumer:jar")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        assertThat(result.task(":consumer:checkArchRulesMain")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        val classpathEntries = rulesClasspathEntries(result)
        assertThat(classpathEntries)
            .contains(projectDir.resolve("consumer/build/libs/consumer-1.0.jar").canonicalPath)
            .doesNotContain(
                projectDir.resolve("consumer/build/classes/java/main").canonicalPath,
                projectDir.resolve("consumer/build/resources/main").canonicalPath
            )
        assertJarResourceVisibleThroughClasspath(classpathEntries)
        assertExpectedRuleResult("main", "FailingCode")

        val secondResult = runner.run(
            ":consumer:jar",
            ":consumer:checkArchRulesMain",
            "--configuration-cache", "--configuration-cache-problems=fail", "--no-build-cache", "--max-workers=2"
        ) {
            withGradle(nebula.test.dsl.Gradle.ofVersion(gradleVersion))
        }
        assertThat(secondResult.task(":consumer:checkArchRulesMain")?.outcome).isEqualTo(TaskOutcome.UP_TO_DATE)
        assertThat(secondResult.output).contains("Reusing configuration cache")
    }

    @Test
    fun `archrules classpath does not include this project output without a self reference`() {
        val runner = fixture(includeSelfReference = false)

        val result = runner.run(
            ":consumer:checkArchRulesMain",
            "--no-build-cache", "--max-workers=2"
        ) {
            withGradle(nebula.test.dsl.Gradle.ofVersion("9.7.1"))
        }

        assertThat(result.task(":consumer:checkArchRulesMain")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        val classpathEntries = rulesClasspathEntries(result)
        assertThat(classpathEntries)
            .doesNotContain(
                projectDir.resolve("consumer/build/libs/consumer-1.0.jar").canonicalPath,
                projectDir.resolve("consumer/build/classes/java/main").canonicalPath,
                projectDir.resolve("consumer/build/resources/main").canonicalPath
            )
        assertExpectedRuleResult("main", "FailingCode")
        assertThat(result.task(":consumer:jar")).isNull()
    }

    @Test
    fun `test source set keeps its selected main artifact and outputs`() {
        val runner = fixture(includeTestSource = true)

        val result = runner.run(
            ":consumer:checkArchRulesTest",
            "--configuration-cache", "--configuration-cache-problems=fail", "--no-build-cache", "--max-workers=2"
        ) {
            withGradle(nebula.test.dsl.Gradle.ofVersion("9.7.1"))
        }

        assertThat(result.task(":consumer:jar")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        assertThat(result.task(":consumer:checkArchRulesTest")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        val classpathEntries = rulesClasspathEntries(result)
        assertThat(classpathEntries)
            .contains(projectDir.resolve("consumer/build/libs/consumer-1.0.jar").canonicalPath)
        assertJarResourceVisibleThroughClasspath(classpathEntries)
        assertExpectedRuleResult("test", "FailingTestCode")
    }

    private fun rulesClasspathEntries(result: org.gradle.testkit.runner.BuildResult): List<String> =
        result.output.lineSequence()
            .filter { it.startsWith("RULES_CLASSPATH_ENTRY=") }
            .map { it.substringAfter("=") }
            .toList()

    private fun assertExpectedRuleResult(sourceSetName: String, expectedUsage: String) {
        val report = projectDir.resolve("consumer/build/reports/archrules/$sourceSetName.data")
        assertThat(report).exists()
        val results = ObjectInputStream(report.inputStream()).use { input ->
            List(input.readInt()) { input.readObject() as RuleResult }
        }
        assertThat(results.map { it.rule.ruleName }).contains("deprecated")
        assertThat(results.filter { it.rule.ruleName == "deprecated" }.map { it.status })
            .contains(RuleResultStatus.FAIL)
        assertThat(results.filter { it.rule.ruleName == "deprecated" }.map { it.message })
            .anySatisfy { assertThat(it).contains(expectedUsage) }
    }

    private fun assertJarResourceVisibleThroughClasspath(classpathEntries: List<String>) {
        val consumerJar = projectDir.resolve("consumer/build/libs/consumer-1.0.jar").canonicalFile
        assertThat(classpathEntries).contains(consumerJar.canonicalPath)
        JarFile(consumerJar).use { jar ->
            val marker = jar.getEntry("self-artifact-marker.txt")
            assertThat(marker).isNotNull
            assertThat(jar.getInputStream(marker).bufferedReader().readText()).isEqualTo("self project artifact resource")
        }
    }

    private fun fixture(
        includeSelfReference: Boolean = true,
        includeTestSource: Boolean = false
    ): TestProjectRunner {
        val repository = projectDir.resolve("repository")
        val module = repository.resolve("com/example/fixture/bridge/1.0").apply { mkdirs() }
        JarOutputStream(module.resolve("bridge-1.0.jar").outputStream()).use { }
        module.resolve("bridge-1.0.pom").writeText("""
            <project xmlns="http://maven.apache.org/POM/4.0.0">
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.example.fixture</groupId>
                <artifactId>bridge</artifactId>
                <version>1.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example.fixture</groupId>
                        <artifactId>consumer</artifactId>
                        <version>1.0</version>
                    </dependency>
                </dependencies>
            </project>
        """.trimIndent())

        val runner = testProject(projectDir) {
            settings { name("self-referencing-classpath") }
            subProject("rules") {
                libraryWithRulesProject()
                src {
                    sourceSet("archRules") { exampleDeprecatedArchRule() }
                }
            }
            subProject("consumer") {
                plugins {
                    id("java-library")
                    id("com.netflix.nebula.archrules.runner")
                }
                repositories {
                    maven(repository.toURI().toString())
                    mavenCentral()
                }
                rawBuildScript("""
                    group = "com.example.fixture"
                    version = "1.0"
                    configurations.configureEach {
                        resolutionStrategy.preferProjectModules()
                    }
                    dependencies {
                        add("archRules", project(":rules"))
                        ${if (includeSelfReference) "add(\"archRules\", \"com.example.fixture:bridge:1.0\")" else ""}
                    }
                    tasks.matching { it.name.startsWith("checkArchRules") }.configureEach {
                        doFirst {
                            val task = this
                            val rulesClasspath = task.javaClass.getMethod("getRulesClasspath").invoke(task) as org.gradle.api.file.ConfigurableFileCollection
                            rulesClasspath.files.map { it.canonicalPath }.sorted().forEach {
                                println("RULES_CLASSPATH_ENTRY=${'$'}it")
                            }
                        }
                    }
                """.trimIndent())
                src {
                    main {
                        exampleLibraryClass()
                        exampleDeprecatedUsage()
                    }
                    if (includeTestSource) {
                        test {
                            exampleDeprecatedUsage("FailingTestCode")
                        }
                    }
                }
            }
        }
        projectDir.resolve("consumer/src/main/resources/self-artifact-marker.txt").apply {
            parentFile.mkdirs()
            writeText("self project artifact resource")
        }
        return runner
    }
}
