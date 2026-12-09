plugins {
    java
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.273-stable")
}

tasks.jar {
    archiveBaseName.set("FailGuard-Paper")
}

val pluginVersion = version.toString()

tasks.processResources {
    inputs.property("version", pluginVersion)
    filesMatching("plugin.yml") {
        expand("version" to pluginVersion)
    }
}
