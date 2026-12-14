import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.openappslabs.sync"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.openappslabs.atena.sync"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
    }

    signingConfigs {
        create("release") {
            val localPropertiesFile = rootProject.file("local.properties")
            if (localPropertiesFile.exists()) {
                val properties = Properties()
                properties.load(FileInputStream(localPropertiesFile))
                val keyPath = properties.getProperty("storeFile")
                if (!keyPath.isNullOrBlank()) {
                    storeFile = file(keyPath)
                    storePassword = properties.getProperty("KEYSTORE_PASSWORD")
                        ?: properties.getProperty("JOTTER_KEYSTORE_PASSWORD")
                    keyAlias = properties.getProperty("KEY_ALIAS")
                        ?: properties.getProperty("JOTTER_KEY_ALIAS")
                    keyPassword = properties.getProperty("KEY_PASSWORD")
                        ?: properties.getProperty("JOTTER_KEY_PASSWORD")
                }
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (rootProject.file("local.properties").exists()) {
                val properties = Properties()
                properties.load(FileInputStream(rootProject.file("local.properties")))
                if (!properties.getProperty("storeFile").isNullOrBlank()) {
                    signingConfig = signingConfigs.getByName("release")
                }
            }
        }
    }

    sourceSets {
        getByName("main") {
            // Linux and Android compile the same universal core from shared/.
            java.srcDirs("src/main/java", "../../shared/src/main/kotlin")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources.excludes += setOf("META-INF/INDEX.LIST", "META-INF/*.kotlin_module")
    }
}

dependencies {
    // Shared protocol, store contracts, replication and peer routes.
    implementation("com.openappslabs.atena:atena-sdk-core:0.2.0")
    implementation("com.openappslabs.atena:atena-sdk-android:0.2.0")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    implementation("io.ktor:ktor-server-core:3.0.3")
    implementation("io.ktor:ktor-server-cio:3.0.3")
    implementation("io.ktor:ktor-server-content-negotiation:3.0.3")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.0.3")
    implementation("io.ktor:ktor-server-status-pages:3.0.3")
    implementation("io.ktor:ktor-server-call-logging:3.0.3")
    implementation("io.ktor:ktor-client-core:3.0.3")
    implementation("io.ktor:ktor-client-cio:3.0.3")
    implementation("io.ktor:ktor-client-content-negotiation:3.0.3")

    // Native android.database.sqlite — no SQLDroid
    implementation("org.slf4j:slf4j-android:1.7.36")
}
