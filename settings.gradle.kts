rootProject.name = "FailGuard"
include("failguard-common", "failguard-paper", "failguard-velocity", "failguard-testing", "failguard-storage", "failguard-database")

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/") {
            content {
                includeGroup("io.papermc.paper")
                includeGroup("com.velocitypowered")
                includeGroup("net.md-5")
                includeGroup("com.mojang")
            }
        }
    }
}
