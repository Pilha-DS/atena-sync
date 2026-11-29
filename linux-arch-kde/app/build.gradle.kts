/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose)
    alias(libs.plugins.kotlin.serialization)
}

group = "com.openappslabs.sync"
version = "0.1.0"

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(kotlin("test"))
}

compose.desktop {
    application {
        mainClass = "com.openappslabs.sync.ui.MainKt"

        jvmArgs += listOf(
            "-Dfile.encoding=UTF-8",
            "-Dapple.awt.application.appearance=system"
        )

        nativeDistributions {
            targetFormats(TargetFormat.AppImage)
            packageName = "atena-sync-ui"
            packageVersion = "0.1.0"
            description = "Atena Sync desktop console"
            vendor = "Open Apps Labs"
            modules(
                "java.net.http",
                "jdk.crypto.ec",
                "java.naming",
                "java.management"
            )
            linux {
                menuGroup = "Network;"
                appCategory = "Network"
                iconFile.set(project.file("src/main/resources/icons/atena-sync.png"))
                shortcut = true
            }
        }
    }
}
