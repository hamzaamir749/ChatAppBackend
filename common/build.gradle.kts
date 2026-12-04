plugins {
    id("java-library")
    id("chirp.kotlin-common")
}
group = "com.backend"
version = "0.0.1-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    api(libs.jackson.module.kotlin)
    api(libs.jackson.module.databind)
    implementation(libs.spring.boot.starter.amqp)
    implementation(libs.spring.boot.starter.security)



    implementation(libs.jwt.api)
    runtimeOnly(libs.jwt.impl)
    runtimeOnly(libs.jwt.jackson)


    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}