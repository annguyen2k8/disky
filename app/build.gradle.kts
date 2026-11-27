import com.android.build.gradle.internal.api.BaseVariantOutputImpl
import org.gradle.api.GradleException

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.jetbrainsKotlinAndroid)
    alias(libs.plugins.kotlinxSerializable)
}

fun resolveSigningValue(name: String): String? {
    val prop = providers.gradleProperty(name).orNull?.trim()
    if (!prop.isNullOrEmpty()) return prop
    val env = System.getenv(name)?.trim()
    if (!env.isNullOrEmpty()) return env
    return null
}

val releaseSigningKeys = listOf(
    "DISKY_RELEASE_STORE_FILE",
    "DISKY_RELEASE_STORE_PASSWORD",
    "DISKY_RELEASE_KEY_ALIAS",
    "DISKY_RELEASE_KEY_PASSWORD"
)
val releaseSigningValues = releaseSigningKeys.associateWith { resolveSigningValue(it) }
val missingSigningKeys = releaseSigningValues.filterValues { it == null }.keys.toList()
val hasCompleteReleaseSigning = missingSigningKeys.isEmpty()
val hasPartialReleaseSigning = missingSigningKeys.size in 1 until releaseSigningKeys.size
val allowUnsignedRelease =
    resolveSigningValue("allowUnsignedRelease")?.toBoolean() == true ||
        resolveSigningValue("DISKY_ALLOW_UNSIGNED_RELEASE")?.toBoolean() == true

if (hasPartialReleaseSigning) {
    throw GradleException(
        "Incomplete release signing configuration. Missing required properties or environment variables: " +
            missingSigningKeys.joinToString(", ")
    )
}

android {
    namespace = "de.felixnuesse.disky"
    compileSdk = 36

    defaultConfig {
        applicationId = "de.felixnuesse.disky"
        minSdk = 30
        targetSdk = 36
        versionCode = 15
        versionName = "2.2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    if (hasCompleteReleaseSigning) {
        val storePath = releaseSigningValues.getValue("DISKY_RELEASE_STORE_FILE")!!
        val resolvedStoreFile = File(storePath).let { candidate ->
            if (candidate.isAbsolute) candidate else rootProject.file(storePath)
        }
        if (!resolvedStoreFile.isFile) {
            throw GradleException(
                "Release signing keystore file does not exist at configured DISKY_RELEASE_STORE_FILE path."
            )
        }
        signingConfigs {
            create("release") {
                storeFile = resolvedStoreFile
                storePassword = releaseSigningValues.getValue("DISKY_RELEASE_STORE_PASSWORD")!!
                keyAlias = releaseSigningValues.getValue("DISKY_RELEASE_KEY_ALIAS")!!
                keyPassword = releaseSigningValues.getValue("DISKY_RELEASE_KEY_PASSWORD")!!
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasCompleteReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    applicationVariants.all{
        outputs.all {
            if(name.contains("release"))
                (this as BaseVariantOutputImpl).outputFileName = "disky-release-v$versionName.apk"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }

    lint {
        disable += "MissingTranslation"
    }


    // https://gitlab.com/fdroid/fdroiddata/-/merge_requests/33304
    dependenciesInfo {
        // Disables dependency metadata when building APKs.
        includeInApk = false
        // Disables dependency metadata when building Android App Bundles.
        includeInBundle = false
    }

}

if (!hasCompleteReleaseSigning && !allowUnsignedRelease) {
    gradle.taskGraph.whenReady {
        val releasePackagingTasks = allTasks.filter { task ->
            task.project == project && task.name in setOf(
                "assembleRelease",
                "bundleRelease",
                "packageRelease",
                "packageReleaseUniversalApk",
                "signReleaseBundle"
            )
        }
        if (releasePackagingTasks.isNotEmpty()) {
            throw GradleException(
                "Release signing credentials are missing for ${releasePackagingTasks.joinToString { it.name }}. " +
                    "Provide DISKY_RELEASE_STORE_FILE, DISKY_RELEASE_STORE_PASSWORD, " +
                    "DISKY_RELEASE_KEY_ALIAS, and DISKY_RELEASE_KEY_PASSWORD via Gradle properties " +
                    "or environment variables (see docs/RELEASE_SIGNING.md), or pass " +
                    "-PallowUnsignedRelease=true for an unsigned local/F-Droid build."
            )
        }
    }
}

dependencies {
    implementation("com.github.woheller69:FreeDroidWarn:V1.+")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.appintro)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    implementation(libs.kotlinx.serialization.json)

    // graphics
    implementation(libs.lottie)

    // Caching
    implementation (libs.glide)

    // Logging
    implementation(libs.timber)
    implementation(libs.treessence)
}
