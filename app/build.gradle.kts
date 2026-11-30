plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "br.mercadinho.consulta"
    compileSdk = 34

    defaultConfig {
        applicationId = "br.mercadinho.consulta"
        minSdk = 24
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "2.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        // projeto do GitHub onde o app procura versão nova (vem da montagem na nuvem)
        buildConfigField("String", "REPO", "\"" + (System.getenv("GITHUB_REPOSITORY") ?: "") + "\"")
    }
    buildFeatures { buildConfig = true }

    // A mesma chave em todas as montagens: assim o app novo instala por cima do velho.
    signingConfigs {
        create("fixa") {
            storeFile = rootProject.file("chave.jks")
            storePassword = "consulta300"
            keyAlias = "consulta"
            keyPassword = "consulta300"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixa")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    // leitor da Google com o modelo DENTRO do app: funciona sem internet, desde a 1ª vez
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
}
