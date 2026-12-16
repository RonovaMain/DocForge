import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.ronova.docforge"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.ronova.docforge"
        minSdk = 26
        targetSdk = 36
        versionCode = 8
        versionName = "0.8.0"
    }

    // Подпись релиза включается только если заданы переменные окружения (так делает GitHub Actions).
    // Без них release-APK получается неподписанным — его можно подписать вручную.
    val keystorePath: String? = System.getenv("KEYSTORE_PATH")
    signingConfigs {
        if (!keystorePath.isNullOrBlank()) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // R8 выключен: pdfbox-android использует рефлексию и ресурсы, а выигрыш в размере небольшой
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // Фильтры печати (libfoo2zjs.so и др.) — исполняемые файлы: их нужно распаковать на диск, иначе Android не даст их запустить
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Сканер: поиск углов листа (OpenCV) и офлайн-OCR (Tesseract). Без Google Play Services.
    implementation("org.opencv:opencv:4.12.0")
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("com.google.android.material:material:1.12.0")

    // Текст и встроенные картинки PDF (для поиска и «Сохранить картинку»); показ страниц делает встроенный PdfRenderer
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    testImplementation("junit:junit:4.13.2")
}

// Языковые модели OCR скачиваются один раз при первой сборке и вшиваются в APK
val tessDir = layout.buildDirectory.dir("tessAssets").get().asFile
val downloadTessdata = tasks.register("downloadTessdata") {
    doLast {
        val out = File(tessDir, "tessdata").apply { mkdirs() }
        for (lang in listOf("rus", "eng")) {
            val target = File(out, "$lang.traineddata")
            if (target.exists()) continue
            val tmp = File(out, "$lang.tmp")
            uri("https://github.com/tesseract-ocr/tessdata_fast/raw/4.1.0/$lang.traineddata").toURL()
                .openStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            check(tmp.renameTo(target))
        }
    }
}
android.sourceSets.getByName("main").assets.srcDir(tessDir)
tasks.named("preBuild") { dependsOn(downloadTessdata) }
