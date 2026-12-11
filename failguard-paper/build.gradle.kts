plugins {
    java
}

dependencies {
    implementation(project(":failguard-common"))
    implementation(project(":failguard-database"))
    implementation(project(":failguard-storage"))
    compileOnly("io.papermc.paper:paper-api:26.3.build.273-stable")
    compileOnly("io.netty:netty-transport:4.2.16.Final")
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.jar {
    archiveBaseName.set("FailGuard-Paper")
    manifest.attributes("Multi-Release" to "true")
    dependsOn(configurations.runtimeClasspath)
    from(configurations.runtimeClasspath.map { files -> files.map(::zipTree) }) {
        exclude("META-INF/MANIFEST.MF", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA",
            "**/module-info.class")
    }
}

val pluginVersion = version.toString()

tasks.processResources {
    inputs.property("version", pluginVersion)
    filesMatching("plugin.yml") {
        expand("version" to pluginVersion)
    }
}
