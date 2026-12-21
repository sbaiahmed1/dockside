package dev.dockside.release

import dev.dockside.network.NetworkRequest
import dev.dockside.release.Finding.Severity
import dev.dockside.storage.StorageService
import junit.framework.TestCase
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

class ReleaseChecksTest : TestCase() {
    private lateinit var root: File

    override fun setUp() {
        root = Files.createTempDirectory("dockside-release").toFile()
    }

    override fun tearDown() {
        root.deleteRecursively()
    }

    private fun write(path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text.trimIndent()) }

    private fun plist(body: String) = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
$body
</dict>
</plist>"""

    private fun List<Finding>.titled(text: String) = filter { text in it.title }

    /** An app with an iOS project: one camera library, one clock library with its own privacy manifest. */
    private fun iosProject() {
        write("package.json", """{"name":"app","dependencies":{"react-native":"0.88.1"}}""")
        write("ios/App.xcodeproj/project.pbxproj", """
            // !${'$'}*UTF8*${'$'}!
            {
            	objects = {
            		AA /* Release */ = {
            			isa = XCBuildConfiguration;
            			baseConfigurationReference = BB /* Pods-App.release.xcconfig */;
            			buildSettings = {
            				ASSETCATALOG_COMPILER_APPICON_NAME = AppIcon;
            				INFOPLIST_FILE = App/Info.plist;
            				MARKETING_VERSION = 2.0;
            				CURRENT_PROJECT_VERSION = 7;
            				PRODUCT_BUNDLE_IDENTIFIER = com.example.app;
            				PRODUCT_NAME = App;
            				TARGETED_DEVICE_FAMILY = "1,2";
            			};
            			name = Release;
            		};
            	};
            }
        """.replace("            ", ""))
        write("ios/App/Info.plist", plist("""
            <key>CFBundleShortVersionString</key><string>1.0</string>
            <key>CFBundleVersion</key><string>$(CURRENT_PROJECT_VERSION)</string>
            <key>NSCameraUsageDescription</key><string>Allow $(PRODUCT_NAME) to access your camera</string>
            <key>NSContactsUsageDescription</key><string>Finds your friends who already use the app.</string>
            <key>UILaunchStoryboardName</key><string>LaunchScreen</string>
            <key>UISupportedInterfaceOrientations</key><array><string>UIInterfaceOrientationPortrait</string><string>UIInterfaceOrientationPortraitUpsideDown</string></array>
            <key>NSAppTransportSecurity</key><dict><key>NSAllowsArbitraryLoads</key><true/></dict>
        """.trimIndent()))
        write("ios/App/PrivacyInfo.xcprivacy", plist("""
            <key>NSPrivacyAccessedAPITypes</key>
            <array>
                <dict><key>NSPrivacyAccessedAPIType</key><string>NSPrivacyAccessedAPICategoryUserDefaults</string>
                <key>NSPrivacyAccessedAPITypeReasons</key><array><string>CA92.1</string></array></dict>
            </array>
            <key>NSPrivacyTracking</key><false/>
        """.trimIndent()))
        // A transparent icon.
        val set = File(root, "ios/App/Images.xcassets/AppIcon.appiconset").apply { mkdirs() }
        File(set, "Contents.json").writeText("""{"images":[{"filename":"icon.png","idiom":"universal","platform":"ios","size":"1024x1024"}]}""")
        ImageIO.write(BufferedImage(1024, 1024, BufferedImage.TYPE_INT_ARGB), "png", File(set, "icon.png"))
        write("ios/Podfile.lock", """
            PODS:
              - CamLib (1.0.0)

            EXTERNAL SOURCES:
              CamLib:
                :path: "../node_modules/cam-lib"
              ClockLib:
                :path: "../node_modules/clock-lib"

            COCOAPODS: 1.16.2
        """)
        write("node_modules/cam-lib/package.json", """{"name":"cam-lib","version":"1.0.0"}""")
        write("node_modules/cam-lib/ios/Camera.swift", """
            import AVFoundation
            // AVCaptureDevice in a comment does not count
            final class Camera {
              let session = AVCaptureSession()
              let started = mach_absolute_time()
              let defaults = UserDefaults.standard
            }
        """)
        // A header only declaring the type is not a use.
        write("node_modules/cam-lib/ios/Contacts.h", "@class CNContactStore;")
        write("node_modules/clock-lib/package.json", """{"name":"clock-lib","version":"1.0.0"}""")
        write("node_modules/clock-lib/ios/Clock.m", "uint64_t now(void) { return mach_absolute_time(); }")
        write("node_modules/clock-lib/ios/PrivacyInfo.xcprivacy", plist("""
            <key>NSPrivacyAccessedAPITypes</key><array><dict>
            <key>NSPrivacyAccessedAPIType</key><string>NSPrivacyAccessedAPICategorySystemBootTime</string>
            <key>NSPrivacyAccessedAPITypeReasons</key><array><string>35F9.1</string></array></dict></array>
        """.trimIndent()))
    }

    fun testIosStoreChecks() {
        iosProject()
        val findings = StoreChecks.check(root)
        fun one(text: String) = findings.titled(text).singleOrNull() ?: fail("No single finding \"$text\" in:\n" + findings.joinToString("\n") { "${it.severity} ${it.title}" }) as Nothing

        assertEquals(Severity.ERROR, one("Template bundle identifier").severity)
        assertEquals(Severity.WARNING, one("Info.plist says 1.0, the Xcode target says 2.0").severity)
        assertEquals("the build number comes from the build settings", Severity.OK, one("Version 1.0, build 7").severity)
        assertEquals(Severity.ERROR, one("App icon has transparent pixels").severity)
        assertEquals(Severity.ERROR, one("Launch screen LaunchScreen.storyboard is missing").severity)
        assertEquals(Severity.ERROR, one("iPad: 2 of 4 orientations").severity)
        // Permission texts: the camera is used (generic text), contacts are not (the header does not count).
        val camera = one("NSCameraUsageDescription")
        assertEquals(Severity.WARNING, camera.severity)
        assertTrue(camera.title, camera.title.contains("too generic"))
        assertTrue(camera.detail, camera.detail.contains("cam-lib (Camera.swift:4"))
        assertEquals(Severity.WARNING, one("NSContactsUsageDescription is never used").severity)
        assertEquals(7, camera.line)
        // Privacy manifest: user defaults declared; boot time used by cam-lib without a reason, by clock-lib with its own.
        assertEquals(Severity.OK, one("User defaults: declared (CA92.1)").severity)
        val boot = one("System boot time used without a declared reason")
        assertEquals(Severity.ERROR, boot.severity)
        assertTrue(boot.detail, boot.detail.contains("cam-lib") && !boot.detail.contains("clock-lib"))
        assertTrue("nothing reads file timestamps", findings.titled("File timestamps").isEmpty())
        assertTrue(findings.titled("ITSAppUsesNonExemptEncryption").single().severity == Severity.INFO)
    }

    fun testMissingPermissionTextAndPrivacyManifest() {
        iosProject()
        File(root, "ios/App/PrivacyInfo.xcprivacy").delete()
        write("ios/App/Info.plist", plist("<key>CFBundleShortVersionString</key><string>1.0</string><key>CFBundleVersion</key><string>1</string><key>UILaunchScreen</key><dict/>"))
        val findings = StoreChecks.check(root)
        val missing = findings.titled("Missing NSCameraUsageDescription").single()
        assertEquals(Severity.ERROR, missing.severity)
        assertTrue(missing.detail, missing.detail.contains("ITMS-90683"))
        assertEquals(Severity.ERROR, findings.titled("No privacy manifest").single().severity)
        assertEquals(Severity.ERROR, findings.titled("User defaults used without a declared reason").single().severity)
        assertEquals(Severity.OK, findings.titled("Launch screen (UILaunchScreen").single().severity)
    }

    fun testSceneLifeCycle() {
        iosProject()
        fun scene(xcode: Int?) = StoreChecks.check(root, xcode).single { it.area == "App life cycle" }
        // No scene manifest, no scene delegate: Xcode 27 builds an app that won't launch.
        val missing = scene(27)
        assertEquals(Severity.ERROR, missing.severity)
        assertEquals("Built with Xcode 27, the app won't launch: it doesn't use scenes", missing.title)
        assertTrue(missing.detail, missing.detail.contains("tn3187"))
        assertEquals(Severity.WARNING, scene(26).severity)
        assertEquals(Severity.WARNING, scene(null).severity)

        // An app delegate that hands out scene configurations has adopted it.
        write("ios/App/AppDelegate.swift", """
            func application(_ application: UIApplication, configurationForConnecting connectingSceneSession: UISceneSession, options: UIScene.ConnectionOptions) -> UISceneConfiguration {
              UISceneConfiguration(name: "Default", sessionRole: connectingSceneSession.role)
            }
        """)
        assertEquals("Scene-based life cycle (AppDelegate.swift implements configurationForConnecting)", scene(27).title)
        // One that only mentions it, in a comment or a string, has not.
        write("ios/App/AppDelegate.swift", """
            // TODO: func application(_ application: UIApplication, configurationForConnecting session: UISceneSession)
            /* func application(_ a: UIApplication, configurationForConnecting s: UISceneSession) {} */
            let accept = "*/*"; let note = "func application(configurationForConnecting"
        """)
        assertEquals(Severity.ERROR, scene(27).severity)
        File(root, "ios/App/AppDelegate.swift").delete()

        // Objective-C, after a string that would open a comment.
        write("ios/App/AppDelegate.mm", """
            static NSString *accept = @"image/*";
            - (UISceneConfiguration *)application:(UIApplication *)application
                configurationForConnectingSceneSession:(UISceneSession *)session
                options:(UISceneConnectionOptions *)options {
              return nil;
            }
        """)
        assertEquals("Scene-based life cycle (AppDelegate.mm implements configurationForConnecting)", scene(27).title)
        File(root, "ios/App/AppDelegate.mm").delete()

        // So has a scene manifest with a configuration; an empty one is not enough.
        val info = File(root, "ios/App/Info.plist")
        val base = info.readText()
        info.writeText(base.replace("</dict>\n</plist>", "<key>UIApplicationSceneManifest</key><dict><key>UIApplicationSupportsMultipleScenes</key><false/></dict>\n</dict>\n</plist>"))
        assertEquals(Severity.ERROR, scene(27).severity)
        info.writeText(base.replace("</dict>\n</plist>", """<key>UIApplicationSceneManifest</key><dict><key>UISceneConfigurations</key><dict>
            <key>UIWindowSceneSessionRoleApplication</key><array><dict/></array></dict></dict>
            </dict>
            </plist>""".trimIndent()))
        assertEquals("a configuration that says nothing", Severity.ERROR, scene(27).severity)
        info.writeText(base.replace("</dict>\n</plist>", """<key>UIApplicationSceneManifest</key><dict><key>UISceneConfigurations</key><dict>
            <key>UIWindowSceneSessionRoleApplication</key><array><dict><key>UISceneDelegateClassName</key><string>$(PRODUCT_MODULE_NAME).SceneDelegate</string></dict></array>
            </dict></dict>
            </dict>
            </plist>""".trimIndent()))
        assertEquals("Scene-based life cycle (UIApplicationSceneManifest in Info.plist)", scene(27).title)
    }

    fun testXcodeVersionIsRead() {
        // On a Mac with Xcode: its major version, as `xcodebuild -version` prints it ("Xcode 27.3").
        val major = kotlinx.coroutines.runBlocking { SceneLifecycle.xcodeMajor() } ?: return
        assertTrue("$major", major >= 15)
    }

    /** An app with an Android project and one camera library. */
    private fun androidProject() {
        write("package.json", """{"name":"app","dependencies":{"react-native":"0.88.1"}}""")
        write("android/app/src/main/AndroidManifest.xml", """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" xmlns:tools="http://schemas.android.com/tools">
              <uses-permission android:name="android.permission.CAMERA"/>
              <uses-permission android:name="android.permission.READ_CONTACTS"/>
              <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW"/>
              <uses-permission android:name="android.permission.WRITE_EXTERNAL_STORAGE"/>
              <uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION"/>
              <uses-permission android:name="android.permission.READ_PHONE_STATE" tools:node="remove"/>
              <application android:icon="@mipmap/ic_launcher" android:usesCleartextTraffic="true" android:networkSecurityConfig="@xml/network">
              </application>
            </manifest>
        """)
        write("android/app/src/main/res/xml/network.xml", """
            <network-security-config>
              <domain-config cleartextTrafficPermitted="true"><domain includeSubdomains="true">api.legacy.example</domain><domain>localhost</domain></domain-config>
            </network-security-config>
        """)
        write("android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml", "<adaptive-icon><background/><foreground/></adaptive-icon>")
        write("android/app/build.gradle", """
            android {
                defaultConfig {
                    applicationId "com.example.app"
                    targetSdkVersion 34
                    versionCode 3
                    versionName "1.1"
                }
                buildTypes {
                    debug {
                        signingConfig signingConfigs.debug
                    }
                    release {
                        signingConfig signingConfigs.debug
                        minifyEnabled false
                    }
                }
            }
        """)
        write("android/build/generated/autolinking/autolinking.json",
            """{"dependencies":{"cam-lib":{"name":"cam-lib","platforms":{"android":{"sourceDir":"${File(root, "node_modules/cam-lib/android").path}"}}}}}""")
        write("node_modules/cam-lib/android/src/main/AndroidManifest.xml", """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
              <uses-permission android:name="android.permission.CAMERA"/>
              <uses-permission android:name="android.permission.RECORD_AUDIO"/>
              <uses-permission android:name="android.permission.READ_PHONE_STATE"/>
            </manifest>
        """)
        write("node_modules/cam-lib/android/src/main/java/cam/Camera.kt", "import android.hardware.camera2.CameraManager\nclass Camera")
    }

    fun testAndroidStoreChecks() {
        androidProject()
        val findings = StoreChecks.check(root)
        fun one(text: String) = findings.titled(text).singleOrNull() ?: fail("No single finding \"$text\" in:\n" + findings.joinToString("\n") { "${it.severity} ${it.title}" }) as Nothing
        assertEquals(Severity.ERROR, one("Template package name").severity)
        assertEquals(Severity.ERROR, one("Targets API 34").severity)
        val signing = one("signed with the debug key")
        assertEquals(Severity.ERROR, signing.severity)
        assertEquals(13, signing.line)
        assertEquals("added by the library", Severity.OK, findings.single { it.title == "CAMERA" }.severity)
        assertEquals(Severity.WARNING, one("READ_CONTACTS is never used").severity)
        assertEquals(3, one("READ_CONTACTS is never used").line)
        assertEquals(Severity.WARNING, one("SYSTEM_ALERT_WINDOW in release builds").severity)
        assertEquals(Severity.WARNING, one("WRITE_EXTERNAL_STORAGE").severity)
        assertEquals(Severity.WARNING, one("ACCESS_BACKGROUND_LOCATION needs a Play Console declaration").severity)
        assertEquals(Severity.INFO, one("RECORD_AUDIO added by cam-lib").severity)
        assertTrue("removed by the app", findings.titled("READ_PHONE_STATE").isEmpty())
        assertEquals(Severity.INFO, one("Adaptive icon without a monochrome layer").severity)
        assertEquals(Severity.OK, one("Version 1.1, versionCode 3").severity)
    }

    fun testVersionsOfBothPlatformsAndAppJson() {
        iosProject()
        androidProject()
        write("package.json", """{"name":"app","dependencies":{"expo":"58.0.0","react-native":"0.88.1"}}""")
        write("app.json", """{"expo":{"name":"app","version":"1.2.0","android":{"versionCode":4}}}""")
        val findings = StoreChecks.check(root)
        assertEquals(Severity.WARNING, findings.titled("iOS is 1.0, Android is 1.1").single().severity)
        assertEquals(Severity.WARNING, findings.titled("app.json says 1.2.0, the Android project says 1.1").single().severity)
        assertEquals(Severity.WARNING, findings.titled("app.json's versionCode 4, the Android project's 3").single().severity)
        write("eas.json", """{"cli":{"appVersionSource":"remote"}}""")
        val remote = StoreChecks.check(root)
        assertTrue("EAS sets them", remote.titled("app.json says").isEmpty())
        assertEquals(Severity.INFO, remote.titled("EAS manages the version numbers").single().severity)
        assertEquals("EAS signs store builds", Severity.WARNING, remote.titled("signed with the debug key").single().severity)
    }

    fun testWeakPermissionTexts() {
        assertTrue(StoreChecks.weak("Allow $(PRODUCT_NAME) to access your camera"))
        assertTrue(StoreChecks.weak("Allow expoapp to detect your current motion activity"))
        assertTrue(StoreChecks.weak("TODO write this"))
        assertTrue(StoreChecks.weak("Camera"))
        assertFalse(StoreChecks.weak("Scans the QR code on your ticket at the gate."))
    }

    /* Security --------------------------------------------------------------------------------- */

    private fun jwt(payload: String): String {
        val e = Base64.getUrlEncoder().withoutPadding()
        return e.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." + e.encodeToString(payload.toByteArray()) + ".c2lnbmF0dXJlc2lnbmF0dXJl"
    }

    fun testSecretsAreFoundAndShortened() {
        val service = jwt("""{"role":"service_role","iss":"supabase"}""")
        val anon = jwt("""{"role":"anon","iss":"supabase"}""")
        val text = """
            const aws = "AKIAIOSFODNN7EXAMPLE";
            const stripe = "sk_live_51HxYzAbCdEfGhIjKlMnOp";
            const publishable = "pk_live_51HxYzAbCdEfGhIjKlMnOp";
            const maps = "AIzaSyA-1234567890abcdefghijklmnopqrstu";
            const supabase = "$service";
            const anon = "$anon";
            const config = { password: "hunter2hunter2!" , apiSecret: "your_api_secret" };
        """
        val hits = SecurityChecks.findSecrets(text).map { it.pattern.name to it.pattern.severity }
        assertEquals(listOf(
            "AWS access key" to Severity.ERROR,
            "Stripe secret key" to Severity.ERROR,
            "Google API key" to Severity.WARNING,
            "Supabase service role key" to Severity.ERROR,
            "JSON Web Token" to Severity.WARNING,
            "Hard-coded secret" to Severity.WARNING,
        ), hits)
        assertEquals("sk_liv…Op", SecurityChecks.redact("sk_live_51HxYzAbCdEfGhIjKlMnOp"))
    }

    fun testProjectSecurityChecks() {
        iosProject()
        androidProject()
        write("package.json", """{"name":"app","dependencies":{"expo":"58.0.0"}}""")
        write(".env", """
            EXPO_PUBLIC_API_URL=https://api.example.com
            EXPO_PUBLIC_STRIPE_SECRET=sk_live_51HxYzAbCdEfGhIjKlMnOp
            SERVER_ONLY_SECRET=sk_live_51HxYzAbCdEfGhIjKlMnOp
        """)
        write("src/api.ts", """
            export const base = "http://api.legacy.example/v1";
            export const dev = "http://localhost:3000";
            export const lan = "http://192.168.1.20:8080";
            const key = "AKIAIOSFODNN7EXAMPLE";
        """)
        val findings = SecurityChecks.projectChecks(root)
        fun one(text: String) = findings.titled(text).singleOrNull() ?: fail("No single finding \"$text\" in:\n" + findings.joinToString("\n") { "${it.severity} ${it.title}" }) as Nothing
        val env = one("EXPO_PUBLIC_STRIPE_SECRET in .env ships in the app")
        assertEquals(Severity.ERROR, env.severity)
        assertEquals(2, env.line)
        assertTrue("server-side values do not ship", findings.titled("SERVER_ONLY_SECRET").isEmpty())
        assertEquals(4, one("AWS access key in api.ts").line)
        assertEquals(Severity.WARNING, one("http://api.legacy.example in api.ts").severity)
        assertEquals(Severity.INFO, one("http://192.168.1.20 in api.ts").severity)
        assertTrue(findings.titled("localhost").isEmpty())
        assertEquals(Severity.WARNING, one("App Transport Security is off").severity)
        assertEquals(Severity.WARNING, one("Release builds allow plain HTTP (usesCleartextTraffic)").severity)
        assertEquals(Severity.WARNING, one("Plain HTTP allowed for api.legacy.example").severity)
        assertEquals("backups on by default", Severity.INFO, one("Backups include the app's data").severity)
    }

    fun testBundleSecretsPointAtTheirSource() {
        val app = write("src/keys.ts", "// keys\nexport const k = 'AKIAIOSFODNN7EXAMPLE';\n")
        val bundle = "__d(function(){},0);\nvar k=\"AKIAIOSFODNN7EXAMPLE\";\nvar s=\"sk_live_51HxYzAbCdEfGhIjKlMnOp\";"
        // Line 2 of the bundle comes from line 2 of src/keys.ts; line 3 from a library.
        val map = """{"version":3,"sources":["${app.path}","${root.path}/node_modules/pay-lib/index.js"],"names":[],"mappings":";AACA;ACDA"}"""
        val findings = SecurityChecks.bundleSecrets(bundle, map, root)
        val aws = findings.single { it.title.startsWith("AWS access key") }
        assertEquals(Severity.ERROR, aws.severity)
        assertEquals(app.canonicalPath, aws.file?.canonicalPath)
        assertEquals(2, aws.line)
        val stripe = findings.single { it.title.startsWith("Stripe") }
        assertEquals("in a library: worth a look, not certain", Severity.WARNING, stripe.severity)
        assertTrue(stripe.title, stripe.title.contains("(pay-lib)"))
        assertEquals(Severity.OK, SecurityChecks.bundleSecrets("var a=1;", null, null).single().severity)
    }

    fun testTokensInStorageAndPlainTraffic() {
        val token = jwt("""{"sub":"42"}""")
        val contents = StorageService.Contents(listOf(
            StorageService.Store("asyncStorage", null, "Async Storage", listOf(
                StorageService.Entry("auth", token, "string"),
                StorageService.Entry("theme", "dark", "string"),
                StorageService.Entry("cache", "x9Fq2LmZ8vR4tY7wK1pN6sD3hJ5gB0cA", "string"),
            )),
            StorageService.Store("mmkv", "settings", "MMKV · settings", listOf(StorageService.Entry("onboarded", "true", "boolean"))),
            StorageService.Store("secureStore", null, "SecureStore", listOf(StorageService.Entry("refreshToken", token, "string"))),
        ), emptyList())
        val storage = SecurityChecks.storage(contents)
        assertEquals(listOf("\"auth\" in Async Storage looks like a token", "\"cache\" in Async Storage looks like a token"), storage.filter { it.severity == Severity.WARNING }.map { it.title })
        assertEquals(Severity.OK, storage.single { it.title.startsWith("MMKV") }.severity)
        assertTrue("SecureStore is the right place", storage.none { "refreshToken" in it.title })
        assertFalse(SecurityChecks.looksRandom("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa1"))

        val requests = listOf(
            NetworkRequest("1", "http://api.legacy.example/v1/items", "GET"),
            NetworkRequest("2", "http://api.legacy.example/v1/cart", "POST"),
            NetworkRequest("3", "https://api.example.com/v1", "GET"),
            NetworkRequest("4", "http://localhost:8081/symbolicate", "POST"),
            NetworkRequest("5", "http://192.168.1.20:8081/status", "GET"),
        )
        val traffic = SecurityChecks.traffic(requests, setOf("192.168.1.20"))
        assertEquals("2 plain HTTP request(s) to api.legacy.example", traffic.single().title)
        assertEquals(Severity.WARNING, traffic.single().severity)
        assertEquals(Severity.OK, SecurityChecks.traffic(requests.drop(2), setOf("192.168.1.20")).single().severity)
    }

    /* App size --------------------------------------------------------------------------------- */

    private val hermes = byteArrayOf(0xC6.toByte(), 0x1F, 0xBC.toByte(), 0x03, 0xC1.toByte(), 0x03, 0x19, 0x1F) + ByteArray(5000) { (it % 7).toByte() }

    private fun zip(name: String, files: Map<String, ByteArray>): File {
        val file = File(root, name)
        ZipOutputStream(file.outputStream()).use { z -> files.forEach { (path, bytes) -> z.putNextEntry(ZipEntry(path)); z.write(bytes); z.closeEntry() } }
        return file
    }

    private fun random(n: Int) = ByteArray(n).also { java.util.Random(n.toLong()).nextBytes(it) }

    fun testApkAndAabBreakdown() {
        val apk = zip("app-release.apk", mapOf(
            "classes.dex" to random(40_000),
            "lib/arm64-v8a/libreactnative.so" to random(100_000),
            "lib/x86_64/libreactnative.so" to random(90_000),
            "assets/index.android.bundle" to hermes,
            "assets/fonts/Inter.ttf" to random(3_000),
            "res/drawable-xxhdpi-v4/hero.png" to random(400_000),
            "resources.arsc" to random(2_000),
            "META-INF/CERT.RSA" to random(500),
        ))
        val report = AppSize.analyze(apk)
        assertEquals(AppSize.Kind.APK, report.kind)
        assertEquals(listOf("Resources", "Native libraries (arm64-v8a)", "Native libraries (x86_64)", "Code (dex)"), report.categories.take(4).map { it.name })
        assertEquals("arm64-v8a, x86_64", report.facts.toMap()["ABIs"])
        assertEquals("Hermes bytecode", report.facts.toMap()["JavaScript"])
        assertTrue(report.notes.joinToString(), report.notes.any { it.contains("2 ABIs") && it.contains("arm64-v8a phone") })
        assertTrue(report.notes.any { it.contains("hero.png") })
        assertEquals(apk.length() > report.compressed, true)

        val aab = zip("app-release.aab", mapOf(
            "base/dex/classes.dex" to random(40_000),
            "base/lib/arm64-v8a/libreactnative.so" to random(100_000),
            "base/lib/x86_64/libreactnative.so" to random(90_000),
            "base/assets/index.android.bundle" to "var plain = 'javascript';".toByteArray(),
            "base/manifest/AndroidManifest.xml" to random(1_000),
            "BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map" to random(50_000),
            "BundleConfig.pb" to random(100),
        ))
        val bundle = AppSize.analyze(aab)
        val metadata = bundle.categories.single { it.name == "Bundle metadata (not downloaded)" }
        val x86 = bundle.categories.single { it.name == "Native libraries (x86_64)" }
        assertEquals(bundle.compressed - metadata.compressed - x86.compressed, bundle.download)
        assertTrue(bundle.notes.any { it.contains("plain JavaScript") })
    }

    fun testIpaBreakdown() {
        // A thin arm64 Mach-O header.
        val executable = byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(), 0x0C, 0, 0, 0x01) + random(60_000)
        val info = plist("<key>CFBundleExecutable</key><string>Shop</string><key>CFBundleShortVersionString</key><string>2.1</string><key>CFBundleVersion</key><string>9</string><key>DTPlatformName</key><string>iphoneos</string>").toByteArray()
        val ipa = zip("Shop.ipa", mapOf(
            "Payload/Shop.app/Shop" to executable,
            "Payload/Shop.app/Info.plist" to info,
            "Payload/Shop.app/main.jsbundle" to hermes,
            "Payload/Shop.app/Frameworks/hermesvm.framework/hermesvm" to random(80_000),
            "Payload/Shop.app/Frameworks/hermesvm.framework/Info.plist" to random(500),
            "Payload/Shop.app/Assets.car" to random(20_000),
            "Payload/Shop.app/assets/src/images/logo.png" to random(1_000),
            "Payload/Shop.app/RNCAsyncStorage_resources.bundle/PrivacyInfo.xcprivacy" to random(300),
            "Payload/Shop.app/fr.lproj/InfoPlist.strings" to random(200),
            "Payload/Shop.app/_CodeSignature/CodeResources" to random(3_000),
            "SwiftSupport/iphoneos/libswiftCore.dylib" to random(30_000),
        ))
        val report = AppSize.analyze(ipa)
        val names = report.categories.map { it.name }
        assertEquals("Frameworks", names.first())
        assertEquals(listOf("Frameworks/hermesvm.framework"), report.categories.first().items.map { it.path })
        assertTrue(names.containsAll(listOf("Executable", "JavaScript bundle", "Asset catalog", "Assets", "Resource bundles", "Localizations", "Signature", "Swift support (not downloaded)")))
        val facts = report.facts.toMap()
        assertEquals("2.1 (9)", facts["Version"])
        assertEquals("arm64", facts["Architectures"])
        assertEquals("Hermes bytecode", facts["JavaScript"])
        val swift = report.categories.single { it.name.startsWith("Swift support") }
        assertEquals("not counted in the app's size", report.categories.sumOf { it.compressed } - swift.compressed, report.compressed)
    }

    fun testAppFolderIsMeasuredByDeflating() {
        val app = File(root, "Shop.app").apply { mkdirs() }
        File(app, "Info.plist").writeText(plist("<key>CFBundleExecutable</key><string>Shop</string><key>DTPlatformName</key><string>iphonesimulator</string>"))
        File(app, "Shop").writeBytes(ByteArray(100_000))
        File(app, "Shop.debug.dylib").writeBytes(random(10_000))
        val report = AppSize.analyze(app)
        val exe = report.categories.single { it.name == "Executable" }
        assertEquals(100_000L, exe.raw)
        assertTrue("zeros compress well: ${exe.compressed}", exe.compressed < 1_000)
        assertTrue(report.notes.any { it.startsWith("A simulator build") })
        assertTrue(report.notes.any { it.startsWith("A debug build") })
        assertTrue(report.notes.any { it.startsWith("No JavaScript bundle") })
    }
}
