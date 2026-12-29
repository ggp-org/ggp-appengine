rootProject.name = "ggp-workspace"

val ggpRoot = settingsDir.toPath().resolve("../../..").normalize()

val appengineDir = ggpRoot.resolve("ggp-appengine").toFile()
if (appengineDir.isDirectory) {
    includeBuild(appengineDir) {
        dependencySubstitution {
            substitute(module("org.ggp:ggp-cloud-common")).using(project(":"))
        }
    }
}

listOf(
    "ggp-database",
    "ggp-repository",
    "ggp-spectator",
    "ggp-tiltyard",
    "ggp-webplayer"
).forEach { repo ->
    val dir = ggpRoot.resolve(repo).toFile()
    if (dir.isDirectory) {
        includeBuild(dir)
    }
}
