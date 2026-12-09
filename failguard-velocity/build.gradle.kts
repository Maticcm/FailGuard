plugins {
    java
}

dependencies {
    compileOnly("com.velocitypowered:velocity-api:4.3.1")
    annotationProcessor("com.velocitypowered:velocity-api:4.3.1")
}

tasks.jar {
    archiveBaseName.set("FailGuard-Velocity")
}

tasks.compileJava {
    options.release.set(25)
}
