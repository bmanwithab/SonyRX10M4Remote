plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.howardtechworks.rx10"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.howardtechworks.rx10"
        minSdk = 34
        targetSdk = 36
        versionCode = 5
        versionName = "0.2.3"
    }
    buildTypes {
        create("field") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".field"
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    testImplementation("junit:junit:4.13.2")
}
