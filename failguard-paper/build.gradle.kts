plugins {
    java
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.273-stable")
}

tasks.jar {
    archiveBaseName.set("FailGuard-Paper")
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("plugin.yml") {
        expand("version" to project.version)
    }
}
