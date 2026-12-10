plugins {
    java
}

dependencies {
    implementation(project(":failguard-common"))
    compileOnly("io.papermc.paper:paper-api:26.3.build.273-stable")
}

tasks.jar {
    archiveBaseName.set("FailGuard-Paper")
    dependsOn(configurations.runtimeClasspath)
    from(configurations.runtimeClasspath.map { files -> files.map(::zipTree) }) {
        exclude("META-INF/MANIFEST.MF")
    }
}

val pluginVersion = version.toString()

tasks.processResources {
    inputs.property("version", pluginVersion)
    filesMatching("plugin.yml") {
        expand("version" to pluginVersion)
    }
}
