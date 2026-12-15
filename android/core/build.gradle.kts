import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    `java-test-fixtures`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    val gson = "com.google.code.gson:gson:2.15.0"
    implementation(gson)
    testFixturesImplementation(gson)
    testImplementation(kotlin("test-junit"))
}

tasks.withType<Test>().configureEach {
    systemProperty("komado.fixtures", rootProject.file("../protocol/fixtures").absolutePath)
}
