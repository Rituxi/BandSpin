import com.android.build.api.artifact.SingleArtifact
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
}

// Tag-driven releases: -PversionName=1.2.3 -PversionCode=1002003
// or env VERSION_NAME / VERSION_CODE. Local defaults mirror the upcoming release.
fun appVersionProp(name: String, envKey: String, default: String): String =
    (findProperty(name) as String?)?.takeIf { it.isNotBlank() }
        ?: System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: default

val appVersionName: String = appVersionProp("versionName", "VERSION_NAME", "1.3.2")
val appVersionCode: Int = appVersionProp("versionCode", "VERSION_CODE", "1003002").toInt()

android {
    namespace = "com.bettermifitness.sync"
    // Pin build-tools so upstream and F-Droid builds use the same
    // aapt2/apksigner and produce identical APK contents.
    buildToolsVersion = "37.0.0"
    // API 37 platforms are published with minor versions (android-37.2);
    // minorApiLevel points AGP at platforms/android-37.2.
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.bandspin.sync"
        minSdk = 31
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        ndk {
            // Real Android 12+ devices use ARM64/ARM32; drop x86 PC emulator .so bloat.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    val releaseKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
    val bundledBandSpinKeystore = file("bandspin-release.jks")
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (!releaseKeystorePath.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        } else if (bundledBandSpinKeystore.exists()) {
            create("release") {
                storeFile = bundledBandSpinKeystore
                storePassword = "bandspin2027"
                keyAlias = "bandspin"
                keyPassword = "bandspin2027"
            }
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (!releaseKeystorePath.isNullOrBlank() || bundledBandSpinKeystore.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    bundle {
        language {
            enableSplit = false
        }
    }
}

/**
 * Glasmio's `glasmio-icons` AAR bundles all 9,500+ Apple SF Symbols (~71.2 MB) across 73 `.sfc`
 * shards in `assets/glasmio/sfcompose/`. Android's `isShrinkResources` only shrinks `res/` and
 * leaves `assets/` untouched. This cacheable AGP artifact transform repacks ONLY the symbols
 * actually used by BandSpin and Glasmio UI (~0.4 MB) into `0.sfc` + `index.sfc` + `names.sfc`,
 * cutting >70 MB from the final APK while preserving 100% Liquid Glass & variable-weight glyphs.
 */
@CacheableTask
abstract class TrimSfComposeAssetsTask : DefaultTask() {

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun transform() {
        val inRoot = inputDir.get().asFile
        val outRoot = outputDir.get().asFile
        outRoot.deleteRecursively()
        outRoot.mkdirs()

        val sfRelPath = "glasmio${File.separator}sfcompose"
        inRoot.walkTopDown().forEach { src ->
            if (src.isFile) {
                val rel = src.relativeTo(inRoot).path
                if (!rel.startsWith(sfRelPath)) {
                    val dst = File(outRoot, rel)
                    dst.parentFile.mkdirs()
                    src.copyTo(dst, overwrite = true)
                }
            }
        }

        val inSfDir = File(inRoot, "glasmio/sfcompose")
        val indexFile = File(inSfDir, "index.sfc")
        val namesFile = File(inSfDir, "names.sfc")
        if (!indexFile.isFile || !namesFile.isFile) return

        val namesLines = gunzipLines(namesFile)
        val indexLines = gunzipLines(indexFile)
        if (indexLines.isEmpty()) return

        val aliasToCanonical = HashMap<String, String>(namesLines.size)
        for (line in namesLines) {
            val tab = line.indexOf('\t')
            if (tab >= 0) {
                aliasToCanonical[line.substring(0, tab)] = line.substring(tab + 1)
            } else if (line.isNotEmpty()) {
                aliasToCanonical[line] = line
            }
        }

        val retainedCanonicals = HashSet<String>()
        for (symbol in RETAINED_SF_SYMBOLS) {
            val canon = aliasToCanonical[symbol] ?: symbol
            retainedCanonicals.add(canon)
            retainedCanonicals.add("$canon.rtl")
        }

        val outSfDir = File(outRoot, "glasmio/sfcompose").apply { mkdirs() }
        val shardCache = HashMap<Int, ByteArray>()
        val packedShard0 = ByteArrayOutputStream(512 * 1024)
        val newIndexLines = ArrayList<String>(retainedCanonicals.size + 4)
        newIndexLines.add(indexLines.first())

        for (i in 1 until indexLines.size) {
            val line = indexLines[i]
            val parts = line.split('\t')
            if (parts.size != 4) continue
            val entryPath = parts[0]
            val isMetadata = entryPath == "symbols/index.json" ||
                entryPath == "symbols/resource-selection.json.sfgz"
            val canonName = if (!isMetadata &&
                entryPath.startsWith("symbols/") &&
                entryPath.endsWith(".json")
            ) {
                entryPath.removePrefix("symbols/").removeSuffix(".json")
            } else {
                null
            }
            if (!isMetadata && canonName !in retainedCanonicals) continue

            val shardId = parts[1].toInt()
            val offset = parts[2].toInt()
            val length = parts[3].toInt()
            val shardBytes = shardCache.getOrPut(shardId) {
                File(inSfDir, "$shardId.sfc").readBytes()
            }
            val newOffset = packedShard0.size()
            packedShard0.write(shardBytes, offset, length)
            newIndexLines.add("$entryPath\t0\t$newOffset\t$length")
        }

        val newNamesLines = namesLines.filter { line ->
            val tab = line.indexOf('\t')
            val canon = if (tab >= 0) line.substring(tab + 1) else line
            canon in retainedCanonicals
        }

        val shard0Bytes = packedShard0.toByteArray()
        File(outSfDir, "0.sfc").writeBytes(shard0Bytes)
        writeGzipLines(File(outSfDir, "index.sfc"), newIndexLines)
        writeGzipLines(File(outSfDir, "names.sfc"), newNamesLines)
        logger.lifecycle(
            "BandSpin TrimSfComposeAssets: packed ${newIndexLines.size - 1} entries into " +
                "${shard0Bytes.size / 1024} KB (trimmed ~71 MB of unused SF Symbols)",
        )
    }

    private fun gunzipLines(file: File): List<String> =
        GZIPInputStream(file.inputStream().buffered()).bufferedReader(Charsets.UTF_8).use {
            it.readLines()
        }

    private fun writeGzipLines(file: File, lines: List<String>) {
        GZIPOutputStream(file.outputStream().buffered()).bufferedWriter(Charsets.UTF_8).use { out ->
            lines.forEachIndexed { idx, line ->
                if (idx > 0) out.write("\n")
                out.write(line)
            }
        }
    }

    companion object {
        private val RETAINED_SF_SYMBOLS = setOf(
            // BandSpin explicit UI symbols
            "xmark",
            "xmark.circle",
            "xmark.circle.fill",
            "checkmark",
            "checkmark.circle",
            "checkmark.circle.fill",
            "chevron.left",
            "chevron.right",
            "chevron.forward",
            "chevron.backward",
            "chevron.up",
            "chevron.down",
            "chevron.up.chevron.down",
            "ellipsis",
            "ellipsis.circle",
            "arrow.clockwise",
            "arrow.counterclockwise",
            "arrow.trianglehead.2.clockwise",
            "arrow.triangle.2.circlepath",
            "arrow.left.arrow.right",
            "arrow.up.right",
            "arrow.up.arrow.down",
            "arrow.uturn.backward",
            "arrow.backward",
            "arrow.forward",
            "arrow.left",
            "arrow.right",
            "arrow.up",
            "arrow.down",
            "rectangle.portrait.and.arrow.right",
            "lock.shield.fill",
            "lock.fill",
            "lock",
            "eye.fill",
            "eye.slash.fill",
            "eye",
            "doc.on.clipboard.fill",
            "doc.on.clipboard",
            "doc.on.doc",
            "document.on.clipboard",
            "document.on.document",
            "clipboard",
            "wifi",
            "safari.fill",
            "safari",
            "globe",
            "link",
            "bolt.fill",
            "switch.2",
            "slider.horizontal.3",
            "person.fill",
            "person.crop.circle",
            "person.2.fill",
            "person",
            "pause.circle.fill",
            "pause.fill",
            "pause",
            "exclamationmark.circle.fill",
            "exclamationmark.triangle.fill",
            "exclamationmark.triangle",
            "exclamationmark",
            "info.circle",
            "info",
            // Glasmio UI internal widget symbols
            "magnifyingglass",
            "plus",
            "plus.square.on.square",
            "minus",
            "gear",
            "gearshape",
            "trash",
            "square.and.arrow.up",
            "circle",
            "circle.dotted",
            "sparkles",
            "sidebar.left",
            "line.3.horizontal",
        )
    }
}

androidComponents {
    onVariants { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val trimTask = tasks.register<TrimSfComposeAssetsTask>("trim${capName}SfComposeAssets")
        variant.artifacts.use(trimTask)
            .wiredWithDirectories(
                TrimSfComposeAssetsTask::inputDir,
                TrimSfComposeAssetsTask::outputDir,
            )
            .toTransform(SingleArtifact.ASSETS)
    }
}

tasks.whenTaskAdded {
    if (name.contains("ArtProfile")) {
        enabled = false
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(project(":composeApp"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.health.connect)
    implementation(libs.androidx.work.runtime)
}
