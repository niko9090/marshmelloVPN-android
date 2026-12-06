plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

/** Versione «x.y.z» da gradle.properties; versionCode = major*10000 + minor*100 + patch. */
val versioneApp: String = (findProperty("versioneApp") as String?)?.trim() ?: "1.0.0"
val codiceVersione: Int = versioneApp.split('.').map { it.toInt() }.let { (major, minor, patch) ->
    major * 10000 + minor * 100 + patch
}

android {
    /*
     * Firma: la chiave e la sua password stanno fuori dal repository, nella cartella dell'utente
     * (%USERPROFILE%\.marshmellovpn-android.jks e %USERPROFILE%\.marshmellovpn-android.pass, che contiene solo la
     * password). Senza i due file la compilazione non si ferma: esce un APK di release non firmato.
     */
    val chiave = File(System.getProperty("user.home"), ".marshmellovpn-android.jks")
    val filePassword = File(System.getProperty("user.home"), ".marshmellovpn-android.pass")
    val passwordChiave = if (filePassword.exists()) filePassword.readText().trim() else null

    signingConfigs {
        if (chiave.exists() && passwordChiave != null) {
            create("propria") {
                storeFile = chiave
                storePassword = passwordChiave
                keyAlias = "marshmellovpn"
                keyPassword = passwordChiave
            }
        }
    }

    namespace = "io.github.niko9090.marshmellovpn"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.niko9090.marshmellovpn"
        minSdk = 26
        targetSdk = 35
        versionCode = codiceVersione
        versionName = versioneApp
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("propria")
            // Niente R8: il tunnel WireGuard usa JNI e la riflessione; un APK più grande ma sicuro.
            isMinifyEnabled = false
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
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/versions/9/previous-compilation-data.bin")
        }
        jniLibs {
            // libwg-go.so si estrae sul telefono: GoBackend la carica con System.loadLibrary.
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.wireguard.android:tunnel:1.0.20230706")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
