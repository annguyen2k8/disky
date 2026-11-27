package de.felixnuesse.disky

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReleaseSigningConfigTest {

    private fun resolveRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (!File(dir, "app/build.gradle.kts").exists()) {
            dir = dir.parentFile ?: break
        }
        return dir
    }

    @Test
    fun gitignore_excludesKeystoreAndCredentialFiles() {
        val gitignore = File(resolveRepoRoot(), ".gitignore").readText()
        listOf("*.keystore", "*.jks", "*.p12", "*.pfx", "signing.properties", "keystore.properties").forEach { pattern ->
            assertTrue("Expected .gitignore to exclude $pattern", gitignore.contains(pattern))
        }
    }

    @Test
    fun buildGradle_enforcesSecureReleaseSigningWithoutDebugFallback() {
        val gradleText = File(resolveRepoRoot(), "app/build.gradle.kts").readText()

        // Must support all 4 standard keys via gradle properties or env vars
        listOf(
            "DISKY_RELEASE_STORE_FILE",
            "DISKY_RELEASE_STORE_PASSWORD",
            "DISKY_RELEASE_KEY_ALIAS",
            "DISKY_RELEASE_KEY_PASSWORD"
        ).forEach { key ->
            assertTrue("Missing signing key $key", gradleText.contains(key))
        }
        assertTrue(gradleText.contains("providers.gradleProperty"))
        assertTrue(gradleText.contains("System.getenv"))

        // Must fail clearly on partial or missing release credentials
        assertTrue(gradleText.contains("Incomplete release signing configuration"))
        assertTrue(gradleText.contains("Release signing credentials are missing"))
        assertTrue(gradleText.contains("allowUnsignedRelease"))

        // Never fall back to debug signing for release builds
        assertFalse(gradleText.contains("getByName(\"debug\")"))
        assertFalse(gradleText.contains("signingConfigs.debug"))

        // Preserve release version and minification state
        assertTrue(gradleText.contains("versionCode = 15"))
        assertTrue(gradleText.contains("versionName = \"2.2.0\""))
        assertTrue(gradleText.contains("isMinifyEnabled = false"))
    }

    @Test
    fun buildConfig_matchesReleaseMetadata() {
        assertEquals("de.felixnuesse.disky", BuildConfig.APPLICATION_ID)
        assertEquals(15, BuildConfig.VERSION_CODE)
        assertEquals("2.2.0", BuildConfig.VERSION_NAME)
    }
}
