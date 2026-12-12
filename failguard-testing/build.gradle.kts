plugins {
    java
}

val nativeVelocityJar = providers.gradleProperty("nativeVelocityJar")
if (nativeVelocityJar.isPresent) {
    val runtime = file(nativeVelocityJar.get())
    require(runtime.isFile) { "Pass the pinned stock Velocity JAR as nativeVelocityJar" }
    val proxyProbe = sourceSets.create("proxyProbe")
    dependencies {
        add(proxyProbe.compileOnlyConfigurationName, files(runtime))
        add(proxyProbe.annotationProcessorConfigurationName, "com.velocitypowered:velocity-api:4.3.1")
        add(proxyProbe.compileOnlyConfigurationName, project(":failguard-velocity"))
        add(proxyProbe.compileOnlyConfigurationName, project(":failguard-database"))
        add(proxyProbe.compileOnlyConfigurationName, project(":failguard-storage"))
        add(proxyProbe.implementationConfigurationName, "org.mariadb.jdbc:mariadb-java-client:3.5.7")
    }
    tasks.register<Jar>("proxyProbeJar") {
        archiveBaseName.set("FailGuard-ProxyProbe")
        from(proxyProbe.output)
        val deps = configurations.named(proxyProbe.runtimeClasspathConfigurationName)
        dependsOn(deps)
        from({ deps.get().map(::zipTree) }) {
            exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA", "META-INF/INDEX.LIST", "**/module-info.class")
        }
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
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
    dependencies {
        add(nativeProbe.compileOnlyConfigurationName, project(":failguard-paper"))
        add(nativeProbe.compileOnlyConfigurationName, project(":failguard-database"))
        add(nativeProbe.compileOnlyConfigurationName, project(":failguard-storage"))
        add(nativeProbe.implementationConfigurationName, "org.mariadb.jdbc:mariadb-java-client:3.5.7")
    }
    tasks.register<Jar>("nativeProbeJar") {
        archiveBaseName.set("FailGuard-NativeTransferProbe")
        manifest.attributes("paperweight-mappings-namespace" to "mojang")
        from(sourceSets.main.map { it.output.classesDirs }) {
            include("com/maticcm/failguard/testing/SerialTransferOracle*.class")
        }
        from(nativeProbe.output)
        filesMatching("plugin.yml") {
            duplicatesStrategy = DuplicatesStrategy.FAIL
        }
        val deps = configurations.named(nativeProbe.runtimeClasspathConfigurationName)
        dependsOn(deps)
        from({ deps.get().map(::zipTree) }) {
            exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA", "META-INF/INDEX.LIST", "**/module-info.class")
        }
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
}
