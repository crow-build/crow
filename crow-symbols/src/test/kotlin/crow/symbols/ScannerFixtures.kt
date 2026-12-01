@file:Suppress("unused")

package crow.symbols.fixtures

import crow.symbols.KeepSymbols
import crow.symbols.Symbols
import crow.symbols.outlined.Settings
import crow.symbols.rounded.Favorite as HeartIcon
import crow.symbols.rounded.Home
import crow.symbols.rounded.Pets
import crow.symbols.rounded._10k
import crow.symbols.sharp.Bolt as Lightning
import crow.symbols.sharp.Cloud
import crow.ui.VectorSymbol

/** Direct property getter references (including a digit-prefixed symbol). */
class DirectFixture {
    fun symbols(): List<VectorSymbol> =
        listOf(
            Symbols.Rounded.Home,
            Symbols.Outlined.Settings,
            Symbols.Rounded._10k,
        )
}

/** Aliased imports that a source-text regex scan for `Symbols.Style.Name` misses. */
class AliasedFixture {
    fun symbols(): List<VectorSymbol> =
        listOf(
            Symbols.Rounded.HeartIcon,
            Symbols.Sharp.Lightning,
        )
}

/** Repeatable `@KeepSymbols` with both snake_case and Kotlin identifier names. */
@KeepSymbols(Symbols.Style.Rounded, "star", "ArrowBackIosNew")
@KeepSymbols(Symbols.Style.Outlined, "dark_mode", "_10k")
class KeepAnnotationFixture

/** Compiled and packed into a `.jar` to simulate a prebuilt library dependency. */
class LibraryJarFixture {
    fun symbol(): VectorSymbol = Symbols.Rounded.Pets
}

/** Compiled and packed into `classes.jar` inside an `.aar` to simulate a prebuilt AAR. */
class LibraryAarFixture {
    fun symbol(): VectorSymbol = Symbols.Sharp.Cloud
}
