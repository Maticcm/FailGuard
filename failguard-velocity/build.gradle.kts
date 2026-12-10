plugins {
    java
}

dependencies {
    implementation(project(":failguard-common"))
    compileOnly("com.velocitypowered:velocity-api:4.3.1")
    annotationProcessor("com.velocitypowered:velocity-api:4.3.1")
}

tasks.jar {
    archiveBaseName.set("FailGuard-Velocity")
    dependsOn(configurations.runtimeClasspath)
    from(configurations.runtimeClasspath.map { files -> files.map(::zipTree) }) {
        exclude("META-INF/MANIFEST.MF")
    }
}

tasks.compileJava {
    options.release.set(25)
}
