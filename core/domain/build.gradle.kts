plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) }
}

dependencies {
    // Annotations only; each host runs its own Room compiler over these declarations.
    api(libs.room.common)
    api(libs.gson)
    api(libs.okhttp.core)
    api(libs.coroutines.core)
    api(libs.javax.inject)
    testImplementation(libs.junit4)
}
