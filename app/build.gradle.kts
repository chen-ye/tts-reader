plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.chenye.ttsreader"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "io.github.chenye.ttsreader"
        minSdk = 30
        targetSdk = 37
        val configuredVersionCode = providers.gradleProperty("versionCode")
            .orElse(providers.environmentVariable("OPENCHAMBER_VERSION_CODE"))
            .orNull
            ?.trim()
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?: 1
        val configuredVersionName = providers.gradleProperty("versionName")
            .orElse(providers.environmentVariable("OPENCHAMBER_VERSION_NAME"))
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "0.1.0"
        versionCode = configuredVersionCode
        versionName = configuredVersionName

        testInstrumentationRunner = "io.github.chenye.ttsreader.TestReaderRunner"
    }

    val releaseKeystorePath = providers.gradleProperty("keystorePath")
        .orElse(providers.environmentVariable("OPENCHAMBER_KEYSTORE_PATH"))
        .orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
    val releaseKeystorePassword = providers.gradleProperty("keystorePassword")
        .orElse(providers.environmentVariable("OPENCHAMBER_KEYSTORE_PASSWORD"))
        .orNull
    val releaseKeyAlias = providers.gradleProperty("keyAlias")
        .orElse(providers.environmentVariable("OPENCHAMBER_KEY_ALIAS"))
        .orNull
    val releaseKeyPassword = providers.gradleProperty("keyPassword")
        .orElse(providers.environmentVariable("OPENCHAMBER_KEY_PASSWORD"))
        .orNull
    val hasReleaseSigning = releaseKeystorePath != null &&
        file(releaseKeystorePath).isFile &&
        !releaseKeystorePassword.isNullOrEmpty() &&
        !releaseKeyAlias.isNullOrEmpty() &&
        !releaseKeyPassword.isNullOrEmpty()

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        animationsDisabled = true
        unitTests {
            isIncludeAndroidResources = true
            all {
                if (JavaVersion.current().isCompatibleWith(JavaVersion.VERSION_24)) {
                    it.jvmArgs("--enable-native-access=ALL-UNNAMED")
                }
            }
        }
    }

    lint {
        warningsAsErrors = true
        abortOnError = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.activity:activity-compose:1.13.0")

    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("net.dankito.readability4j:readability4j:1.0.8")
    implementation("org.jsoup:jsoup:1.24.1")

    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:genai-prompt:1.0.0-beta5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")

    androidTestImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
