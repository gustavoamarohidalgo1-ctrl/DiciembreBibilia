import java.text.Normalizer
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    // AGP 9 ya compila Kotlin por sí mismo: no hace falta el plugin org.jetbrains.kotlin.android
    alias(libs.plugins.kotlin.compose)
}

// Solo estos libros son accesibles desde el plan de diciembre. Los 66 originales se
// conservan completos en src/main/assets/origen/; al compilar solo se empaquetan los
// capítulos completos utilizados por el plan, sin recortar ningún versículo de las lecturas.
val packagedBibleBooks = setOf(
    "galatas.txt", "efesios.txt", "filipenses.txt", "colosenses.txt", "lucas.txt",
    "lamentaciones.txt", "ezequiel.txt", "isaias.txt", "salmos.txt"
)
require(packagedBibleBooks.all { file("src/main/assets/origen/$it").isFile }) {
    "Falta un archivo bíblico necesario para el plan de diciembre"
}

/**
 * Genera en build/ una copia de assets/origen/ únicamente con los capítulos completos
 * referenciados en BiblePlan.kt. Los 66 libros originales en src/main/assets/origen/
 * permanecen intactos y ninguna lectura del plan pierde un solo versículo.
 */
abstract class GeneratePlanBibleAssetsTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val planFile: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceBooksDir: DirectoryProperty

    @get:Input
    abstract val expectedBooks: SetProperty<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val planSource = planFile.get().asFile.readText(Charsets.UTF_8)
            .lines()
            .joinToString("\n") { it.substringBefore("//") }

        val dailyReadingRegex = Regex("""DailyReading\s*\(\s*\d+\s*,\s*listOf\s*\(([^)]*)\)\s*\)""")
        val quotedRegex = Regex(""""([^"]+)"""")
        val referenceRegex = Regex("""^(.+?)\s+(\d.*)$""")
        val diacriticsRegex = Regex("\\p{InCombiningDiacriticalMarks}+")
        val whitespaceRegex = Regex("\\s+")
        val underscoresRegex = Regex("__+")
        val lineChapterRegex = Regex("""^\s*\(\s*\d+\s*,\s*(\d+)\s*,\s*\d+\s*,""")

        val chaptersByBook = linkedMapOf<String, MutableSet<Int>>()
        for (readingMatch in dailyReadingRegex.findAll(planSource)) {
            for (refMatch in quotedRegex.findAll(readingMatch.groupValues[1])) {
                val rawRef = refMatch.groupValues[1].trim()
                val parsed = referenceRegex.find(rawRef)
                    ?: error("Referencia inválida en BiblePlan.kt: $rawRef")
                val bookName = parsed.groupValues[1].trim()
                val rest = parsed.groupValues[2].trim()

                val noAccents = Normalizer.normalize(bookName.lowercase(), Normalizer.Form.NFD)
                    .replace(diacriticsRegex, "")
                val normalized = noAccents
                    .replace(".", "")
                    .replace("-", "_")
                    .replace(whitespaceRegex, "_")
                    .replace(underscoresRegex, "_")
                    .trim('_')
                val key = when (normalized) {
                    "cantar_de_los_cantares", "cantar_de_cantares" -> "cantares"
                    else -> normalized
                }
                val fileName = "$key.txt"

                val (startChapter, endChapter) = when {
                    rest.contains(":") -> {
                        val parts = rest.split("-", limit = 2)
                        val sc = parts[0].substringBefore(":").toInt()
                        val ec = if (parts.size == 1) sc
                        else if (parts[1].contains(":")) parts[1].substringBefore(":").toInt()
                        else sc
                        sc to ec
                    }
                    rest.contains("-") -> {
                        val parts = rest.split("-")
                        parts[0].toInt() to parts[1].toInt()
                    }
                    else -> {
                        val c = rest.toInt()
                        c to c
                    }
                }
                require(startChapter <= endChapter) {
                    "Rango de capítulos inválido en BiblePlan.kt: $rawRef"
                }
                chaptersByBook.getOrPut(fileName) { linkedSetOf() }
                    .addAll(startChapter..endChapter)
            }
        }

        require(chaptersByBook.isNotEmpty()) {
            "No se encontraron lecturas en BiblePlan.kt"
        }
        require(chaptersByBook.keys == expectedBooks.get()) {
            "packagedBibleBooks (${expectedBooks.get().sorted()}) no coincide con los libros del plan (${chaptersByBook.keys.sorted()})"
        }

        val origenOut = outputDir.get().asFile.resolve("origen")
        origenOut.deleteRecursively()
        origenOut.mkdirs()

        val origenSrc = sourceBooksDir.get().asFile
        for ((fileName, neededChapters) in chaptersByBook) {
            val srcFile = origenSrc.resolve(fileName)
            require(srcFile.isFile) { "Falta el archivo fuente: ${srcFile.path}" }

            val foundChapters = hashSetOf<Int>()
            val outFile = origenOut.resolve(fileName)
            outFile.bufferedWriter(Charsets.UTF_8).use { writer ->
                srcFile.forEachLine(Charsets.UTF_8) { line ->
                    val chapter = lineChapterRegex.find(line)?.groupValues?.get(1)?.toInt()
                    if (chapter != null && chapter in neededChapters) {
                        foundChapters.add(chapter)
                        writer.write(line)
                        writer.write("\n")
                    }
                }
            }
            val missing = neededChapters - foundChapters
            require(missing.isEmpty()) {
                "Faltan capítulos en $fileName: ${missing.sorted()}"
            }
        }
    }
}

android {
    namespace = "com.example.appbiblialeeer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.appbiblialeeer.diciembre"
        minSdk = 25
        targetSdk = 34
        versionCode = 2
        versionName = "1.0.1"
    }

    sourceSets {
        getByName("main") {
            // Los 66 libros completos quedan en src/main/assets/origen/ sin empaquetarse directo;
            // el APK incluye únicamente los capítulos generados por GeneratePlanBibleAssetsTask.
            assets.directories.clear()
        }
    }

    androidResources {
        // La app está en español: no empaqueta las traducciones de las librerías a otros idiomas
        localeFilters += "es"
    }

    buildTypes {
        release {
            // R8: elimina el código y los recursos que no se usan y optimiza el resto
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Firmado con la clave de depuración para poder instalar el release directamente.
            // Para publicar en Google Play habría que usar una clave propia.
            signingConfig = signingConfigs.getByName("debug")
            // No mete en el APK la info del control de versiones (META-INF/version-control-info.textproto)
            vcsInfo {
                include = false
            }
            // Reglas de R8 de estas librerías que obligan a conservar código que aquí no se usa:
            // - startup-runtime conserva TODOS los inicializadores, también los que se quitan del
            //   manifest (EmojiCompat, ProcessLifecycle). Sus reglas se copian en proguard-rules.pro
            //   sin esos dos.
            // - versionedparcelable conserva IconCompat/RemoteActionCompat (notificaciones,
            //   accesos directos, multimedia), que la app no usa.
            optimization {
                keepRules {
                    ignoreFrom(
                        "androidx.startup:startup-runtime",
                        "androidx.versionedparcelable:versionedparcelable"
                    )
                }
            }
        }
    }
    dependenciesInfo {
        // El APK se instala directamente: sin la lista cifrada de dependencias en el bloque de firma
        // (≈4 KB). Se mantiene en el App Bundle porque Google Play la usa para avisos de SDK.
        includeInApk = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("bible.packaged.books", packagedBibleBooks.sorted().joinToString(","))
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}

// Strong skipping (Compose se salta más recomposiciones innecesarias) ya viene activado por defecto desde Kotlin 2.0.20

androidComponents {
    onVariants { variant ->
        val taskName = "generate${variant.name.replaceFirstChar { it.uppercase() }}PlanBibleAssets"
        val generateAssets = tasks.register<GeneratePlanBibleAssetsTask>(taskName) {
            planFile.set(layout.projectDirectory.file("src/main/java/com/example/appbiblialeeer/data/BiblePlan.kt"))
            sourceBooksDir.set(layout.projectDirectory.dir("src/main/assets/origen"))
            expectedBooks.set(packagedBibleBooks)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(
            generateAssets,
            GeneratePlanBibleAssetsTask::outputDir
        )

        if (variant.name == "debug") {
            tasks.withType<Test>().configureEach {
                dependsOn(generateAssets)
                val generatedDir = generateAssets.flatMap { it.outputDir }
                jvmArgumentProviders.add(CommandLineArgumentProvider {
                    listOf("-Dbible.packaged.assets.dir=${generatedDir.get().asFile.resolve("origen").absolutePath}")
                })
            }
        }

        if (variant.buildType == "release") {
            // Metadatos de las librerías que la app no necesita para funcionar
            variant.packaging.resources.excludes.addAll(
                "/META-INF/*.version",
                "/META-INF/*.kotlin_module",
                "/META-INF/{AL2.0,LGPL2.1}",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                // Solo los lee kotlin-reflect, que la app no usa
                "/kotlin/**.kotlin_builtins"
            )
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.core)
    // El AndroidManifest.xml configura su InitializationProvider (ya venía con las librerías)
    implementation(libs.androidx.startup.runtime)
    testImplementation(libs.junit)
    debugImplementation(libs.androidx.ui.tooling)
}
