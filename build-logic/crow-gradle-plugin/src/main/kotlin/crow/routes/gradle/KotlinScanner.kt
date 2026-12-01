package crow.routes.gradle

// Thin source-compatible delegates to crow-codegen (`crow.codegen.routes`).

internal typealias Token = crow.codegen.routes.Token

internal typealias ScanException = crow.codegen.routes.ScanException

internal typealias Annotation = crow.codegen.routes.Annotation

internal typealias Param = crow.codegen.routes.Param

internal typealias FunDecl = crow.codegen.routes.FunDecl

internal typealias ValDecl = crow.codegen.routes.ValDecl

internal typealias KotlinFile = crow.codegen.routes.KotlinFile

internal fun tokenize(source: String): List<Token> = crow.codegen.routes.tokenize(source)

internal fun scanKotlin(source: String): KotlinFile = crow.codegen.routes.scanKotlin(source)

internal fun splitTopLevel(tokens: List<Token>): List<List<Token>> =
    crow.codegen.routes.splitTopLevel(tokens)
