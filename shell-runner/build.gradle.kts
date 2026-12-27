plugins {
    application
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

application {
    mainClass = "dev.kualu.shellrunner.ShellRunner"
    applicationDefaultJvmArgs = listOf("-Xmx96m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1")
}

// Runs inside a user's sandbox container, never in the gateway: neither web nor cli may
// depend on this module (docs/compose/spec/react-agent-turn-loop.md S2.6).
dependencies {
    // Same versions and exclusions as llm-agentscope; only ShellCommandTool is used.
    implementation(platform("io.agentscope:agentscope-bom:2.0.5"))
    implementation("io.agentscope:agentscope-core") {
        exclude(group = "org.xerial", module = "sqlite-jdbc")
        exclude(group = "io.github.bonede", module = "tree-sitter")
        exclude(group = "io.github.bonede", module = "tree-sitter-bash")
        exclude(group = "org.apache.commons", module = "commons-compress")
        exclude(group = "com.squareup.okhttp3")
        exclude(group = "com.squareup.okio")
    }
    implementation("io.modelcontextprotocol.sdk:mcp:0.17.2")
    implementation("org.apache.tomcat.embed:tomcat-embed-core:11.0.27")
    implementation("org.slf4j:slf4j-api:2.0.17")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.17")

    // The gateway's own MCP client, so the test covers the pairing used in production.
    testImplementation(project(":llm-agentscope"))
    testImplementation(platform("org.junit:junit-bom:6.0.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
