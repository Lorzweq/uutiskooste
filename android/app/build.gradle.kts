plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val runNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
val homeUrl = System.getenv("HOME_URL") ?: "https://lorzweq.github.io/uutiskooste/"

android {
    namespace = "fi.lorzweq.uutiskooste"
    compileSdk = 34

    defaultConfig {
        applicationId = "fi.lorzweq.uutiskooste"
        minSdk = 26
        // 34: Android 15:n pakotettu reunasta reunaan -näkymä ei koske sovellusta
        targetSdk = 34
        versionCode = runNumber
        versionName = "1.0.$runNumber"
        buildConfigField("String", "HOME_URL", "\"$homeUrl\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            // Oma avain voidaan antaa GitHub Secretsien kautta, muuten käytetään repon avainta
            storeFile = file(System.getenv("KEYSTORE_PATH") ?: "uutiskooste.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: "uutiskooste"
            keyAlias = System.getenv("KEY_ALIAS") ?: "uutiskooste"
            keyPassword = System.getenv("KEY_PASSWORD") ?: "uutiskooste"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // Vain WebView-lisäasetuksia varten (X-Requested-With-otsakkeen poisto)
    implementation("androidx.webkit:webkit:1.11.0")
}
