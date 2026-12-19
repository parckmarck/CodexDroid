plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.evanescia.agydroid.core.agent"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        targetSdk = 35
        abortOnError = true
    }
}

dependencies {
    api(project(":core:runtime-base"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.okio)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
}
