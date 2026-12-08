import java.util.Base64
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun readSecretOrEnv(key: String, default: String = ""): String {
    val prop = localProps.getProperty(key)?.trim().orEmpty()
    if (prop.isNotEmpty()) return prop
    return System.getenv(key)?.trim().orEmpty().ifEmpty { default }
}

val azureClientId = readSecretOrEnv("AZURE_CLIENT_ID", "eeb2e464-9a54-44c2-a12a-bd300c420dc8")
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

android {
    namespace = "com.driftmode"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.driftmode"
        minSdk = 31
        targetSdk = 36
        versionCode = 1 + (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0)
        versionName = "1.0.0"

        buildConfigField("String", "AZURE_CLIENT_ID", "\"$azureClientId\"")
        buildConfigField("String", "AZURE_REDIRECT_URI", "\"ms-xal-public-beta-000000004c20a908://auth\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20", "-O3", "-fno-exceptions", "-fno-rtti")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        getByName("debug") {
            val sharedKeystore = rootProject.file("debug.keystore")
            val base64Keystore = rootProject.file("debug.keystore.base64")
            val resolvedKeystore = when {
                sharedKeystore.exists() -> sharedKeystore
                base64Keystore.exists() -> {
                    val out = layout.buildDirectory.file("signing/debug.keystore").get().asFile
                    out.parentFile.mkdirs()
                    val decoded = Base64.getMimeDecoder().decode(base64Keystore.readText())
                    if (!out.exists() || !out.readBytes().contentEquals(decoded)) {
                        out.writeBytes(decoded)
                    }
                    out
                }
                else -> null
            }
            if (resolvedKeystore != null) {
                storeFile = resolvedKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
            buildConfigField("boolean", "TRACE", "true")
        }
        release {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            buildConfigField("boolean", "TRACE", "false")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.testLogging {
                events("failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                showStackTraces = true
                showStandardStreams = true
            }
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    implementation("androidx.appcompat:appcompat:1.7.0")

    val composeBom = platform("androidx.compose:compose-bom:2025.05.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.browser:browser:1.8.0")
    implementation("io.getstream:stream-webrtc-android:1.3.10")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
