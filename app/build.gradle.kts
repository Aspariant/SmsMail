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
        testInstrumentationRunner = "app.smsmail.LinphoneCheck"

        externalNativeBuild {
            cmake {
                // Linphone is only packed for ARM phones (see packaging below).
                abiFilters("armeabi-v7a", "arm64-v8a")
                arguments("-DANDROID_PLATFORM=android-23",
                    "-DLINPHONE_JNI=" + layout.buildDirectory.dir("linphone/jni").get().asFile.path)
            }
        }
    }
    ndkVersion = "27.1.12297006"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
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

    androidResources {
        // Android's own list of files to leave out, plus Linphone's ringtones, sample videos and pictures (10 MB).
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:<dir>_*:!CVS:!thumbs.db:!picasa.ini:!*~:!*.mkv:!*.wav:!nowebcamcif.jpg"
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
        jniLibs {
            // Unpacked at install: the root call-audio helper is run as a program.
            useLegacyPackaging = true
            // About 30 MB per CPU type, and SIM phones are ARM. Emulators do without Linphone.
            for (abi in listOf("x86", "x86_64")) for (lib in listOf("ZXing", "bctoolbox", "c++_shared", "jpeg", "jsoncpp",
                "linphone", "mediastreamer2", "msaaudio", "msandroidcamera2", "mswebrtc", "ortp", "srtp2", "turbojpeg"))
                excludes += "lib/$abi/lib$lib.so"
            // Only for video and pictures.
            excludes += "**/libmsandroidcamera2.so"
        }
    }
}

// Linphone's native libraries, for linking the sound card in src/main/cpp against.
val linphoneAar: Configuration by configurations.creating { isTransitive = false }
val linphoneLibs = tasks.register<Sync>("linphoneLibs") {
    from({ linphoneAar.map { zipTree(it) } }) { include("jni/**") }
    into(layout.buildDirectory.dir("linphone"))
}
tasks.matching { it.name.startsWith("configureCMake") || it.name.startsWith("buildCMake") }
    .configureEach { dependsOn(linphoneLibs) }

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

    // Calls and chats with the Linphone app on the iPhone (Android 6+). AGPLv3, like SmsMail.
    implementation("org.linphone:linphone-sdk-android:5.5.53")
    linphoneAar("org.linphone:linphone-sdk-android:5.5.53@aar")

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
