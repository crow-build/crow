plugins {
    id("build.crow.app")
}

// Ephemeral throwaway keystore ONLY during `gradle checkBuildParity` when no real release signing
// env is configured, so `ShowcaseBuildParityTest` compares real `:apps:showcase:bundleRelease`
// against `crow build --release --bundle` without committing a keystore or relaxing signing guards.
val isParityBuild =
    gradle.startParameter.taskNames.any { it.contains("checkBuildParity") || it.contains("parityTest") }
if (isParityBuild && System.getenv("CROW_RELEASE_STORE_FILE").isNullOrBlank()) {
    val parityKsProvider = layout.buildDirectory.file("tmp/parity-upload.jks")
    val generateParityKeystore =
        tasks.register("generateParityKeystore") {
            val outFile = parityKsProvider
            outputs.file(outFile)
            doLast {
                val f = outFile.get().asFile
                if (!f.isFile) {
                    f.parentFile.mkdirs()
                    val keytool = File(System.getProperty("java.home"), "bin/keytool")
                    val pb =
                        ProcessBuilder(
                            keytool.absolutePath,
                            "-genkeypair",
                            "-keystore",
                            f.absolutePath,
                            "-storetype",
                            "PKCS12",
                            "-storepass",
                            "crowparity",
                            "-keypass",
                            "crowparity",
                            "-alias",
                            "upload",
                            "-keyalg",
                            "RSA",
                            "-keysize",
                            "2048",
                            "-validity",
                            "365",
                            "-dname",
                            "CN=Crow Parity, O=Crow",
                        ).redirectErrorStream(true)
                    val p = pb.start()
                    val out = p.inputStream.bufferedReader().readText()
                    check(p.waitFor() == 0) { "Failed to generate ephemeral parity keystore:\n$out" }
                }
            }
        }
    android {
        signingConfigs {
            create("parityRelease") {
                storeFile = parityKsProvider.get().asFile
                storePassword = "crowparity"
                keyAlias = "upload"
                keyPassword = "crowparity"
            }
        }
        buildTypes {
            getByName("release") {
                signingConfig = signingConfigs.getByName("parityRelease")
            }
        }
    }
    tasks.matching {
        it.name == "validateSigningRelease" || it.name == "signReleaseBundle" || it.name == "packageRelease"
    }.configureEach {
        dependsOn(generateParityKeystore)
    }
}
