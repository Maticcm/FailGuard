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


val nativePaperHome = providers.gradleProperty("nativePaperHome")
if (nativePaperHome.isPresent) {
    val home = file(nativePaperHome.get())
    val nativeProbe = sourceSets.create("nativeProbe")
    val runtime = home.resolve("versions/26.3/paper-26.3.jar")
    require(runtime.isFile) { "Run the stock Paper smoke fixture first and pass its directory as nativePaperHome" }
    dependencies {
        add(nativeProbe.compileOnlyConfigurationName, files(runtime))
        add(nativeProbe.compileOnlyConfigurationName, fileTree(home.resolve("libraries")) { include("**/*.jar") })
    }
    tasks.register<Jar>("nativeProbeJar") {
        archiveBaseName.set("FailGuard-NativeTransferProbe")
        manifest.attributes("paperweight-mappings-namespace" to "mojang")
        from(nativeProbe.output)
    }
}
