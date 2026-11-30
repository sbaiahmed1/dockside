package dev.dockside.release

import dev.dockside.util.Cli
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.InputStream
import java.util.zip.Deflater
import java.util.zip.ZipFile
import kotlin.time.Duration.Companion.seconds

/**
 * What a built app is made of: an APK, an AAB, an IPA, a .app or an .xcarchive, split into code,
 * native libraries, frameworks, the JavaScript bundle, assets and resources. Sizes are given
 * compressed (about what users download) and uncompressed (about what the app takes on the device).
 */
object AppSize {
    enum class Kind(val label: String, val android: Boolean) {
        APK("APK", true), AAB("Android App Bundle", true), IPA("IPA", false), APP(".app", false), XCARCHIVE("Xcode archive", false)
    }

    data class Item(val path: String, val compressed: Long, val raw: Long)

    data class Category(val name: String, val compressed: Long, val raw: Long, val items: List<Item>)

    data class Report(
        val file: File,
        val kind: Kind,
        val compressed: Long,
        val raw: Long,
        /** For an AAB: about what Google Play sends to one arm64 phone. */
        val download: Long?,
        val categories: List<Category>,
        val notes: List<String>,
        val facts: List<Pair<String, String>>,
    )

    /** A file in the app: its path inside it, sizes, and how to read its first bytes. */
    private class Entry(val path: String, val compressed: Long, val raw: Long, val open: () -> InputStream?)

    fun kindOf(file: File): Kind? = when {
        file.isDirectory && file.name.endsWith(".app") -> Kind.APP
        file.isDirectory && file.name.endsWith(".xcarchive") -> Kind.XCARCHIVE
        file.isFile && file.extension.equals("apk", true) -> Kind.APK
        file.isFile && file.extension.equals("aab", true) -> Kind.AAB
        file.isFile && file.extension.equals("ipa", true) -> Kind.IPA
        else -> null
    }

    fun analyze(file: File): Report {
        val kind = kindOf(file) ?: throw IllegalArgumentException("${file.name} is not an APK, AAB, IPA, .app or .xcarchive.")
        return when (kind) {
            Kind.APK, Kind.AAB -> ZipFile(file).use { zip -> android(file, kind, zipEntries(zip)) }
            Kind.IPA -> ZipFile(file).use { zip ->
                val entries = zipEntries(zip)
                val app = entries.map { it.path }.firstNotNullOfOrNull { Regex("""^Payload/([^/]+\.app)/""").find(it)?.groupValues?.get(1) }
                    ?: throw IllegalArgumentException("${file.name} has no Payload/*.app.")
                ios(file, kind, entries, "Payload/$app/")
            }
            Kind.APP -> ios(file, kind, dirEntries(file, file), "")
            Kind.XCARCHIVE -> {
                val app = File(file, "Products/Applications").listFiles()?.firstOrNull { it.name.endsWith(".app") }
                    ?: throw IllegalArgumentException("${file.name} has no app in Products/Applications.")
                ios(file, kind, dirEntries(app, app), "")
            }
        }
    }

    private fun zipEntries(zip: ZipFile): List<Entry> = zip.entries().asSequence().filter { !it.isDirectory }.map { e ->
        // The bytes are read now: the ZIP file is closed once the report is made.
        Entry(e.name, e.compressedSize.coerceAtLeast(0), e.size.coerceAtLeast(0)) { null }.let { entry ->
            if (needsBytes(e.name)) {
                val head = zip.getInputStream(e).use { it.readNBytes(MAX_HEAD) }
                Entry(e.name, entry.compressed, entry.raw) { head.inputStream() }
            } else entry
        }
    }.toList()

    private const val MAX_HEAD = 4 * 1024 * 1024

    /** Files whose content the report reads: bundles (Hermes or not), Info.plist, executables. */
    private fun needsBytes(path: String) = path.endsWith(".bundle") && !path.contains(".bundle/") || path.endsWith("main.jsbundle") ||
        path.endsWith(".app/Info.plist") || Regex("""^Payload/[^/]+\.app/[^/.]+$""").matches(path)

    /** The files of a folder, with their compressed size estimated by deflating them (as a ZIP would). */
    private fun dirEntries(dir: File, base: File): List<Entry> = dir.walkTopDown().filter { it.isFile }.map { f ->
        Entry(f.relativeTo(base).invariantSeparatorsPath, deflatedSize(f), f.length()) { f.inputStream() }
    }.toList()

    fun deflatedSize(file: File): Long {
        val deflater = Deflater(6, true)
        val input = ByteArray(64 * 1024)
        val output = ByteArray(64 * 1024)
        var total = 0L
        try {
            file.inputStream().use { stream ->
                while (true) {
                    val n = stream.read(input)
                    if (n < 0) break
                    deflater.setInput(input, 0, n)
                    while (!deflater.needsInput()) total += deflater.deflate(output)
                }
                deflater.finish()
                while (!deflater.finished()) total += deflater.deflate(output)
            }
        } finally {
            deflater.end()
        }
        return total
    }

    /** Hermes bytecode starts with this magic number (little-endian). */
    private val HERMES_MAGIC = byteArrayOf(0xC6.toByte(), 0x1F, 0xBC.toByte(), 0x03, 0xC1.toByte(), 0x03, 0x19, 0x1F)

    private fun isHermes(entry: Entry): Boolean? = runCatching { entry.open()?.use { it.readNBytes(8) }?.contentEquals(HERMES_MAGIC) }.getOrNull()

    private fun group(name: String, entries: List<Pair<String, Entry>>, itemOf: (String) -> String = { it }): Category {
        val items = entries.groupBy({ itemOf(it.first) }, { it.second }).map { (path, es) -> Item(path, es.sumOf { it.compressed }, es.sumOf { it.raw }) }
            .sortedByDescending { it.compressed }
        return Category(name, items.sumOf { it.compressed }, items.sumOf { it.raw }, items)
    }

    /* Android ------------------------------------------------------------------------------------ */

    private val IMAGE = Regex("""(?i)\.(png|jpe?g|gif|webp|bmp)$""")

    private fun android(file: File, kind: Kind, entries: List<Entry>): Report {
        val aab = kind == Kind.AAB
        // In an AAB, each module's files sit under its name ("base/dex/…").
        fun inner(path: String) = if (aab) path.substringAfter('/', path) else path
        fun module(path: String) = if (aab && '/' in path) path.substringBefore('/') else "base"
        val byCategory = LinkedHashMap<String, MutableList<Pair<String, Entry>>>()
        for (e in entries) {
            val p = inner(e.path)
            val top = if (aab && '/' !in e.path) "" else p
            val category = when {
                aab && (e.path.startsWith("BUNDLE-METADATA/") || '/' !in e.path) -> "Bundle metadata (not downloaded)"
                top.startsWith("lib/") -> "Native libraries (${top.split('/').getOrNull(1) ?: "?"})"
                top.endsWith(".dex") || top.startsWith("dex/") -> "Code (dex)"
                top == "assets/index.android.bundle" -> "JavaScript bundle"
                top.startsWith("assets/") && (top.endsWith(".ttf") || top.endsWith(".otf")) -> "Fonts"
                top.startsWith("assets/") -> "Assets"
                top.startsWith("res/") || top == "resources.arsc" || top == "resources.pb" -> "Resources"
                top.startsWith("META-INF/") -> "Signature and metadata"
                else -> "Other"
            }
            byCategory.getOrPut(category) { mutableListOf() } += (if (aab && module(e.path) != "base") e.path else top) to e
        }
        val categories = byCategory.map { (name, list) ->
            group(name, list) { path ->
                when {
                    name.startsWith("Resources") -> path.substringBeforeLast('/').ifEmpty { path }
                    name == "Other" -> path.substringBefore('/').let { if (it == path) path else "$it/" }
                    else -> path
                }
            }
        }.sortedByDescending { it.compressed }

        val notes = mutableListOf<String>()
        val facts = mutableListOf<Pair<String, String>>()
        val abis = categories.filter { it.name.startsWith("Native libraries (") }.map { it.name.removePrefix("Native libraries (").removeSuffix(")") to it }
        if (abis.isNotEmpty()) facts += "ABIs" to abis.joinToString { it.first }
        val bundle = entries.firstOrNull { inner(it.path) == "assets/index.android.bundle" }
        when {
            bundle == null -> notes += "No JavaScript bundle: a development build, which loads its JavaScript from Metro. Sizes of a release build differ (no dev tools, the bundle included)."
            isHermes(bundle) == false -> notes += "The JavaScript bundle is plain JavaScript, not Hermes bytecode: Hermes starts faster and needs less memory."
            else -> facts += "JavaScript" to "Hermes bytecode"
        }
        if (file.path.contains("/debug/") || file.name.contains("debug", ignoreCase = true)) {
            notes += "A debug build: it contains development code and is not minified. Analyze a release APK or AAB for the store's numbers."
        }
        var download: Long? = null
        if (!aab && abis.size > 1) {
            val keep = abis.firstOrNull { it.first == "arm64-v8a" } ?: abis.first()
            val others = abis.filter { it !== keep }.sumOf { it.second.compressed }
            notes += "This APK holds native code for ${abis.size} ABIs (${abis.joinToString { it.first }}), and each device uses one. Uploaded as an AAB, Google Play sends only the device's: about ${format(others)} less for an ${keep.first} phone."
        }
        if (aab) {
            val keep = abis.firstOrNull { it.first == "arm64-v8a" }?.first
            download = categories.filter { c -> c.name != "Bundle metadata (not downloaded)" && (!c.name.startsWith("Native libraries (") || c.name == "Native libraries ($keep)") }.sumOf { it.compressed }
            notes += "Google Play builds an APK per device from the bundle: one ABI and one screen density. About ${format(download)} for an arm64 phone (before Play's own compression)."
        }
        bigImages(entries.map { inner(it.path) to it }).let { if (it != null) notes += it }
        return Report(file, kind, entries.sumOf { it.compressed }, entries.sumOf { it.raw }, download, categories, notes, facts)
    }

    private fun bigImages(entries: List<Pair<String, Entry>>): String? {
        val big = entries.filter { (p, e) -> IMAGE.containsMatchIn(p) && e.raw > 300 * 1024 }.sortedByDescending { it.second.raw }
        if (big.isEmpty()) return null
        return "${big.size} image(s) over 300 KB (largest: ${big.first().first.substringAfterLast('/')}, ${format(big.first().second.raw)}): resize them to the size they are shown at, or use WebP."
    }

    /* iOS ------------------------------------------------------------------------------------------ */

    private fun ios(file: File, kind: Kind, all: List<Entry>, prefix: String): Report {
        val entries = all.filter { it.path.startsWith(prefix) }
        val outside = all.filter { !it.path.startsWith(prefix) }
        val info = entries.firstOrNull { it.path == "${prefix}Info.plist" }?.let { e -> e.open()?.use { readPlist(it.readBytes()) } }.orEmpty()
        val executable = (info["CFBundleExecutable"] as? String) ?: entries.firstOrNull { e -> val rest = e.path.removePrefix(prefix); '/' !in rest && '.' !in rest && rest != "PkgInfo" }?.path?.removePrefix(prefix)
        val byCategory = LinkedHashMap<String, MutableList<Pair<String, Entry>>>()
        fun add(category: String, path: String, e: Entry) { byCategory.getOrPut(category) { mutableListOf() } += path to e }
        for (e in entries) {
            val p = e.path.removePrefix(prefix)
            when {
                p == executable -> add("Executable", p, e)
                p.endsWith(".debug.dylib") || p == "__preview.dylib" -> add("Executable (debug build)", p, e)
                p.startsWith("Frameworks/") -> add("Frameworks", p, e)
                p == "main.jsbundle" -> add("JavaScript bundle", p, e)
                p.startsWith("PlugIns/") || p.startsWith("Extensions/") -> add("App extensions", p, e)
                p == "Assets.car" -> add("Asset catalog", p, e)
                p.startsWith("assets/") -> add("Assets", p, e)
                p.endsWith(".ttf") || p.endsWith(".otf") -> add("Fonts", p, e)
                Regex("""^[^/]+\.bundle/""").containsMatchIn(p) -> add("Resource bundles", p, e)
                Regex("""^[^/]+\.lproj/""").containsMatchIn(p) -> add("Localizations", p, e)
                p.startsWith("_CodeSignature/") || p == "embedded.mobileprovision" || p.startsWith("SC_Info/") -> add("Signature", p, e)
                p.endsWith(".storyboardc") || p.contains(".storyboardc/") || p.endsWith(".nib") || p.contains(".nib/") -> add("Interface", p, e)
                else -> add("Other", p, e)
            }
        }
        for (e in outside) {
            val p = e.path
            when {
                p.startsWith("SwiftSupport/") -> add("Swift support (not downloaded)", p, e)
                p.startsWith("Symbols/") -> add("Symbols (not downloaded)", p, e)
                else -> add("Other", p, e)
            }
        }
        val categories = byCategory.map { (name, list) ->
            group(name, list) { path ->
                when (name) {
                    "Frameworks" -> path.split('/').take(2).joinToString("/")
                    "Resource bundles" -> path.substringBefore('/')
                    "App extensions" -> path.split('/').take(2).joinToString("/")
                    "Localizations" -> path.substringBefore('/')
                    "Interface" -> Regex("""^.*?\.(storyboardc|nib)""").find(path)?.value ?: path
                    "Assets" -> path.split('/').let { if (it.size > 2) it.take(it.size - 1).joinToString("/") + "/" else path }
                    else -> path
                }
            }
        }.sortedByDescending { it.compressed }

        val notes = mutableListOf<String>()
        val facts = mutableListOf<Pair<String, String>>()
        (info["CFBundleShortVersionString"] as? String)?.let { v -> facts += "Version" to (v + ((info["CFBundleVersion"] as? String)?.let { " ($it)" } ?: "")) }
        (info["MinimumOSVersion"] as? String)?.let { facts += "Minimum iOS" to it }
        val platform = info["DTPlatformName"] as? String
        platform?.let { facts += "Platform" to it }
        executable?.let { name -> entries.firstOrNull { it.path == prefix + name }?.let { e -> architectures(e)?.let { facts += "Architectures" to it.joinToString() } } }
        val bundle = entries.firstOrNull { it.path == "${prefix}main.jsbundle" }
        when {
            bundle == null -> notes += "No JavaScript bundle: a development build, which loads its JavaScript from Metro."
            isHermes(bundle) == false -> notes += "The JavaScript bundle is plain JavaScript, not Hermes bytecode: Hermes starts faster and needs less memory."
            else -> facts += "JavaScript" to "Hermes bytecode"
        }
        if (platform == "iphonesimulator") {
            notes += "A simulator build: it is made for the simulator, with no App Store encryption or app thinning. Analyze an IPA or an .xcarchive for the store's numbers."
        }
        if (byCategory.containsKey("Executable (debug build)")) {
            notes += "A debug build: its code is in a debug library and not optimized."
        }
        notes += "The App Store download is about the compressed size of the app's own files; App Store Connect's App Size Report gives the exact one per device (after app thinning)."
        bigImages(entries.map { it.path.removePrefix(prefix) to it }).let { if (it != null) notes += it }
        val app = categories.filter { !it.name.endsWith("(not downloaded)") }
        return Report(file, kind, app.sumOf { it.compressed }, app.sumOf { it.raw }, null, categories, notes, facts)
    }

    /** A Mach-O file's architectures (arm64, x86_64…), from its header. */
    private fun architectures(entry: Entry): List<String>? = runCatching {
        val head = entry.open()?.use { it.readNBytes(4096) } ?: return null
        fun be(i: Int) = ((head[i].toInt() and 0xFF) shl 24) or ((head[i + 1].toInt() and 0xFF) shl 16) or ((head[i + 2].toInt() and 0xFF) shl 8) or (head[i + 3].toInt() and 0xFF)
        fun le(i: Int) = Integer.reverseBytes(be(i))
        fun cpu(type: Int) = when (type) { 0x0100000C -> "arm64"; 0x01000007 -> "x86_64"; 12 -> "arm"; 7 -> "x86"; else -> "cpu $type" }
        when (be(0)) {
            0xCAFEBABE.toInt(), 0xCAFEBABF.toInt() -> (0 until be(4)).map { cpu(be(8 + it * (if (be(0) == 0xCAFEBABF.toInt()) 32 else 20))) }
            0xCFFAEDFE.toInt(), 0xCEFAEDFE.toInt() -> listOf(cpu(le(4)))
            else -> null
        }
    }.getOrNull()

    /** A property list in XML or binary form (binary ones through plutil). */
    private fun readPlist(bytes: ByteArray): Map<String, Any?>? {
        if (bytes.take(6).toByteArray().decodeToString() != "bplist") return Plist.parse(bytes.decodeToString())
        val temp = File.createTempFile("dockside-info", ".plist")
        return try {
            temp.writeBytes(bytes)
            val result = runBlocking { Cli.run(listOf("/usr/bin/plutil", "-convert", "xml1", "-o", "-", temp.path), timeout = 10.seconds) }
            if (result.ok) Plist.parse(result.stdout) else null
        } catch (_: Exception) {
            null
        } finally {
            temp.delete()
        }
    }

    /** Built apps of the project: Gradle's outputs, Xcode's products and archives, IPAs, newest first. */
    fun findBuilds(root: File): List<File> {
        val out = mutableListOf<File>()
        File(root, "android/app/build/outputs").takeIf { it.isDirectory }?.walkTopDown()?.filter { it.isFile && (it.extension == "apk" || it.extension == "aab") }?.let(out::addAll)
        root.listFiles()?.filter { it.isFile && kindOf(it) != null }?.let(out::addAll)
        // Inside a .app or an archive there is nothing else to find (the walk lists the folder, not its files).
        File(root, "ios/build").takeIf { it.isDirectory }?.walkTopDown()?.onEnter { !it.path.contains(".app/") && !it.path.contains(".xcarchive/") && it.name != "generated" }
            ?.filter { kindOf(it) != null }?.let(out::addAll)
        val ios = File(root, "ios").canonicalPath
        val derived = File(System.getProperty("user.home"), "Library/Developer/Xcode/DerivedData")
        derived.listFiles()?.filter { dir ->
            val info = File(dir, "info.plist").takeIf { it.isFile }?.let(Plist::read)
            (info?.get("WorkspacePath") as? String)?.startsWith(ios) == true
        }?.forEach { dir ->
            File(dir, "Build/Products").listFiles()?.forEach { config -> config.listFiles()?.filter { it.name.endsWith(".app") }?.let(out::addAll) }
        }
        val names = AppFiles(root).buildSettings["PRODUCT_NAME"]?.let { setOf("$it.app") }.orEmpty()
        File(System.getProperty("user.home"), "Library/Developer/Xcode/Archives").takeIf { it.isDirectory }?.walkTopDown()?.maxDepth(2)
            ?.filter { it.name.endsWith(".xcarchive") && File(it, "Products/Applications").list()?.any { a -> a in names } == true }?.let(out::addAll)
        return out.distinctBy { it.canonicalPath }.sortedByDescending { it.lastModified() }
    }

    fun format(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format(java.util.Locale.ROOT, "%.2f GB", bytes / 1e9)
        bytes >= 1_000_000 -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1e6)
        bytes >= 1_000 -> String.format(java.util.Locale.ROOT, "%.0f KB", bytes / 1e3)
        else -> "$bytes B"
    }
}
