tasks.register("testAll") {
    group = "verification"
    description = "Runs tests across all included GGP Java repositories in one Gradle daemon."
    dependsOn(gradle.includedBuilds.map { it.task(":test") })
}

tasks.register("stageAll") {
    group = "build"
    description = "Stages thin JAR runtimes across all GGP Java service repositories."
    dependsOn(
        gradle.includedBuilds
            .filter { it.name != "ggp-appengine" }
            .map { it.task(":stageRuntime") }
    )
}

gradle.includedBuilds.forEach { included ->
    tasks.register("test-${included.name}") {
        group = "verification"
        description = "Runs tests for ${included.name}."
        dependsOn(included.task(":test"))
    }
    if (included.name == "ggp-appengine") {
        tasks.register("publishCommon") {
            group = "publishing"
            description = "Publishes ggp-cloud-common to mavenLocal."
            dependsOn(included.task(":publishToMavenLocal"))
        }
    } else {
        tasks.register("stage-${included.name}") {
            group = "build"
            description = "Stages thin runtime for ${included.name}."
            dependsOn(included.task(":stageRuntime"))
        }
    }
}
