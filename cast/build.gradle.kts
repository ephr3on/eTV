// eTV Cast: films and videos sent from a phone (the Castify Safari extension, or anything that can
// send a little JSON over the home network), played by the TV itself. Once the phone has sent the
// link, it isn't needed any more: lock it, close Safari, the film plays on.
//
// Media3 is the player, at the same version as the AirPlay module's (one copy in the APK).
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.etv.cast"
    compileSdk = 35

    defaultConfig {
        minSdk = 21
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

    // The web server's test runs on a computer, without Android (Log just does nothing there).
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    // The media session: the remote's media keys, Now playing on the home screen, the athan's pause.
    implementation("androidx.media:media:1.7.0")
    // The player: HLS (.m3u8), DASH (.mpd), Smooth Streaming (.ism), RTSP, and plain files (.mp4,
    // .webm, .mkv, .ts, .flv, and sound: .mp3, .aac, .m4a, .ogg, .flac, .wav).
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.3.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.3.1")
    implementation("androidx.media3:media3-exoplayer-smoothstreaming:1.3.1")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.3.1")
    // A website's own player in a web view (pages): its little script in every frame of the page,
    // before the page's own scripts (WebViewCompat.addDocumentStartJavaScript).
    implementation("androidx.webkit:webkit:1.12.1")

    testImplementation("junit:junit:4.13.2")
    // The real org.json for tests on a computer (Android's own is only there on a device).
    testImplementation("org.json:json:20240303")
}
