plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.example.indigoflash"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.example.indigoflash"
        minSdk = 24
        targetSdk = 36
        versionCode = 19
        versionName = "2.5"
        vectorDrawables.useSupportLibrary = true
    }
    androidResources.localeFilters += listOf("en", "ru")
    packaging.resources.excludes += "DebugProbesKt.bin"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions { jvmTarget = "1.8" }
    testOptions { unitTests.isIncludeAndroidResources = true }
    bundle { language { enableSplit = false } }
    signingConfigs.configureEach {
        enableV1Signing = false
        enableV2Signing = true
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
}
dependencies {
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity:1.10.1")
    implementation("com.google.android.material:material:1.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
