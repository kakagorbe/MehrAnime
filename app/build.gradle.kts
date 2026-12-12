import java.util.Base64

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
}

// The logo images are stored as base64 text (logo_header.webp.b64 and
// logo_splash.webp.b64 in this module dir) because the push route cannot
// store raw binary. Decode them into res/drawable at configuration time so
// the Android resource merger finds them as R.drawable.logo_header and
// R.drawable.logo_splash.
listOf("logo_header", "logo_splash").forEach { name ->
  val encoded = file("$name.webp.b64")
  val decoded = file("src/main/res/drawable/$name.webp")
  if (encoded.exists()) {
    decoded.parentFile.mkdirs()
    decoded.writeBytes(Base64.getDecoder().decode(encoded.readText().trim()))
  }
}

// fix217: the launcher icon is Amin's chosen Mehr Anime logo (emerald
// crescent moon + gold play button + Persian name on a dark background),
// stored as base64 WebP text because the push route cannot store raw
// binary. Legacy icons are decoded per density (mdpi 48px .. xxxhdpi
// 192px, logo inset on the matching dark background so the launcher
// circle/squircle mask never cuts the frame or the name) and installed
// as ic_launcher + ic_launcher_round in every mipmap density. The
// adaptive icon (mipmap-anydpi-v26) keeps its XMLs: the 432px foreground
// has the logo inside the safe zone over the dark
// @drawable/ic_launcher_background.
listOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi").forEach { d ->
  val encoded = file("ic_launcher_$d.webp.b64")
  if (encoded.exists()) {
    val iconBytes = Base64.getDecoder().decode(encoded.readText().trim())
    val dir = file("src/main/res/mipmap-$d")
    dir.mkdirs()
    File(dir, "ic_launcher.png").writeBytes(iconBytes)
    File(dir, "ic_launcher_round.png").writeBytes(iconBytes)
    // Remove the old template legacy webp files so the resource merger
    // sees exactly one ic_launcher / ic_launcher_round per density.
    file("src/main/res/mipmap-$d/ic_launcher.webp").delete()
    file("src/main/res/mipmap-$d/ic_launcher_round.webp").delete()
  }
}
val launcherForegroundEncoded = file("ic_launcher_foreground.webp.b64")
if (launcherForegroundEncoded.exists()) {
  val foregroundBytes =
    Base64.getDecoder().decode(launcherForegroundEncoded.readText().trim())
  val drawable = file("src/main/res/drawable")
  drawable.mkdirs()
  File(drawable, "ic_launcher_foreground.png").writeBytes(foregroundBytes)
  // A template vector foreground would duplicate the resource name.
  file("src/main/res/drawable/ic_launcher_foreground.xml").delete()
}

// 1.0.3: the two Persian font files are stored as base64 text in parts
// (vazirmatn.ttf.b64.part1/.part2, ibm_plex_sans_arabic.ttf.b64.part1/2/3
// in this module dir) because the push route cannot store raw binary and
// one CLI argument cannot carry more than 128 KB. The parts are split on
// 4-character boundaries, so joining them restores the exact base64 text.
// Decode them into res/font at configuration time so the resource merger
// finds them as R.font.vazirmatn and R.font.ibm_plex_sans_arabic. The old
// files were Latin-only subsets (no Persian glyphs), so picking another
// font changed nothing — these are the full Persian builds.
// 1.0.3 (Shabnam): the Yekan preset's font is the full Persian Shabnam
// build (shabnam.ttf.b64.part1/.part2); Readex Pro has no Persian-capable
// build, so R.font.shabnam replaces R.font.readex_pro.
// 1.0.13 (Phase 3): Lalezar (lalezar.ttf.b64.part1..4) is the display
// face for the Royal / Manga titles — Google Fonts, Lalezar-Regular.
// It has no Persian glyphs (Latin display only), so it is used for
// titles only; body text stays in the user's picked Persian font.
mapOf("vazirmatn" to 2, "ibm_plex_sans_arabic" to 3, "shabnam" to 2, "lalezar" to 4).forEach { (name, parts) ->
  val partFiles = (1..parts).map { i -> file("$name.ttf.b64.part$i") }
  if (partFiles.all { it.exists() }) {
    val encodedText = partFiles.joinToString("") { it.readText().trim() }
    val decoded = file("src/main/res/font/$name.ttf")
    decoded.parentFile.mkdirs()
    decoded.writeBytes(Base64.getDecoder().decode(encodedText))
  }
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.mehranime.app"
    minSdk = 24
    targetSdk = 36
    versionCode = 113
    versionName = "1.0.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

ksp {
  arg("ksp.incremental", "false")
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
}

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  // 1.0.20 (Glass — true blur): Haze 1.5.4, the last stable Haze on
  // Compose 1.7 — see gradle/libs.versions.toml. Only GlassBackground /
  // glassBackdropBlur use it; nothing else changes.
  implementation(libs.haze)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.media3.exoplayer)
  implementation(libs.androidx.media3.exoplayer.hls)
  // 1.0.25: DASH playback (HStream serves .mpd manifests). Same media3
  // 1.5.1 family as the other exoplayer artifacts — without this
  // artifact DefaultMediaSourceFactory throws at prepare() time
  // (DashMediaSource is loaded via Class.forName), so no .mpd item
  // could play at all.
  implementation(libs.androidx.media3.exoplayer.dash)
  implementation(libs.androidx.media3.datasource.okhttp)
  implementation(libs.androidx.media3.ui)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.work.runtime.ktx)
  implementation(libs.androidx.palette.ktx)
  implementation(libs.coil.compose)
  // fix220: on-device comic colorization (model downloads once at runtime)
  implementation(libs.onnxruntime.android)
  implementation(libs.converter.moshi)
  implementation(libs.jsoup)
  implementation(libs.lottie.compose)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.logging.interceptor)
  implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
  "ksp"(libs.moshi.kotlin.codegen)
}
