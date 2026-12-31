plugins {
    `java-library`
    `maven-publish`
}

group = "org.ggp"
version = "2.1.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    withSourcesJar()
}

val arToken: String? = providers.gradleProperty("artifactRegistryToken")
    .orElse(providers.environmentVariable("ARTIFACT_REGISTRY_TOKEN"))
    .orNull
    ?.takeIf { it.isNotBlank() }

repositories {
    mavenLocal {
        content {
            includeGroup("org.ggp")
        }
    }
    val localArMirror = file("${System.getProperty("user.home")}/.cache/ggp/ar-m2-mirror")
    if (localArMirror.isDirectory) {
        maven {
            name = "localArMirror"
            url = localArMirror.toURI()
        }
    }
    if (arToken != null) {
        maven {
            name = "arGgpMaven"
            url = uri("https://us-central1-maven.pkg.dev/ggp-database/ggp-maven")
            credentials {
                username = "oauth2accesstoken"
                password = arToken
            }
        }
        maven {
            name = "arMavenCentralCache"
            url = uri("https://us-central1-maven.pkg.dev/ggp-database/maven-central-cache")
            credentials {
                username = "oauth2accesstoken"
                password = arToken
            }
        }
    }
    mavenCentral()
}

configurations.configureEach {
    exclude(group = "io.grpc", module = "grpc-xds")
    exclude(group = "io.grpc", module = "grpc-netty-shaded")
    exclude(group = "io.grpc", module = "grpc-services")
    exclude(group = "io.grpc", module = "grpc-alts")
    exclude(group = "io.grpc", module = "grpc-googleapis")
    exclude(group = "org.conscrypt", module = "conscrypt-openjdk-uber")
    exclude(group = "com.google.cloud", module = "google-cloud-firestore")
    exclude(group = "com.google.cloud", module = "google-cloud-monitoring")
}

dependencies {
    api(platform("com.google.cloud:libraries-bom:26.97.0"))
    api("com.google.cloud:google-cloud-datastore")
    compileOnly("com.google.firebase:firebase-admin:9.12.0")
    api("com.google.api-client:google-api-client:2.9.4")
    api("org.ggp:ggp-base:1.0.0")
    api("com.fasterxml.jackson.core:jackson-databind:2.19.4")
    api("org.slf4j:slf4j-api:2.0.20")

    testImplementation("com.google.firebase:firebase-admin:9.12.0")
    testRuntimeOnly("ch.qos.logback:logback-classic:1.5.38")
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(21)
    options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Xlint:unchecked"))
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            groupId = "org.ggp"
            artifactId = "ggp-cloud-common"
            version = project.version.toString()
            pom {
                name.set("GGP Cloud Common")
                description.set("Shared Java 21 utilities for modernized GGP.org Google Cloud services")
                url.set("https://github.com/ggp-org/ggp-appengine")
            }
        }
    }
    val arUrl = providers.gradleProperty("artifactRegistryUrl")
        .orNull
        ?.takeIf { it.isNotBlank() }
        ?: if (arToken != null) "https://us-central1-maven.pkg.dev/ggp-database/ggp-maven" else null
    if (arUrl != null && arToken != null) {
        repositories {
            maven {
                name = "artifactRegistry"
                url = uri(arUrl)
                credentials {
                    username = "oauth2accesstoken"
                    password = arToken
                }
            }
        }
    }
}
