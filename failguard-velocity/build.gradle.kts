plugins {
    java
}

dependencies {
    implementation(project(":failguard-common"))
    implementation(project(":failguard-database"))
    implementation(project(":failguard-storage"))
    compileOnly("com.velocitypowered:velocity-api:4.3.1")
    compileOnly("io.netty:netty-transport:4.2.19.Final")
    annotationProcessor("com.velocitypowered:velocity-api:4.3.1")
}

tasks.jar {
    archiveBaseName.set("FailGuard-Velocity")
    manifest.attributes("Multi-Release" to "true")
    dependsOn(configurations.runtimeClasspath)
    from(configurations.runtimeClasspath.map { files -> files.map(::zipTree) }) {
        exclude("META-INF/MANIFEST.MF", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA",
            "**/module-info.class")
    }
}

tasks.compileJava {
    options.release.set(25)
}
