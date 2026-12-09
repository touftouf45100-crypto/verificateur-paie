plugins {
    id("com.android.application")
}

android {
    namespace = "fr.verificateur.paie"
    compileSdk = 35

    defaultConfig {
        applicationId = "fr.verificateur.paie"
        minSdk = 24
        targetSdk = 35
        versionCode = 2
        versionName = "2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signé avec la clé de débogage : installable directement, pas pour le Play Store
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    // Un APK par architecture : le téléphone n'embarque que ses propres bibliothèques de lecture (bien plus léger)
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    // Bibliothèques natives compressées dans l'APK : fichier à télécharger plus petit
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Aligne les versions de la bibliothèque Kotlin tirées par ML Kit (évite les classes en double)
    implementation(platform("org.jetbrains.kotlin:kotlin-bom:1.8.22"))
    // Lecture du texte sur l'appareil, modèle intégré à l'APK (aucun téléchargement)
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.core:core:1.13.1")
}
