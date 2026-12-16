plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.smsmail"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.smsmail"
        minSdk = 16 // Android 4.1
        targetSdk = 34
        versionCode = 2
        versionName = "2.0"
    }

    buildTypes {
        release {
            // Minification is OFF on purpose: the app is tiny and R8 + JavaMail
            // is the most common source of release-only breakage.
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

    // android-mail and android-activation both ship the same license files.
    packaging {
        resources {
            excludes += setOf(
                "META-INF/LICENSE", "META-INF/LICENSE.txt", "META-INF/LICENSE.md",
                "META-INF/NOTICE", "META-INF/NOTICE.txt", "META-INF/NOTICE.md",
                "META-INF/DEPENDENCIES", "META-INF/INDEX.LIST"
            )
        }
    }
}

dependencies {
    // If Gradle sync cannot resolve a version, bump it.
    implementation("androidx.work:work-runtime:2.9.1")
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")
    // QR code in Settings, so the iPhone camera can open the setup page.
    // Stay on 3.3.x: 3.4+ is built for Java 8 and needs Android 7 without desugaring.
    implementation("com.google.zxing:core:3.3.3")
    // HTTP/2 to Apple's push service (Bark notifications). 3.12.x is the last line that supports Android 4.x.
    implementation("com.squareup.okhttp3:okhttp:3.12.13")
    // Modern TLS (AES-GCM, ALPN) for Bark on Android 4.x; 2.5.2 is the last version for Android < 5.
    implementation("org.conscrypt:conscrypt-android:2.5.2")

    testImplementation("junit:junit:4.13.2")
    // The real org.json for JVM tests (android.jar only has stubs).
    testImplementation("org.json:json:20231013")
    // A local stand-in for Apple's push service and Bark's relay.
    testImplementation("com.squareup.okhttp3:mockwebserver:3.12.13")
    testImplementation("com.squareup.okhttp3:okhttp-tls:3.12.13")
}

// Optional checks in the unit tests read -Dsmsmail.* properties, e.g.
//   ./gradlew :app:testDebugUnitTest -Dsmsmail.liveMdns=60 --tests '*MdnsTest*'
tasks.withType<Test>().configureEach {
    System.getProperties().stringPropertyNames().filter { it.startsWith("smsmail.") }
        .forEach { systemProperty(it, System.getProperty(it)) }
    outputs.upToDateWhen { false }
}
