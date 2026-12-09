plugins {
    java
}

dependencies {
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}


tasks.register<JavaExec>("journalBenchmark") {
    group = "verification"
    description = "Measure local journal and codec latencies on a fresh output file."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.maticcm.failguard.storage.JournalBenchmark")
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    val target = providers.gradleProperty("benchmarkJournal").orElse(
        layout.buildDirectory.file("benchmark/journal.wal").map { it.asFile.absolutePath }
    )
    args(target.get())
    doFirst {
        file(target.get()).absoluteFile.parentFile.mkdirs()
    }
}
