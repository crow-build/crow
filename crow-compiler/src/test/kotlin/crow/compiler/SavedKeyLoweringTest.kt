package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/** Verifies compiler-injected declaration-scoped keys for `crow.runtime.saved(...)` (RFC §14.2). */
class SavedKeyLoweringTest {

    @Test
    fun savedAssignsCollisionFreeKeysForUiFunctionsEnumsHoldersAndBranches() {
        val result =
            TestCompiler.compile(
                    "saved-auto-keys",
                    mapOf(
                        "App.kt" to
                            """
                            package sample.app

                            import crow.runtime.*
                            import crow.signals.*

                            enum class Filter { All, Favorites, Recent }

                            class SearchHolder {
                                var query by saved("init-holder")
                                var count by saved { 1 }
                            }

                            class FakeScope : UiScope {
                                override fun openRegion(): UiRegion = object : UiRegion {
                                    override val scope: UiScope = this@FakeScope
                                    override fun clear() {}
                                }
                            }

                            @Ui fun FirstScreen(
                                @Once showExtra: Boolean,
                                @Once actions: MutableList<() -> Unit>,
                                @Once out: MutableList<String>,
                            ) {
                                if (showExtra) {
                                    var extra by saved(10)
                                    actions += { extra = 99 }
                                    out += "extra=" + untrack { extra }
                                }
                                var query by saved("default-1")
                                var filter by saved(Filter.All)
                                var explicit by saved("exp-0", key = "explicit_custom")
                                actions += {
                                    query = "espresso"
                                    filter = Filter.Favorites
                                    explicit = "exp-saved"
                                }
                                out += "first.query=" + untrack { query }
                                out += "first.filter=" + untrack { filter.name }
                                out += "first.explicit=" + untrack { explicit }
                            }

                            @Ui fun SecondScreen(
                                @Once actions: MutableList<() -> Unit>,
                                @Once out: MutableList<String>,
                            ) {
                                // Exact same local variable name 'query' as FirstScreen — must NOT collide!
                                var query by saved("default-2")
                                actions += { query = "v60" }
                                out += "second.query=" + untrack { query }
                            }

                            @Ui fun ReusablePicker(
                                @Once mutateTo: String?,
                                @Once actions: MutableList<() -> Unit>,
                                @Once out: MutableList<String>,
                            ) {
                                var city by saved("none")
                                if (mutateTo != null) actions += { city = mutateTo }
                                out += "city=" + untrack { city }
                            }

                            fun run(): List<String> {
                                val firstReg = SavedStateRegistry()
                                val actions = ArrayList<() -> Unit>()
                                val log1 = ArrayList<String>()
                                val d1 = root { d ->
                                    LocalSavedState(firstReg) {
                                        val holder = SearchHolder()
                                        holder.query = "persisted-holder"
                                        holder.count = 42
                                        invokeUi({
                                            FirstScreen(showExtra = true, actions = actions, out = log1)
                                            SecondScreen(actions = actions, out = log1)
                                            savedKey("from") { ReusablePicker("Tokyo", actions, log1) }
                                            savedKey("to") { ReusablePicker("Kyoto", actions, log1) }
                                        }, FakeScope())
                                    }
                                    d
                                }
                                for (act in actions) act()
                                val vault = firstReg.save()
                                d1()

                                // Simulate process death: brand new SavedStateRegistry restored from vault.
                                // Also toggle showExtra = false to prove FirstScreen's 'query' and 'filter'
                                // keys stay branch-stable even when preceding conditional state disappears!
                                val secondReg = SavedStateRegistry(vault)
                                val log2 = ArrayList<String>()
                                val noop = ArrayList<() -> Unit>()
                                val d2 = root { d ->
                                    LocalSavedState(secondReg) {
                                        val holder = SearchHolder()
                                        log2 += "holder.query=" + holder.query
                                        log2 += "holder.count=" + holder.count
                                        invokeUi({
                                            FirstScreen(showExtra = false, actions = noop, out = log2)
                                            SecondScreen(actions = noop, out = log2)
                                            savedKey("from") { ReusablePicker(null, noop, log2) }
                                            savedKey("to") { ReusablePicker(null, noop, log2) }
                                        }, FakeScope())
                                    }
                                    d
                                }
                                d2()

                                // Verify explicit key stayed exact in the saved vault.
                                log2 += "hasExplicit=" + ("explicit_custom" in vault)
                                return log2
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val actual = result.call("sample.app.AppKt", "run") as List<String>
        assertEquals(
            listOf(
                "holder.query=persisted-holder",
                "holder.count=42",
                "first.query=espresso",
                "first.filter=Favorites",
                "first.explicit=exp-saved",
                "second.query=v60",
                "city=Tokyo",
                "city=Kyoto",
                "hasExplicit=true",
            ),
            actual,
        )
    }
}
