plugins {
    java
}

dependencies {
    implementation(project(":failguard-storage"))
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.mariadb.jdbc:mariadb-java-client:3.5.11")
}

tasks.test {
    useJUnitPlatform { excludeTags("mariadb") }
}

tasks.register<Test>("mariadbTest") {
    group = "verification"
    description = "Run fenced ownership tests against an isolated MariaDB schema."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("mariadb") }
    outputs.upToDateWhen { false }
}
