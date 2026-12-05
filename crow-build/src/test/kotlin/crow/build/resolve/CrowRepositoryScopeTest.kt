package crow.build.resolve

import crow.codegen.manifest.RepositorySpec
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `maven.crow.build` hosts only Crow's own groups, so the resolver must never ask it for anything
 * else: a wasted request at best, an artifact shadowing the real one at worst.
 */
class CrowRepositoryScopeTest {
    private val crow = RepositorySpec.CROW_MAVEN
    private val central = RepositorySpec.MAVEN_CENTRAL
    private val google = RepositorySpec.GOOGLE
    private val custom = RepositorySpec("corp", "https://maven.example.com/releases")

    private fun order(repos: List<RepositorySpec>, group: String): List<RepositorySpec> {
        val cache = Files.createTempDirectory("crow-repo-scope").toFile()
        try {
            return MavenResolver(cacheDir = cache).orderRepositoriesForGroup(repos, group)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun crowGroupsAskCrowMavenFirstAsDeclared() {
        val defaults = RepositorySpec.DEFAULTS
        assertEquals(defaults, order(defaults, "build.crow"))
        assertEquals(defaults, order(defaults, "build.crow.app"))
        assertEquals(defaults, order(defaults, "build.crow.routes"))
    }

    @Test
    fun otherGroupsNeverAskCrowMaven() {
        val defaults = RepositorySpec.DEFAULTS
        assertEquals(listOf(central, google), order(defaults, "org.jetbrains.kotlinx"))
        assertEquals(listOf(google, central), order(defaults, "androidx.core"))
        assertEquals(listOf(google, central), order(defaults, "com.android.tools.build"))
        // A look-alike group is not Crow's.
        assertEquals(listOf(central, google), order(defaults, "build.crowd"))
        // Even when it is the only repository declared, and with a trailing slash.
        assertEquals(
            emptyList(),
            order(listOf(RepositorySpec("crow", "https://maven.crow.build/")), "com.squareup.okhttp3"),
        )
    }

    @Test
    fun customRepositoriesKeepTheirDeclaredOrder() {
        val repos = listOf(custom, crow, central, google)
        assertEquals(listOf(custom, central, google), order(repos, "com.example"))
        assertEquals(repos, order(repos, "build.crow"))
    }
}
