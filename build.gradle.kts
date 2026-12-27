@file:Suppress("UnstableApiUsage")

import com.google.protobuf.gradle.id
import org.jlleitschuh.gradle.ktlint.reporter.ReporterType
import java.net.URI

// provide general GAV coordinates
group = "net.scrayos"
version = "7.0.1-SNAPSHOT"
description = "Agones Client SDK (Kotlin/Java)"

// raise vulnerable transitive dependencies of the plugins (dokka, kover) to their fixed versions
buildscript {
    dependencies {
        constraints {
            classpath(libs.jackson.core)
            classpath(libs.jackson.databind)
            classpath(libs.freemarker)
        }
    }
}

// hook the plugins for the builds
plugins {
    alias(libs.plugins.javaLibrary)
    alias(libs.plugins.kotlin)
    alias(libs.plugins.dokka)
    alias(libs.plugins.kover)
    alias(libs.plugins.protobuf)
    alias(libs.plugins.sonarqube)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.mavenPublish)
}

// configure the repositories for the dependencies
repositories {
    // google's mirror of maven central, as maven central rate-limits the shared ips of renovate
    maven("https://maven-central.storage-download.googleapis.com/maven2/")
    // official maven repository, for anything the mirror does not have yet
    mavenCentral()
}

// declare all dependencies (for compilation and runtime)
dependencies {
    // add protobuf as api for now for the models
    api(libs.protobuf.kotlin)

    // add gRPC dependencies that are necessary for compilation and execution
    implementation(libs.bundles.grpc)

    // add coroutines for our coroutine-based communication
    implementation(libs.kotlin.coroutines.core)

    // compile against the SLF4J API for logging
    compileOnly(libs.slf4j)

    // specify test dependencies
    testImplementation(libs.kotlin.test)
    testImplementation(libs.mockk)
    testImplementation(libs.bundles.kotest)
    testImplementation(libs.kotlin.coroutines.test)
    testImplementation(libs.bundles.testcontainers)
    testImplementation(libs.kotlinx.serialization.json)
    testImplementation(libs.bundles.log4j)
    testRuntimeOnly(libs.grpc.netty)

    // raise vulnerable transitive dependencies to their fixed versions
    constraints {
        // guava comes in through gRPC and is part of what consumers of the SDK resolve
        implementation(libs.guava)
    }
}

// kotest only needs the kafka client for kafka containers, and it is regularly vulnerable
configurations.testImplementation {
    exclude(group = "org.apache.kafka", module = "kafka-clients")
}

// raise vulnerable transitive dependencies of the build tooling, whose configurations the plugins create lazily
val toolingConstraints =
    mapOf(
        "ktlint" to listOf(libs.logback.core, libs.logback.classic),
        "kotlinBouncyCastleConfiguration" to listOf(libs.bouncycastle),
        "dokkaHtmlGeneratorRuntime" to listOf(libs.jackson.core, libs.jackson.databind),
    )
configurations.matching { it.name in toolingConstraints }.configureEach {
    toolingConstraints.getValue(name).forEach {
        dependencyConstraints.add(project.dependencies.constraints.create(it.get()))
    }
}

// configure the kotlin extension
kotlin {
    // set the toolchain version required to build this project
    // replaces sourceCompatibility and targetCompatibility as it also sets these implicitly
    // https://kotlinlang.org/docs/gradle-configure-project.html#gradle-java-toolchains-support
    jvmToolchain(25)
}

// enable dependency locking
dependencyLocking {
    lockAllConfigurations()
}

// configure the protobuf extension (protoc + grpc)
protobuf {
    // configure the protobuf compiler for the proto compilation
    protoc {
        // set the artifact for protoc (the compiler version to use)
        artifact = libs.protoc.core.get().toString()
    }

    // configure the plugins for the protobuf build process
    plugins {
        // add a new "grpc" plugin for the java stub generation
        id("grpc") {
            // set the artifact for protobuf code generation (stubs)
            artifact = libs.protoc.genJava.get().toString()
        }
        // add a new "grpckt" plugin for the kotlin stub generation
        id("grpckt") {
            artifact = libs.protoc.genKotlin.get().toString() + ":jdk8@jar"
        }
    }

    // configure the proto tasks (extraction, generation, etc.)
    generateProtoTasks {
        // only modify the main source set, we don't have any proto files in test
        all().configureEach {
            // apply the "java" and "kotlin" builtin tasks as we are compiling against java and kotlin
            builtins {
                // id("java") – is added implicitly by default
                id("kotlin")
            }

            // apply the "grpc" and "grpckt" plugins whose specs are defined above, without special options
            plugins {
                id("grpc")
                id("grpckt")
            }
        }
    }
}

// configure testing suites within Gradle check phase
testing {
    suites {
        val test by getting(JvmTestSuite::class) {
            useJUnitJupiter(libs.versions.junit)

            targets {
                all {
                    testTask.configure {
                        jvmArgs(
                            "--add-opens=java.base/java.util=ALL-UNNAMED",
                        )
                    }
                }
            }
        }
    }
}

// configure publishing for the sonatype portal
mavenPublishing {
    // add the central portal of Sonatype
    publishToMavenCentral(automaticRelease = true)

    // configure mandatory metadata for Maven Central
    pom {
        name.set("Agones Kotlin SDK")
        description.set("An Agones Client SDK for Kotlin/Java.")
        inceptionYear.set("2025")
        url.set("https://github.com/scrayosnet/agones-kotlin-sdk/")
        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/license/mit")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("scrayos")
                name.set("Joshua Dean Küpper")
                url.set("https://github.com/scrayos/")
            }
        }
        scm {
            url.set("https://github.com/scrayosnet/agones-kotlin-sdk/")
            connection.set("scm:git:git://github.com/scrayosnet/agones-kotlin-sdk.git")
            developerConnection.set("scm:git:ssh://git@github.com/scrayosnet/agones-kotlin-sdk.git")
        }
    }

    // sign all exported publications
    signAllPublications()
}

// configure the publishing in the maven repository
publishing {
    // define the repositories that shall be used for publishing
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/scrayosnet/agones-kotlin-sdk")
            credentials {
                username = System.getenv("GITHUB_ACTOR")
                password = System.getenv("GITHUB_TOKEN")
            }
        }
    }
}

// configure ktlint
ktlint {
    // explicitly use a recent ktlint version for latest checks
    version = libs.versions.ktlint

    // exclude any generated files
    filter {
        // exclude generated protobuf files
        exclude { element -> element.file.path.contains("/generated/") }
    }

    // configure the reporting to use checkstyle syntax
    reporters {
        reporter(ReporterType.PLAIN)
        reporter(ReporterType.CHECKSTYLE)
        reporter(ReporterType.SARIF)
    }
}

// configure dokka
dokka {
    dokkaSourceSets {
        configureEach {
            moduleName.set("Agones Client SDK")
            includes.from("packages.md")
            jdkVersion.set(25)
            samples.from("$projectDir/samples")

            sourceLink {
                localDirectory.set(projectDir.resolve("src"))
                remoteUrl.set(URI("https://github.com/scrayosnet/agones-kotlin-sdk/tree/main/src"))
                remoteLineSuffix.set("#L")
            }

            perPackageOption {
                matchingRegex.set("agones.dev.sdk.*")
                suppress = true
            }

            perPackageOption {
                matchingRegex.set("grpc.gateway.protoc_gen_openapiv2.*")
                suppress = true
            }
        }
    }
}

// configure sonarqube plugin
sonarqube {
    properties {
        property("sonar.projectKey", "scrayosnet_agones-kotlin-sdk")
        property("sonar.organization", "scrayosnet")
        property("sonar.projectName", "agones-kotlin-sdk")
        property("sonar.projectVersion", version)
        property("sonar.projectDescription", description!!)
        property("sonar.host.url", "https://sonarcloud.io")
        property(
            "sonar.kotlin.ktlint.reportPaths",
            "build/reports/ktlint/ktlintKotlinScriptCheck/ktlintKotlinScriptCheck.xml," +
                "build/reports/ktlint/ktlintMainSourceSetCheck/ktlintMainSourceSetCheck.xml," +
                "build/reports/ktlint/ktlintTestSourceSetCheck/ktlintTestSourceSetCheck.xml",
        )
        property("sonar.coverage.jacoco.xmlReportPaths", "build/reports/kover/report.xml")
    }
}

// configure tasks
tasks {

    jar {
        // exclude the proto files as we won't need them in downstream projects
        exclude("**/*.proto")

        // exclude the now empty folders (because the proto files were removed)
        includeEmptyDirs = false

        // remove duplicates from the final jar
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }

    javadoc {
        // exclude the generated protobuf files
        exclude("agones/dev/sdk/**")
        exclude("grpc/gateway/protoc_gen_openapiv2/**")
    }
}
