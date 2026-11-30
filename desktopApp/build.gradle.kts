import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(libs.compose.material3.expressive) // M3 Expressive (replaces compose.material3; see libs.versions.toml)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.kotlinx.serialization.json)
    // Auto-start (HKCU\…\Run) through the registry API; its jna is also used by WindowsShare.kt
    implementation(libs.jna.platform)

    // QR scanning (webcam): grab frames with OpenCV (bundled natives), decode with ZXing
    implementation(libs.opencv)
    implementation(libs.zxing.core)
}

// Name and version come from gradle.properties
val appName = providers.gradleProperty("farsend.appName").get()
val appVersion = providers.gradleProperty("farsend.version").get()

compose.desktop {
    application {
        mainClass = "com.example.farsend.desktop.MainKt"

        nativeDistributions {
            // Delivery format: app image with bundled JRE (a full folder).
            //   ./gradlew :desktopApp:createDistributable
            // → desktopApp/build/compose/binaries/main/app/FarSend/
            targetFormats(TargetFormat.AppImage)
            packageName = appName
            packageVersion = appVersion
            description = "$appName - send files and text between devices with iroh"
            vendor = appName

            // Needed for native loading by JNA (iroh bindings) and OpenCV
            modules("jdk.unsupported")

            windows {
                iconFile.set(project.file("icons/app.ico"))
            }
        }
    }
}
