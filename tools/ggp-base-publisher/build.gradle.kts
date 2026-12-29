buildscript {
    val arToken: String? = providers.gradleProperty("artifactRegistryToken")
        .orElse(providers.environmentVariable("ARTIFACT_REGISTRY_TOKEN"))
        .orNull
        ?.takeIf { it.isNotBlank() }

    repositories {
        if (arToken != null) {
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
    dependencies {
        classpath("com.gradleup.shadow:shadow-gradle-plugin:8.3.5")
    }
}

plugins {
    `java-library`
    `maven-publish`
}

apply(plugin = "com.gradleup.shadow")

group = "org.ggp"
version = "1.0.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    withSourcesJar()
}

val ggpBaseSrcDir = file(
    providers.gradleProperty("ggpBaseSrcDir")
        .orElse(providers.environmentVariable("GGP_BASE_SRC_DIR"))
        .orElse("../ggp-base-src")
)

val arToken: String? = providers.gradleProperty("artifactRegistryToken")
    .orElse(providers.environmentVariable("ARTIFACT_REGISTRY_TOKEN"))
    .orNull
    ?.takeIf { it.isNotBlank() }

repositories {
    if (arToken != null) {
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

dependencies {
    // Unmodified ggp-base GdlPool requires Guava 14.0.1 MapMaker.softValues().
    // We shade & relocate it into org.ggp.base.shaded.guava so consumers can
    // use modern Guava 33.x from Google Cloud libraries-bom with zero conflict.
    implementation("com.google.guava:guava:14.0.1")
}

sourceSets {
    main {
        java {
            setSrcDirs(listOf(ggpBaseSrcDir.resolve("src/main/java")))
            include(
                "external/**",
                "org/ggp/base/util/**",
                "org/ggp/base/server/**",
                "org/ggp/base/player/**",
                "org/ggp/base/apps/player/config/**",
                "org/ggp/base/apps/player/detail/**"
            )
            // Exclude desktop UI, scripting runtimes, reflection scanner, and standalone CLI validator tools
            exclude(
                "org/ggp/base/util/ui/GameStateRenderer.java",
                "org/ggp/base/util/ui/SVGReplacedElementFactory.java",
                "org/ggp/base/util/ui/ChainingReplacedElementFactory.java",
                "org/ggp/base/util/ui/GameSelector.java",
                "org/ggp/base/util/ui/PlayerSelector.java",
                "org/ggp/base/util/ui/PublishButton.java",
                "org/ggp/base/util/ui/ConsolePanel.java",
                "org/ggp/base/util/ui/CloseableTabs.java",
                "org/ggp/base/util/reflection/**",
                "org/ggp/base/util/gdl/transforms/standalone/StandaloneDeORer.java",
                "org/ggp/base/util/gdl/transforms/standalone/StandaloneVariableConstrainer.java",
                "org/ggp/base/player/proxy/ProxyGamePlayerClient.java",
                "org/ggp/base/player/gamer/clojure/**",
                "org/ggp/base/player/gamer/python/**"
            )
        }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    // Compile legacy Java 7/8 sources (e.g., JZebraTable Vector constructor signature)
    // using the JDK 21 toolchain without modifying ggp-base source code.
    options.release.set(8)
}

val shadowJar = tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
    archiveClassifier.set("")
    relocate("com.google.common", "org.ggp.base.shaded.guava")
    mergeServiceFiles()
}

tasks.named("build") {
    dependsOn(shadowJar)
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            artifact(shadowJar)
            artifact(tasks.named("sourcesJar"))
            groupId = "org.ggp"
            artifactId = "ggp-base"
            version = project.version.toString()
            pom {
                name.set("GGP Base (Core, shaded Guava 14)")
                description.set("Unmodified headless core of ggp-org/ggp-base with relocated Guava 14.0.1 for GGP.org cloud services")
                url.set("https://github.com/ggp-org/ggp-base")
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
