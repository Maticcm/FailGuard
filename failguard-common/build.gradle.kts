plugins {
    java
}

dependencies {
    compileOnly("net.kyori:adventure-api:5.2.0")
    testImplementation("net.kyori:adventure-api:5.2.0")
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
