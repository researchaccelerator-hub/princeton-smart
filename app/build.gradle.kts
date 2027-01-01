import groovy.json.JsonSlurper
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.devtools.ksp)
    alias(libs.plugins.firebase.crashlytics)
    alias(libs.plugins.google.services)
    alias(libs.plugins.hilt.android)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
}

// google-services.json is gitignored, like local.properties. Without it, the Google Services
// plugin's own per-variant task hard-fails with no built-in optional mode, so it's disabled below
// for any variant the file doesn't cover.
val googleServicesJsonFile = project.file("google-services.json")
val googleServicesJsonExists = googleServicesJsonFile.exists()

// The plugin also hard-fails if the file exists but has no client entry for a variant's exact
// applicationId. The debug build type appends ".debug" (AC-528) for side-by-side installs, so a
// google-services.json that only registers the release package name (e.g. a stale CI secret)
// fails processDebugGoogleServices even though the file is present. Read the package names it
// actually covers so that check can be done per variant instead of assuming all-or-nothing.
val googleServicesPackageNames: Set<String> = if (googleServicesJsonExists) {
    val parsed = JsonSlurper().parse(googleServicesJsonFile) as? Map<*, *>
    (parsed?.get("client") as? List<*>)
        ?.mapNotNull { client ->
            val clientInfo = (client as? Map<*, *>)?.get("client_info") as? Map<*, *>
            (clientInfo?.get("android_client_info") as? Map<*, *>)?.get("package_name") as? String
        }
        ?.toSet()
        ?: emptySet()
} else {
    emptySet()
}

// The institution's app identity (brand.properties at the repo root; see
// docs/institution-branding.md). The source package and namespace stay com.screenlake.
val brandProperties = Properties().apply {
    rootProject.file("brand.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
val brandApplicationId: String = brandProperties.getProperty("applicationId")?.trim()
    ?.takeIf { it.isNotEmpty() } ?: "com.screenlake"

android {

    namespace = "com.screenlake"
    // 36 for Amplify 2.x (AAR metadata). targetSdk stays 35, so runtime behavior is unchanged.
    compileSdk = 36
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = brandApplicationId
        minSdk = 28
        targetSdk = 35
        versionCode = 56
        versionName = "1.56.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ksp {
            arg("room.schemaLocation", "$projectDir/schemas")
        }
    }

    configurations.all {
        exclude(group = "com.google.protobuf", module = "protobuf-lite")
        exclude(group = "com.google.firebase", module = "protolite-well-known-types")
        // protobuf-java-util intentionally NOT excluded: AGP 8.13+ assembles the UTP
        // test driver classpath through project configurations, so excluding it here
        // strips Timestamps from the driver and breaks all instrumented test runs.
        exclude(group = "com.google.protobuf", module = "protobuf-javalite")
    }

    // Load local.properties file
    val localProperties = Properties()
    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.exists()) {
        localProperties.load(localPropertiesFile.inputStream())
    }

    // Extract properties with default fallback values
    val amazonRegionName: String = localProperties.getProperty("AMAZON_REGION_NAME", "default-region")
    val amazonBucketName: String = localProperties.getProperty("AMAZON_BUCKET_NAME", "https://default-bucket-url.com")
    val amazonBucketUrl: String = localProperties.getProperty("AMAZON_BUCKET_URL", "https://default-bucket-url.com")
    val cognitoIdentityPoolId: String = localProperties.getProperty("COGNITO_IDENTITY_POOL_ID", "default")
    val cognitoUserPoolId: String = localProperties.getProperty("COGNITO_POOL_ID", "default")
    val cognitoAppClientId: String = localProperties.getProperty("COGNITO_APP_CLIENT_ID", "default")

    testOptions {
        // Robolectric tests that build notifications need the app's string resources.
        unitTests.isIncludeAndroidResources = true
    }

    buildTypes {
        release {
            // Left off: full-mode R8 currently fails independent of anything in this repo,
            // even with a real google-services.json present. Firebase Crashlytics's mapping-
            // file-upload task (created automatically whenever this is on) throws "Google-Services
            // plugin not found" — a NoClassDefFoundError on com.google.gms.googleservices.
            // GoogleServicesTask when Crashlytics's AppIdFetcher looks it up, even though that
            // class is present in the resolved google-services 4.4.4 jar and plugin declaration
            // order doesn't affect it. Looks like a genuine version-compatibility gap between
            // firebase-crashlytics-gradle 3.0.6 and google-services 4.4.4/AGP 8.13.2. Re-enable
            // only after confirming a working plugin version combination with a full
            // `./gradlew assembleRelease` (minified) locally first.
            isMinifyEnabled = false
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            manifestPlaceholders["crashlyticsCollectionEnabled"] = "true"

            buildConfigField("String", "AMAZON_REGION_NAME", "\"$amazonRegionName\"")
            buildConfigField("String", "AMAZON_BUCKET_NAME", "\"$amazonBucketName\"")
            buildConfigField("String", "AMAZON_BUCKET_URL", "\"$amazonBucketUrl\"")
            buildConfigField("String", "COGNITO_IDENTITY_POOL_ID", "\"$cognitoIdentityPoolId\"")
            buildConfigField("String", "COGNITO_POOL_ID", "\"$cognitoUserPoolId\"")
            buildConfigField("String", "COGNITO_APP_CLIENT_ID", "\"$cognitoAppClientId\"")

            // ZipFileWorker references this unconditionally; its check is always guarded by
            // `BuildConfig.DEBUG &&` so the value here is unreachable, but the release variant
            // still needs the symbol to exist to compile.
            buildConfigField("Boolean", "DEBUG_ZIP_EXPORT", "false")
        }

        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
            isDebuggable = true
            // Adds en-XA (accented, longer text) and ar-XB (RTL) pseudo-locales to find
            // hardcoded strings and layout clipping. Debug builds only.
            isPseudoLocalesEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            manifestPlaceholders["crashlyticsCollectionEnabled"] = "true"

            buildConfigField("String", "AMAZON_REGION_NAME", "\"$amazonRegionName\"")
            buildConfigField("String", "AMAZON_BUCKET_NAME", "\"$amazonBucketName\"")
            buildConfigField("String", "AMAZON_BUCKET_URL", "\"$amazonBucketUrl\"")
            buildConfigField("String", "COGNITO_IDENTITY_POOL_ID", "\"$cognitoIdentityPoolId\"")
            buildConfigField("String", "COGNITO_POOL_ID", "\"$cognitoUserPoolId\"")
            buildConfigField("String", "COGNITO_APP_CLIENT_ID", "\"$cognitoAppClientId\"")

            // Set to true to export a copy of each zip to external storage for local inspection.
            // Pull with: adb pull /sdcard/Android/data/com.screenlake/files/debug_zips/ ./debug-output/
            // Or use: python3 claude-docs/scripts/pull_debug_zip.py
            buildConfigField("Boolean", "DEBUG_ZIP_EXPORT", "false")
        }
    }

    sourceSets {
        getByName("androidTest") {
            assets.srcDirs("src/androidTest/assets")
        }
    }

    packaging {
        resources {
            excludes += "META-INF/LICENSE-notice.md"
            excludes += "META-INF/LICENSE.txt"
            excludes += "META-INF/NOTICE.txt"
            excludes += "META-INF/LICENSE.md"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
        jniLibs {
            useLegacyPackaging = false
        }
    }

    lint {
        error += "PageAlignedJni"
        // Localization guardrails (AC-1303)
        error += listOf(
            "HardcodedText",
            "SetTextI18n",
            "StringFormatInvalid",
            "StringFormatCount",
            "StringFormatMatches",
            "RtlHardcoded"
        )
        // A language folder must cover every translatable string (see README, Changing Languages).
        error += "MissingTranslation"
        // Timber's bundled lint check calls an API that AGP 8.x forbids during module analysis, so it
        // crashes with LintError and may report false results. Lint's own advice is to disable its
        // issues until Timber ships a fix. Re-enable these when upgrading Timber.
        disable += listOf(
            "LogNotTimber",
            "StringFormatInTimber",
            "ThrowableNotAtBeginning",
            "BinaryOperationInTimber",
            "TimberArgCount",
            "TimberArgTypes",
            "TimberTagLength",
            "TimberExceptionLogging"
        )
        // kapt was removed in AC-1561: Hilt and Room use KSP, no Kotlin code declares binding
        // adapters, and the DataBinding processor still runs through javac (the mapper and the
        // three *BindingImpl classes are generated). DataBinding itself goes in AC-1565 (step 5.4).
        disable += "DataBindingWithoutKapt"
        // Issues that existed when Lint was introduced (AC-1560). New issues are still reported.
        // Regenerate only after fixing baselined issues: delete the file and run ./gradlew lintDebug.
        baseline = file("lint-baseline.xml")
    }

    compileOptions {
        // Amplify 2.x uses java.time and other Java 8+ APIs through desugaring.
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        dataBinding = true
        buildConfig = true
    }
}

// Disable each variant's processGoogleServices task unless google-services.json actually has a
// client entry for that variant's applicationId (covers both the file being fully absent, e.g.
// CI/CodeQL, and it being present but missing a suffixed variant like debug).
androidComponents {
    onVariants { variant ->
        if (variant.applicationId.orNull !in googleServicesPackageNames) {
            val taskName = "process${variant.name.replaceFirstChar { it.uppercase() }}GoogleServices"
            tasks.matching { it.name == taskName }.configureEach {
                enabled = false
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform(libs.firebase.bom))
    implementation(platform(libs.squareup.okhttp3.bom))

    implementation(libs.adaptech.tesseract4Android)
    implementation(libs.airbnb.lottie)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.hilt.work)
    implementation(libs.androidx.lifecycle.livedata.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.navigation.fragment.ktx)
    implementation(libs.androidx.navigation.ui.ktx)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.preference.ktx)
    implementation(libs.androidx.room.common)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.work.runtime.ktx)
    coreLibraryDesugaring(libs.android.desugar.jdk.libs)
    implementation(libs.amplify.aws.api)
    implementation(libs.amplify.aws.auth.cognito)
    implementation(libs.aws.sdk.kotlin.s3)
    implementation(libs.amplify.core.kotlin)
    implementation(libs.firebase.analytics)
    implementation(libs.firebase.crashlytics)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.google.hilt)
    implementation(libs.google.material)
    implementation(libs.jakewharton.timber)
    implementation(libs.jetbrains.kotlinx.coroutines.android)
    implementation(libs.squareup.okhttp3)
    implementation(libs.squareup.okhttp3.logging.interceptor)
    implementation(libs.squareup.retrofit2)

    ksp(libs.google.hilt.compiler)
    ksp(libs.androidx.hilt.compiler)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.sqlite.framework)
    implementation(libs.androidx.sqlite.ktx)

    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.robolectric)
    testImplementation(libs.jetbrains.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.androidx.test.core.ktx)
    testImplementation(libs.androidx.work.testing)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.google.truth)
    androidTestImplementation(libs.jetbrains.kotlinx.coroutines.test)
    androidTestImplementation(libs.turbine)
    androidTestImplementation(libs.androidx.test.core.ktx)
    androidTestImplementation(libs.androidx.test.ext.junit.ktx)
    androidTestImplementation(libs.androidx.work.testing)
    androidTestImplementation(libs.mockk.android)
    implementation(libs.datastore.preferences)
}

// Kotlin formatting (AC-1560). Existing violations are in config/ktlint/baseline.xml, so only new
// code is checked. Run ./gradlew ktlintCheck, or ./gradlew ktlintFormat to fix new code.
ktlint {
    version.set(libs.versions.ktlint.get())
    android.set(true)
    baseline.set(file("$rootDir/config/ktlint/baseline.xml"))
    filter {
        exclude { it.file.path.contains("${File.separator}build${File.separator}") }
    }
}
