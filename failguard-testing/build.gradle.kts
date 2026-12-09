plugins {
    java
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.273-stable")
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    dependsOn(":failguard-paper:jar", ":failguard-velocity:jar")
    val paperJar = project(":failguard-paper").tasks.named<Jar>("jar").flatMap { it.archiveFile }
    val velocityJar = project(":failguard-velocity").tasks.named<Jar>("jar").flatMap { it.archiveFile }
    inputs.files(paperJar, velocityJar)
    systemProperty("failguard.paperJar", paperJar.get().asFile)
    systemProperty("failguard.velocityJar", velocityJar.get().asFile)
}
