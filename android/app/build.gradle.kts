import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Канал автообновления адреса сервера: topic и ПУБЛИЧНЫЙ ключ ECDSA лежат в android/channel.properties
// (в .gitignore и не попадает в zip; образец — channel.properties.example). Приватный ключ — только на компьютере.
val channelProps = Properties().apply {
    val f = rootProject.file("channel.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Ключ подписи release-сборки: файл свойств ВНЕ проекта (storeFile, storePassword, keyAlias, keyPassword).
// Путь: переменная SHIELD_SIGNING_PROPS или ~/.secrets/shield_release.properties. Нет файла — release собирается неподписанным.
val signingProps = Properties().apply {
    val path = System.getenv("SHIELD_SIGNING_PROPS") ?: "${System.getProperty("user.home")}/.secrets/shield_release.properties"
    val f = file(path)
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "kz.shield.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "kz.shield.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 32
        versionName = "2.5.12"
        // Адрес сервера по умолчанию: эмулятор -> компьютер. Меняется в Настройках приложения.
        // 2.5.7: ИИ-модели лежат в APK, нативные библиотеки onnxruntime — только для телефонов (arm64) и эмулятора (x86_64)
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        buildConfigField("String", "DEFAULT_SERVER", "\"\"")
        buildConfigField("String", "FALLBACK_SPACE", "\"https://beknurrr-shield-kz.hf.space\"")
        buildConfigField("String", "ADDR_TOPIC", "\"${channelProps.getProperty("topic", "")}\"")
        buildConfigField("String", "ADDR_PUBKEY", "\"${channelProps.getProperty("pubkey", "")}\"")
    }

    signingConfigs {
        if (signingProps.getProperty("storeFile") != null) {
            create("release") {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // 2.5.12-release: minify/R8 and resource shrinking disabled so ONNX Runtime,
            // JNI, models and reflection stay intact and APK content matches the debug build.
            // Original release had isMinifyEnabled/isShrinkResources = true.
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    buildFeatures { buildConfig = true }
    // 2.5.7: модели .onnx не сжимаем — их можно читать прямо из APK (mmap), без копии во внутреннюю память
    androidResources { noCompress += listOf("onnx") }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false; checkReleaseBuilds = false }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            // Необязательные проверки на живом канале: тело ntfy (NDJSON), скачанное перед тестами.
            all { t ->
                t.maxHeapSize = "2g" // 2.5.2: Robolectric + много экранов в одном JVM
                t.jvmArgs("--add-opens=java.base/java.io=ALL-UNNAMED") // 2.5.7: AssetFileDescriptor.openFd в Robolectric (mmap-путь загрузки модели)
                listOf("shield.liveNtfy", "shield.oldNtfy").forEach { k ->
                    (project.findProperty(k) as String?)?.let { t.systemProperty(k, it) }
                }
            }
        }
    }
}

// Юнит-тесты на JVM: берём настольную onnxruntime (в ней нативные библиотеки для Linux), а не android-AAR с теми же классами
configurations.matching { it.name.contains("UnitTest") && it.name.endsWith("RuntimeClasspath") }.all {
    exclude(group = "com.microsoft.onnxruntime", module = "onnxruntime-android")
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.coordinatorlayout:coordinatorlayout:1.2.0")
    // QR-сканер: ZXing (Apache 2.0, бесплатно, без Google Play Services)
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // 2.5.7: ИИ на телефоне без интернета (MIT)
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    // Только для скриншотов экранов (./gradlew testDebugUnitTest): Robolectric с нативной графикой. В APK не попадает.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("androidx.test:core:1.6.1")
    // JVM-версия onnxruntime: проверяем в тестах те же .onnx из assets (в APK не попадает)
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
}
