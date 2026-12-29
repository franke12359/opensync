import java.util.Properties
import org.gradle.api.tasks.Copy

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// version.properties is the sole source for the app version; do not supply separate CI overrides.
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val appVersionCode = versionProps.getProperty("versionCode")?.trim()?.toInt()
    ?: error("versionCode must be defined in version.properties")
val appVersionName = versionProps.getProperty("versionName")?.trim()
    ?: error("versionName must be defined in version.properties")

val generatedReadmeAssets = layout.buildDirectory.dir("generated/readmeAssets").get().asFile
val copyReadmeAsset = tasks.register<Copy>("copyReadmeAsset") {
    from(rootProject.files(
        "README.md", "README.en.md", "README.da.md",
        "ARCHITECTURE.md", "SYNC.md", "security.md", "agents.md", "RELEASING.md"
    ))
    into(generatedReadmeAssets)
}

// Optional release signing. Create keystore.properties (git-ignored) to sign releases with
// your own key; otherwise releases fall back to the debug key (fine for personal use).
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.opensync.foldersync"
    compileSdk = 35
    sourceSets.getByName("main").assets.srcDir(generatedReadmeAssets)

    defaultConfig {
        applicationId = "com.opensync.foldersync"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        vectorDrawables { useSupportLibrary = true }
    }

    signingConfigs {
        if (keystoreProps.getProperty("storeFile") != null) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Use your release key if configured, else the (stable, per-machine) debug key so
            // self-update / manual reinstall can still replace the running app.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/DEPENDENCIES"
            excludes += "/META-INF/INDEX.LIST"
            excludes += "/META-INF/{LICENSE,LICENSE.txt,LICENSE.md,NOTICE,NOTICE.txt,NOTICE.md}"
            // BouncyCastle / JSch are signed OSGi bundles: drop signatures and the duplicate
            // versioned OSGi manifests they both carry.
            excludes += "META-INF/*.SF"
            excludes += "META-INF/*.DSA"
            excludes += "META-INF/*.RSA"
            excludes += "META-INF/versions/**/OSGI-INF/MANIFEST.MF"
        }
    }
}

tasks.named("preBuild").configure {
    dependsOn(copyReadmeAsset)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.8.3")

    // Persistence
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    // Background scheduling
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // SMTP email for completed backup reports (TLS-only configuration in the app).
    implementation("com.sun.mail:android-mail:1.6.8")
    implementation("com.sun.mail:android-activation:1.6.8")

    // Image loading (thumbnails + gallery)
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-video:2.7.0")

    // In-app video playback
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    // Video editor: live effect preview (effect) and re-encoding the edit to MP4 (transformer).
    // Must stay on the same version as the other media3 modules.
    implementation("androidx.media3:media3-effect:1.4.1")
    implementation("androidx.media3:media3-transformer:1.4.1")

    // PDF editing (page ops, annotations, forms) — Apache PDFBox, Android port.
    // Exclude its bundled (older) BouncyCastle; reuse our bcprov-jdk18on to avoid duplicate classes.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0") {
        exclude(group = "org.bouncycastle")
    }

    // Remote storage protocols
    implementation("commons-net:commons-net:3.11.1")        // FTP / FTPS
    implementation("com.github.mwiede:jsch:0.2.20")          // SFTP (maintained JSch fork)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")     // WebDAV over HTTP(S)
    implementation("com.hierynomus:smbj:0.13.0")             // SMB2 / SMB3 (Windows shares / domain)
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1") // crypto backend for SMB3
    implementation("com.rapid7.client:dcerpc:0.12.13") {     // SRVSVC RPC: enumerate a server's shares
        exclude(group = "com.hierynomus", module = "smbj")   // keep our smbj 0.13.0
        exclude(group = "org.slf4j", module = "slf4j-simple")
    }

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // JVM unit tests for the pure parts (the note document model).
    testImplementation("junit:junit:4.13.2")
    // android.jar's org.json is all stubs in unit tests; the settings-backup test needs the real thing.
    testImplementation("org.json:json:20240303")
}
