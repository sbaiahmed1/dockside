package dev.dockside.release

import dev.dockside.release.Finding.Platform
import dev.dockside.release.Finding.Severity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import javax.imageio.ImageIO

/**
 * What App Store Connect and Google Play check when a build is submitted, read from the project:
 * the iOS privacy manifest and the APIs that need a reason in it, permission texts and the code that
 * needs them, icons and launch screens, version numbers, and Android permissions that no linked code
 * uses. Everything is read locally; nothing is sent anywhere.
 */
object StoreChecks {
    /** An iOS permission: the Info.plist keys that explain it (any one), and the APIs that need it. */
    data class IosPermission(val keys: List<String>, val what: String, val api: Regex)

    val IOS_PERMISSIONS = listOf(
        IosPermission(listOf("NSCameraUsageDescription"), "the camera",
            Regex("""\bAVCaptureDevice\b|\bAVCaptureSession\b|UIImagePickerControllerSourceTypeCamera|sourceType\s*=\s*\.camera\b|\bVNDocumentCameraViewController\b|\bDataScannerViewController\b""")),
        IosPermission(listOf("NSMicrophoneUsageDescription"), "the microphone",
            Regex("""requestRecordPermission|\bAVAudioRecorder\b|AVAudioSessionCategory(PlayAnd)?Record\b|\.playAndRecord\b|AVMediaTypeAudio\b|for:\s*\.audio\b|\.inputNode\b""")),
        IosPermission(listOf("NSPhotoLibraryUsageDescription"), "the photo library",
            Regex("""PHPhotoLibrary[\s.]+(requestAuthorization|authorizationStatus)|PHAsset[\s.]+fetchAssets|\bPHAssetCollection\b|\bALAssetsLibrary\b|UIImagePickerControllerSourceTypePhotoLibrary|sourceType\s*=\s*\.photoLibrary\b""")),
        IosPermission(listOf("NSPhotoLibraryAddUsageDescription", "NSPhotoLibraryUsageDescription"), "adding to the photo library",
            Regex("""UIImageWriteToSavedPhotosAlbum|UISaveVideoAtPathToSavedPhotosAlbum|\bPHAssetChangeRequest\b|\bPHAssetCreationRequest\b""")),
        IosPermission(listOf("NSLocationWhenInUseUsageDescription"), "the location",
            Regex("""requestWhenInUseAuthorization|\bCLLocationManager\b""")),
        IosPermission(listOf("NSLocationAlwaysAndWhenInUseUsageDescription"), "the location in the background",
            // expo-location builds the selector's name from parts ("request" + "AlwaysAuthorization").
            Regex("""requestAlwaysAuthorization|"AlwaysAuthorization"""")),
        IosPermission(listOf("NSContactsUsageDescription"), "the contacts", Regex("""\bCNContactStore\b|\bABAddressBook\w*""")),
        IosPermission(listOf("NSCalendarsFullAccessUsageDescription", "NSCalendarsUsageDescription", "NSCalendarsWriteOnlyAccessUsageDescription"), "the calendars",
            Regex("""requestFullAccessToEvents|requestWriteOnlyAccessToEvents|EKEntityTypeEvent\b|toEntityType:\s*\.event\b|EKEntityMaskEvent""")),
        IosPermission(listOf("NSRemindersFullAccessUsageDescription", "NSRemindersUsageDescription"), "the reminders",
            Regex("""requestFullAccessToReminders|EKEntityTypeReminder\b|toEntityType:\s*\.reminder\b""")),
        IosPermission(listOf("NSFaceIDUsageDescription"), "Face ID",
            Regex("""LAPolicyDeviceOwnerAuthenticationWithBiometrics|\.deviceOwnerAuthenticationWithBiometrics\b|\bevaluatePolicy\b""")),
        IosPermission(listOf("NSBluetoothAlwaysUsageDescription"), "Bluetooth", Regex("""\bCBCentralManager\b|\bCBPeripheralManager\b""")),
        IosPermission(listOf("NSMotionUsageDescription"), "motion and fitness activity",
            Regex("""\bCMMotionActivityManager\b|\bCMPedometer\b|\bCMAltimeter\b|\bCMHeadphoneMotionManager\b""")),
        IosPermission(listOf("NSSpeechRecognitionUsageDescription"), "speech recognition", Regex("""\bSFSpeechRecognizer\b""")),
        IosPermission(listOf("NSUserTrackingUsageDescription"), "tracking (App Tracking Transparency)", Regex("""\bATTrackingManager\b""")),
        IosPermission(listOf("NSHealthShareUsageDescription", "NSHealthUpdateUsageDescription"), "Health data", Regex("""\bHKHealthStore\b""")),
        IosPermission(listOf("NSAppleMusicUsageDescription"), "the media library", Regex("""\bMPMediaLibrary\b|\bMPMediaQuery\b""")),
        IosPermission(listOf("NSSiriUsageDescription"), "Siri", Regex("""requestSiriAuthorization""")),
        IosPermission(listOf("NSHomeKitUsageDescription"), "HomeKit", Regex("""\bHMHomeManager\b""")),
        IosPermission(listOf("NSNearbyInteractionUsageDescription"), "Nearby Interaction", Regex("""\bNISession\b""")),
    )

    /** A required-reason API category of the privacy manifest, and the reason most apps give. */
    data class ReasonCategory(val type: String, val label: String, val api: Regex, val usualReason: String)

    val REQUIRED_REASON_APIS = listOf(
        ReasonCategory("NSPrivacyAccessedAPICategoryUserDefaults", "User defaults", Regex("""\bNSUserDefaults\b|\bUserDefaults\b"""), "CA92.1"),
        ReasonCategory("NSPrivacyAccessedAPICategoryFileTimestamp", "File timestamps",
            Regex("""NSFileCreationDate|NSFileModificationDate|NSURLCreationDateKey|NSURLContentModificationDateKey|NSURLContentAccessDateKey|NSURLAttributeModificationDateKey|\bcreationDateKey\b|\bcontentModificationDateKey\b|\bfileModificationDate\b|\bgetattrlist(bulk|at)?\s*\(|\bfgetattrlist\s*\(|\b[fl]?stat\s*\(|\bfstatat\s*\("""), "C617.1"),
        ReasonCategory("NSPrivacyAccessedAPICategorySystemBootTime", "System boot time", Regex("""\bsystemUptime\b|\bmach_absolute_time\s*\("""), "35F9.1"),
        ReasonCategory("NSPrivacyAccessedAPICategoryDiskSpace", "Disk space",
            Regex("""NSFileSystemFreeSize|NSFileSystemSize|NSURLVolumeAvailableCapacity\w*Key|NSURLVolumeTotalCapacityKey|\bvolumeAvailableCapacity\w*|\bvolumeTotalCapacityKey\b|\.systemFreeSize\b|\bstatv?fs\s*\(|\bfstatv?fs\s*\("""), "E174.1"),
        ReasonCategory("NSPrivacyAccessedAPICategoryActiveKeyboards", "Active keyboards", Regex("""\bactiveInputModes\b"""), "54BD.1"),
    )

    /** Android permissions and the APIs that need them (permissions not listed here are not judged). */
    val ANDROID_PERMISSION_APIS: Map<String, Regex> = mapOf(
        "CAMERA" to Regex("""android\.hardware\.camera2|\bCameraManager\b|androidx\.camera\.|android\.hardware\.Camera\b|ACTION_IMAGE_CAPTURE|ACTION_VIDEO_CAPTURE"""),
        "RECORD_AUDIO" to Regex("""\bAudioRecord\b|\bMediaRecorder\b|\bSpeechRecognizer\b|AudioSource\.MIC"""),
        "ACCESS_FINE_LOCATION" to Regex("""\bLocationManager\b|FusedLocationProviderClient|LocationServices\.|requestLocationUpdates"""),
        "ACCESS_COARSE_LOCATION" to Regex("""\bLocationManager\b|FusedLocationProviderClient|LocationServices\.|requestLocationUpdates"""),
        "ACCESS_BACKGROUND_LOCATION" to Regex("""ACCESS_BACKGROUND_LOCATION|GeofencingClient|FOREGROUND_SERVICE_TYPE_LOCATION"""),
        "READ_CONTACTS" to Regex("""ContactsContract"""),
        "WRITE_CONTACTS" to Regex("""ContactsContract"""),
        "READ_CALENDAR" to Regex("""CalendarContract"""),
        "WRITE_CALENDAR" to Regex("""CalendarContract"""),
        "READ_EXTERNAL_STORAGE" to Regex("""Environment\.getExternalStorage(Public)?Directory|MediaStore\.(Images|Video|Audio|Files|MediaColumns)"""),
        "WRITE_EXTERNAL_STORAGE" to Regex("""Environment\.getExternalStorage(Public)?Directory|MediaStore\.(Images|Video|Audio|Files|MediaColumns)"""),
        "READ_MEDIA_IMAGES" to Regex("""MediaStore\.(Images|Files)"""),
        "READ_MEDIA_VIDEO" to Regex("""MediaStore\.(Video|Files)"""),
        "READ_MEDIA_AUDIO" to Regex("""MediaStore\.(Audio|Files)"""),
        "POST_NOTIFICATIONS" to Regex("""NotificationManagerCompat|NotificationCompat|\bNotificationManager\b"""),
        "USE_BIOMETRIC" to Regex("""\bBiometricPrompt\b|\bBiometricManager\b"""),
        "USE_FINGERPRINT" to Regex("""\bFingerprintManager\w*\b|\bBiometricPrompt\b"""),
        "VIBRATE" to Regex("""\bVibrator\b|\bVibratorManager\b|\bVibrationEffect\b"""),
        "BLUETOOTH" to Regex("""\bBluetoothAdapter\b|\bBluetoothLeScanner\b|\bBluetoothManager\b"""),
        "BLUETOOTH_ADMIN" to Regex("""\bBluetoothAdapter\b|\bBluetoothLeScanner\b|\bBluetoothManager\b"""),
        "BLUETOOTH_SCAN" to Regex("""\bBluetoothLeScanner\b|startDiscovery|\bBluetoothManager\b"""),
        "BLUETOOTH_CONNECT" to Regex("""\bBluetoothDevice\b|\bBluetoothGatt\b|\bBluetoothManager\b"""),
        "READ_PHONE_STATE" to Regex("""\bTelephonyManager\b"""),
        "SYSTEM_ALERT_WINDOW" to Regex("""TYPE_APPLICATION_OVERLAY|canDrawOverlays|ACTION_MANAGE_OVERLAY_PERMISSION"""),
        "ACCESS_NETWORK_STATE" to Regex("""\bConnectivityManager\b|\bNetworkCapabilities\b"""),
        "ACCESS_WIFI_STATE" to Regex("""\bWifiManager\b"""),
        "RECEIVE_BOOT_COMPLETED" to Regex("""BOOT_COMPLETED"""),
        "WAKE_LOCK" to Regex("""\bPowerManager\b|\bWakeLock\b"""),
        "FOREGROUND_SERVICE" to Regex("""\bstartForeground(Service)?\s*\("""),
        "SCHEDULE_EXACT_ALARM" to Regex("""\bsetExact\w*\s*\(|\bsetAlarmClock\s*\("""),
    )

    /** Permissions Google Play only allows with a declaration in the Play Console. */
    val PLAY_DECLARATION = setOf(
        "ACCESS_BACKGROUND_LOCATION", "READ_SMS", "SEND_SMS", "RECEIVE_SMS", "RECEIVE_MMS", "READ_CALL_LOG", "WRITE_CALL_LOG", "PROCESS_OUTGOING_CALLS",
        "MANAGE_EXTERNAL_STORAGE", "QUERY_ALL_PACKAGES", "REQUEST_INSTALL_PACKAGES", "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "USE_EXACT_ALARM",
        "USE_FULL_SCREEN_INTENT", "BIND_ACCESSIBILITY_SERVICE",
    )

    /** Permissions users are asked for (worth knowing when a library adds one). */
    val DANGEROUS = setOf(
        "CAMERA", "RECORD_AUDIO", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "ACCESS_BACKGROUND_LOCATION", "READ_CONTACTS", "WRITE_CONTACTS",
        "READ_CALENDAR", "WRITE_CALENDAR", "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO",
        "READ_PHONE_STATE", "BODY_SENSORS", "ACTIVITY_RECOGNITION", "READ_SMS", "SEND_SMS", "READ_CALL_LOG",
    )

    /** Google Play's minimum target SDK for new apps and updates (Android 16, since 31 August 2026). */
    const val PLAY_TARGET_SDK = 36

    /** Bundle ids and packages that templates use and that no one can publish under. */
    val PLACEHOLDER_IDS = listOf("com.example", "com.anonymous", "org.reactjs.native.example", "com.helloworld", "com.yourcompany", "com.mycompany", "host.exp.exponent")

    /** SDKs that collect data (analytics, crash reporting): the privacy manifest and the store's privacy labels must say so. */
    val DATA_COLLECTING_SDKS = listOf(
        "@sentry/react-native", "sentry-expo", "@react-native-firebase/analytics", "@react-native-firebase/crashlytics", "@amplitude/analytics-react-native",
        "@segment/analytics-react-native", "mixpanel-react-native", "posthog-react-native", "@bugsnag/react-native", "@datadog/mobile-react-native",
        "react-native-appsflyer", "react-native-branch", "react-native-fbsdk-next", "@microsoft/react-native-clarity", "@braze/react-native-sdk",
    )

    /** [xcodeMajor]: the selected Xcode's major version, which decides whether a missing scene life cycle stops the app. */
    fun check(root: File, xcodeMajor: Int? = null): List<Finding> {
        val app = AppFiles(root)
        val out = mutableListOf<Finding>()
        if (app.hasIos) out += ios(app) + SceneLifecycle.finding(app, xcodeMajor) else if (app.isExpo) out += Finding(Severity.INFO, "Project", Platform.IOS, "No ios folder",
            "The app uses Continuous Native Generation: the iOS checks need the native project. Run `npx expo prebuild -p ios` to generate it (it can stay out of version control).")
        if (app.hasAndroid) out += android(app) else if (app.isExpo) out += Finding(Severity.INFO, "Project", Platform.ANDROID, "No android folder",
            "The app uses Continuous Native Generation: the Android checks need the native project. Run `npx expo prebuild -p android` to generate it.")
        out += shared(app)
        return out.sortedForDisplay()
    }

    /* iOS ------------------------------------------------------------------------------------- */

    fun ios(app: AppFiles): List<Finding> {
        val out = mutableListOf<Finding>()
        val plist = app.infoPlistFile
        fun plistLine(key: String) = Finding.lineOf(plist, "<key>$key</key>")
        val settings = app.buildSettings

        // Identity.
        val bundleId = settings["PRODUCT_BUNDLE_IDENTIFIER"]?.let(app::resolve)
        when {
            bundleId == null -> {}
            PLACEHOLDER_IDS.any { bundleId == it || bundleId.startsWith("$it.") } ->
                out += Finding(Severity.ERROR, "Identity", Platform.IOS, "Template bundle identifier: $bundleId",
                    "Register your own identifier (reverse domain, such as com.yourname.app) in App Store Connect and set it" + (if (app.isExpo) " in app.json (expo.ios.bundleIdentifier), then prebuild." else " in Xcode (Signing & Capabilities)."),
                    app.pbxproj, Finding.lineOf(app.pbxproj, "PRODUCT_BUNDLE_IDENTIFIER"))
            else -> out += Finding(Severity.OK, "Identity", Platform.IOS, "Bundle identifier $bundleId")
        }

        // Versions.
        val raw = app.infoPlist["CFBundleShortVersionString"] as? String
        val version = app.plistString("CFBundleShortVersionString")
        val build = app.plistString("CFBundleVersion")
        val versionFormat = Regex("""^\d+(\.\d+){0,2}$""")
        when {
            version == null || version.contains("$(") -> out += Finding(Severity.ERROR, "Versions", Platform.IOS, "No version (CFBundleShortVersionString)",
                "App Store Connect needs a version such as 1.0.0 in Info.plist or the target's MARKETING_VERSION.", plist, plistLine("CFBundleShortVersionString"))
            !versionFormat.matches(version) -> out += Finding(Severity.ERROR, "Versions", Platform.IOS, "Version \"$version\" is not up to three numbers",
                "App Store Connect accepts only one to three numbers separated by dots (1.2.3).", plist, plistLine("CFBundleShortVersionString"))
            else -> out += Finding(Severity.OK, "Versions", Platform.IOS, "Version $version, build ${build ?: "?"}")
        }
        if (build == null || build.contains("$(") || !versionFormat.matches(build)) {
            out += Finding(Severity.ERROR, "Versions", Platform.IOS, "Build number \"${build ?: ""}\" is not valid",
                "CFBundleVersion must be one to three numbers (such as 42), higher for each upload of the same version.", plist, plistLine("CFBundleVersion"))
        }
        val marketing = settings["MARKETING_VERSION"]
        if (raw != null && !raw.contains("$(") && marketing != null && marketing != raw) {
            out += Finding(Severity.WARNING, "Versions", Platform.IOS, "Info.plist says $raw, the Xcode target says $marketing",
                "Info.plist sets CFBundleShortVersionString to $raw directly, so the target's Version (MARKETING_VERSION = $marketing, shown in Xcode's General tab) is ignored. " +
                    "Use $(MARKETING_VERSION) in Info.plist, or keep both the same.", plist, plistLine("CFBundleShortVersionString"))
        }

        // App icon.
        val iconName = settings["ASSETCATALOG_COMPILER_APPICON_NAME"] ?: "AppIcon"
        val target = app.iosTarget
        val composer = target?.let { File(it, "$iconName.icon") }?.takeIf { it.isDirectory }
        val iconSet = target?.walkTopDown()?.maxDepth(3)?.firstOrNull { it.isDirectory && it.name == "$iconName.appiconset" }
        when {
            composer != null -> {
                val layers = File(composer, "Assets").listFiles()?.size ?: 0
                out += if (File(composer, "icon.json").isFile && layers > 0) Finding(Severity.OK, "Icons", Platform.IOS, "App icon: ${composer.name} (Icon Composer, $layers layers)")
                else Finding(Severity.ERROR, "Icons", Platform.IOS, "${composer.name} has no layers", "Open it in Icon Composer and add the icon's artwork.", File(composer, "icon.json"))
            }
            iconSet != null -> out += iconSetFindings(iconSet)
            else -> out += Finding(Severity.ERROR, "Icons", Platform.IOS, "No app icon \"$iconName\"",
                "The target's App Icon is $iconName, but there is no $iconName.appiconset or $iconName.icon: App Store Connect refuses a build without a 1024×1024 icon.", app.pbxproj, Finding.lineOf(app.pbxproj, "ASSETCATALOG_COMPILER_APPICON_NAME"))
        }

        // Launch screen.
        val storyboard = app.plistString("UILaunchStoryboardName")
        when {
            storyboard != null -> {
                val file = app.iosDir.walkTopDown().onEnter { it.name != "Pods" && it.name != "build" }.firstOrNull { it.isFile && it.name == "$storyboard.storyboard" }
                out += if (file != null) Finding(Severity.OK, "Launch screen", Platform.IOS, "Launch screen ${file.name}")
                else Finding(Severity.ERROR, "Launch screen", Platform.IOS, "Launch screen $storyboard.storyboard is missing", "Info.plist names a storyboard that is not in the project.", plist, plistLine("UILaunchStoryboardName"))
            }
            app.infoPlist["UILaunchScreen"] != null -> out += Finding(Severity.OK, "Launch screen", Platform.IOS, "Launch screen (UILaunchScreen in Info.plist)")
            else -> out += Finding(Severity.ERROR, "Launch screen", Platform.IOS, "No launch screen",
                "Apps must have a launch storyboard (UILaunchStoryboardName) or a UILaunchScreen dictionary; without one the app runs letterboxed and App Store Connect refuses it.", plist)
        }

        // iPad multitasking needs every orientation, or full screen.
        val family = settings["TARGETED_DEVICE_FAMILY"] ?: "1"
        if ("2" in family.split(',').map { it.trim() } && app.infoPlist["UIRequiresFullScreen"] != true) {
            @Suppress("UNCHECKED_CAST")
            val orientations = (app.infoPlist["UISupportedInterfaceOrientations~ipad"] ?: app.infoPlist["UISupportedInterfaceOrientations"]) as? List<String>
            if (orientations != null && orientations.size < 4) {
                out += Finding(Severity.ERROR, "Device support", Platform.IOS, "iPad: ${orientations.size} of 4 orientations",
                    "An iPad app that supports multitasking must support all four orientations (ITMS-90474). Add the missing ones, or set UIRequiresFullScreen.", plist, plistLine("UISupportedInterfaceOrientations"))
            }
        }

        // Export compliance.
        if (app.infoPlist["ITSAppUsesNonExemptEncryption"] == null) {
            out += Finding(Severity.INFO, "Export compliance", Platform.IOS, "ITSAppUsesNonExemptEncryption is not set",
                "App Store Connect asks about encryption for every build. If the app only uses HTTPS and the system's encryption, set it to NO" +
                    (if (app.isExpo) " (expo.ios.config.usesNonExemptEncryption: false in app.json)." else " in Info.plist."), plist)
        }

        val libraries = NativeCode.iosLibraries(app.root)
        out += permissionTexts(app, libraries)
        out += privacyManifest(app, libraries)
        return out
    }

    private fun iconSetFindings(set: File): List<Finding> {
        val contents = File(set, "Contents.json")
        val images = runCatching { dev.dockside.cdp.CdpClient.json.parseToJsonElement(contents.readText()) as JsonObject }.getOrNull()?.get("images") as? JsonArray
        val large = images?.mapNotNull { it as? JsonObject }?.firstOrNull { o ->
            val size = (o["size"] as? JsonPrimitive)?.contentOrNull
            val idiom = (o["idiom"] as? JsonPrimitive)?.contentOrNull
            size == "1024x1024" && (idiom == "ios-marketing" || idiom == "universal") && o["appearances"] == null
        }
        val name = (large?.get("filename") as? JsonPrimitive)?.contentOrNull
            ?: return listOf(Finding(Severity.ERROR, "Icons", Platform.IOS, "No 1024×1024 icon in ${set.name}", "App Store Connect needs the 1024×1024 App Store icon.", contents))
        val file = File(set, name)
        if (!file.isFile) return listOf(Finding(Severity.ERROR, "Icons", Platform.IOS, "${set.name}: $name is missing", "Contents.json names an image that is not there.", contents))
        return listOf(imageFinding(file, Platform.IOS, "App icon", needsOpaque = true, size = 1024))
    }

    /** An icon image's size and transparency (App Store icons may not have any). */
    fun imageFinding(file: File, platform: Platform, label: String, needsOpaque: Boolean, size: Int): Finding {
        val image = runCatching { ImageIO.read(file) }.getOrNull()
            ?: return Finding(Severity.WARNING, "Icons", platform, "$label: ${file.name} could not be read", "Not a PNG or JPEG Dockside can read.", file)
        if (image.width != image.height) return Finding(Severity.ERROR, "Icons", platform, "$label is not square (${image.width}×${image.height})", "Store icons must be square.", file)
        if (image.width < size) return Finding(Severity.ERROR, "Icons", platform, "$label is ${image.width}×${image.height}", "The stores need at least $size×$size.", file)
        if (needsOpaque && image.colorModel.hasAlpha()) {
            val transparent = (0 until image.height step 4).any { y -> (0 until image.width step 4).any { x -> (image.getRGB(x, y) ushr 24) < 255 } }
            if (transparent) return Finding(Severity.ERROR, "Icons", platform, "$label has transparent pixels", "The App Store icon may not be transparent: App Store Connect refuses it. Flatten it on a background color.", file)
            return Finding(Severity.WARNING, "Icons", platform, "$label has an alpha channel", "Every pixel is opaque, but App Store Connect may still refuse an icon with an alpha channel: export it without one.", file)
        }
        return Finding(Severity.OK, "Icons", platform, "$label ${image.width}×${image.height}")
    }

    /** Permission texts: needed by the linked code but missing, generic, or there but never used. */
    fun permissionTexts(app: AppFiles, libraries: List<NativeCode.Library>): List<Finding> {
        val out = mutableListOf<Finding>()
        val plist = app.infoPlistFile
        val hits = NativeCode.find(libraries, IOS_PERMISSIONS.associate { it.keys.first() to it.api }, ios = true)
        for (p in IOS_PERMISSIONS) {
            val used = hits[p.keys.first()].orEmpty()
            val key = p.keys.firstOrNull { app.infoPlist.containsKey(it) }
            val text = key?.let { app.plistString(it) }
            val evidence = used.take(3).joinToString("; ") { "${it.library} (${it.file.name}:${it.line}, ${it.match})" }
            val line = key?.let { Finding.lineOf(plist, "<key>$it</key>") } ?: 0
            when {
                used.isNotEmpty() && key == null -> out += Finding(Severity.ERROR, "Permission texts", Platform.IOS, "Missing ${p.keys.first()}",
                    "Linked code uses ${p.what}: $evidence. App Store Connect refuses a build that uses it without a text saying why (ITMS-90683)." +
                        (if (app.isExpo) " Add it with the library's config plugin or expo.ios.infoPlist in app.json." else ""), plist)
                used.isEmpty() && key != null -> out += Finding(Severity.WARNING, "Permission texts", Platform.IOS, "$key is never used",
                    "No linked code asks for ${p.what}, but Info.plist explains why it does: remove the text" +
                        (if (app.isExpo) " (and the app.json setting or plugin option that adds it)" else "") + ", or App Review may ask what it is for.", plist, line)
                key != null && weak(text) -> out += Finding(Severity.WARNING, "Permission texts", Platform.IOS, "$key: \"${text.orEmpty()}\" is too generic",
                    "App Review asks for a text that says why the app needs ${p.what} and what it does with it, in the app's own words (Guideline 5.1.1)." +
                        (if (used.isNotEmpty()) " Used by $evidence." else ""), plist, line)
                key != null -> out += Finding(Severity.OK, "Permission texts", Platform.IOS, "$key", "\"$text\" — used by $evidence.")
            }
        }
        return out
    }

    /** Whether a permission text says nothing about why: empty, a template's, or a placeholder. */
    fun weak(text: String?): Boolean {
        val t = text?.trim().orEmpty()
        if (t.length < 12) return true
        if (Regex("""(?i)\b(todo|lorem|fixme|tbd)\b""").containsMatchIn(t)) return true
        // Expo's defaults: "Allow $(PRODUCT_NAME) to access your camera".
        return Regex("""(?i)^allow \S+ to (access|use|detect|save)( your)? [\w ]+\.?$""").matches(t)
    }

    /** The privacy manifest: APIs that need a reason, tracking, data collected. */
    fun privacyManifest(app: AppFiles, libraries: List<NativeCode.Library>): List<Finding> {
        val out = mutableListOf<Finding>()
        val file = app.privacyManifestFile
        val manifest = file?.let(Plist::read)
        @Suppress("UNCHECKED_CAST")
        fun declared(m: Map<String, Any?>?): Map<String, List<String>> = (m?.get("NSPrivacyAccessedAPITypes") as? List<Map<String, Any?>>).orEmpty()
            .mapNotNull { d -> (d["NSPrivacyAccessedAPIType"] as? String)?.let { it to (d["NSPrivacyAccessedAPITypeReasons"] as? List<String>).orEmpty() } }.toMap()
        val appDeclared = declared(manifest)
        if (file == null) {
            out += Finding(Severity.ERROR, "Privacy manifest", Platform.IOS, "No privacy manifest (PrivacyInfo.xcprivacy)",
                "React Native and most libraries use APIs that need a declared reason; App Store Connect refuses builds without them (ITMS-91053)." +
                    (if (app.isExpo) " Expo writes one at prebuild; add entries with expo.ios.privacyManifests in app.json." else " Add PrivacyInfo.xcprivacy to the app target."), app.iosTarget)
        }
        // A library's own manifest covers what it declares.
        val ownDeclared = libraries.associate { lib -> lib.name to NativeCode.privacyManifests(lib).flatMap { declared(Plist.read(it)).keys }.toSet() }
        val hits = NativeCode.find(libraries, REQUIRED_REASON_APIS.associate { it.type to it.api }, ios = true)
        for (c in REQUIRED_REASON_APIS) {
            val users = hits[c.type].orEmpty()
            val uncovered = users.filter { c.type !in ownDeclared[it.library].orEmpty() && c.type !in appDeclared }
            val reasons = appDeclared[c.type]
            when {
                reasons != null && reasons.isEmpty() -> out += Finding(Severity.ERROR, "Privacy manifest", Platform.IOS, "${c.label}: no reason given",
                    "${c.type} is declared without a reason (NSPrivacyAccessedAPITypeReasons). Most apps use ${c.usualReason}.", file, Finding.lineOf(file, c.type))
                uncovered.isNotEmpty() -> out += Finding(Severity.ERROR, "Privacy manifest", Platform.IOS, "${c.label} used without a declared reason",
                    "Used by " + uncovered.take(4).joinToString("; ") { "${it.library} (${it.file.name}:${it.line}, ${it.match})" } +
                        ". Add ${c.type} with a reason (usually ${c.usualReason}) to the app's privacy manifest" +
                        (if (app.isExpo) " (expo.ios.privacyManifests in app.json)" else "") + ", or App Store Connect refuses the build (ITMS-91053).",
                    file ?: app.iosTarget, Finding.lineOf(file, "NSPrivacyAccessedAPITypes"))
                users.isNotEmpty() || reasons != null -> out += Finding(Severity.OK, "Privacy manifest", Platform.IOS,
                    "${c.label}: " + (reasons?.let { "declared (${it.joinToString()})" } ?: "declared by the libraries that use it"),
                    if (users.isEmpty()) "" else "Used by " + users.map { it.library }.distinct().joinToString())
            }
        }
        if (manifest != null) {
            @Suppress("UNCHECKED_CAST")
            val domains = (manifest["NSPrivacyTrackingDomains"] as? List<String>).orEmpty()
            if (manifest["NSPrivacyTracking"] == true && domains.isEmpty()) {
                out += Finding(Severity.WARNING, "Privacy manifest", Platform.IOS, "Tracking without tracking domains",
                    "NSPrivacyTracking is true: list the domains that track (NSPrivacyTrackingDomains), which iOS blocks until the user allows tracking.", file, Finding.lineOf(file, "NSPrivacyTracking"))
            }
            @Suppress("UNCHECKED_CAST")
            val collected = (manifest["NSPrivacyCollectedDataTypes"] as? List<Any?>).orEmpty()
            val deps = (app.packageJson?.get("dependencies") as? JsonObject)?.keys.orEmpty()
            val sdks = DATA_COLLECTING_SDKS.filter { it in deps }
            if (collected.isEmpty() && sdks.isNotEmpty()) {
                out += Finding(Severity.WARNING, "Privacy manifest", Platform.IOS, "Says no data is collected, but uses ${sdks.joinToString()}",
                    "NSPrivacyCollectedDataTypes is empty. Analytics and crash reporting collect data (crash data, device ids, usage): declare it here and in App Store Connect's privacy labels.", file, Finding.lineOf(file, "NSPrivacyCollectedDataTypes"))
            }
        }
        return out
    }

    /* Android ---------------------------------------------------------------------------------- */

    fun android(app: AppFiles): List<Finding> {
        val out = mutableListOf<Finding>()
        val gradle = app.gradleFile
        fun gradleLine(text: String) = Finding.lineOf(gradle, text)

        // Identity.
        val id = dev.dockside.project.AppIdentityResolver.parseApplicationId(app.gradle)
        if (id != null) {
            out += if (PLACEHOLDER_IDS.any { id == it || id.startsWith("$it.") }) Finding(Severity.ERROR, "Identity", Platform.ANDROID, "Template package name: $id",
                "Google Play refuses com.example and template packages, and the package can never change once published. Set your own" +
                    (if (app.isExpo) " in app.json (expo.android.package), then prebuild." else " applicationId in android/app/build.gradle."), gradle, gradleLine("applicationId"))
            else Finding(Severity.OK, "Identity", Platform.ANDROID, "Package $id")
        }

        // Versions.
        val code = app.gradleValue("versionCode")
        val name = app.gradleValue("versionName")
        val codeNumber = code?.toLongOrNull()
        when {
            code == null -> {}
            codeNumber == null -> out += Finding(Severity.INFO, "Versions", Platform.ANDROID, "versionCode is computed ($code)", "Dockside cannot read its value.", gradle, gradleLine("versionCode"))
            codeNumber < 1 || codeNumber > 2_100_000_000 -> out += Finding(Severity.ERROR, "Versions", Platform.ANDROID, "versionCode $code is out of range",
                "Google Play accepts 1 to 2100000000.", gradle, gradleLine("versionCode"))
            else -> out += Finding(Severity.OK, "Versions", Platform.ANDROID, "Version ${name ?: "?"}, versionCode $code", "Each upload to Google Play needs a higher versionCode.")
        }

        // Target SDK.
        app.androidSdk("target")?.let { (sdk, from) ->
            out += if (sdk < PLAY_TARGET_SDK) Finding(Severity.ERROR, "Target SDK", Platform.ANDROID, "Targets API $sdk",
                "Since 31 August 2026 Google Play accepts new apps and updates only when they target API $PLAY_TARGET_SDK (Android 16) or higher. Set from $from.", gradle, gradleLine("targetSdk"))
            else Finding(Severity.OK, "Target SDK", Platform.ANDROID, "Targets API $sdk", "From $from; Google Play asks for $PLAY_TARGET_SDK or higher.")
        }

        // Release signing.
        val release = block(app.gradle, Regex("""buildTypes\s*\{""")).let { types -> block(types, Regex("""(?<![\w.])(release|getByName\(\s*"release"\s*\))\s*\{""")) }
        if (Regex("""signingConfig\s*=?\s*signingConfigs\.(debug|getByName\(\s*"debug"\s*\))""").containsMatchIn(release)) {
            val eas = app.easJson != null
            out += Finding(if (eas) Severity.WARNING else Severity.ERROR, "Signing", Platform.ANDROID, "Release builds are signed with the debug key",
                (if (eas) "EAS Build signs with your upload key, but a release built here (Gradle, expo run) uses the public debug key. " else "Google Play refuses an app signed with the debug key. ") +
                    "Create an upload key and a release signing config (reactnative.dev/docs/signed-apk-android).", gradle, lineIn(app.gradle, Regex("""(?<![\w.])release\s*\{[^}]*?signingConfig"""), "signingConfig"))
        }

        out += androidIcons(app)
        out += androidPermissions(app)
        return out
    }

    /** The 1-based line of [word] in the first match of [around] in [text], or 0. */
    fun lineIn(text: String, around: Regex, word: String): Int {
        val m = around.find(text) ?: return 0
        val at = m.range.first + m.value.lastIndexOf(word).coerceAtLeast(0)
        return text.substring(0, at).count { it == '\n' } + 1
    }

    /** The body of the first `{ … }` block whose opening matches [start] (braces balanced), or "". */
    fun block(text: String, start: Regex): String {
        val m = start.find(text) ?: return ""
        var depth = 1
        var i = m.range.last + 1
        while (i < text.length && depth > 0) {
            when (text[i]) { '{' -> depth++; '}' -> depth-- }
            i++
        }
        return text.substring(m.range.last + 1, (i - 1).coerceAtLeast(m.range.last + 1))
    }

    private fun androidIcons(app: AppFiles): List<Finding> {
        val out = mutableListOf<Finding>()
        val res = File(app.androidDir, "app/src/main/res")
        val icon = app.applicationAttribute(app.manifest, "icon")
        val name = icon?.substringAfter("@mipmap/")?.takeIf { icon.startsWith("@mipmap/") }
        if (icon == null) {
            out += Finding(Severity.ERROR, "Icons", Platform.ANDROID, "No app icon", "The <application> element has no android:icon.", app.manifestFile, app.lineInManifest("<application"))
        } else if (name != null) {
            val densities = listOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")
            val missing = densities.filter { d -> File(res, "mipmap-$d").listFiles()?.none { it.nameWithoutExtension == name } != false }
            val adaptive = File(res, "mipmap-anydpi-v26/$name.xml").takeIf { it.isFile } ?: File(res, "mipmap-anydpi/$name.xml").takeIf { it.isFile }
            when {
                adaptive == null && missing.isNotEmpty() -> out += Finding(Severity.WARNING, "Icons", Platform.ANDROID, "Icon $name missing for ${missing.joinToString()}",
                    "Without an image for each density (or an adaptive icon), launchers scale another one and it looks blurred.", app.manifestFile, app.lineInManifest("android:icon"))
                adaptive == null -> out += Finding(Severity.WARNING, "Icons", Platform.ANDROID, "Icon $name is not adaptive",
                    "Android 8+ launchers crop icons into their own shape: add an adaptive icon (mipmap-anydpi-v26/$name.xml with a foreground and a background).", app.manifestFile, app.lineInManifest("android:icon"))
                !adaptive.readText().contains("<monochrome") -> out += Finding(Severity.INFO, "Icons", Platform.ANDROID, "Adaptive icon without a monochrome layer",
                    "Android 13+ shows themed icons in the user's colors only with a monochrome layer" + (if (app.isExpo) " (expo.android.adaptiveIcon.monochromeImage)." else "."), adaptive)
                else -> out += Finding(Severity.OK, "Icons", Platform.ANDROID, "Adaptive icon $name, with a monochrome layer")
            }
        }
        out += Finding(Severity.INFO, "Icons", Platform.ANDROID, "Google Play's 512×512 icon is uploaded separately",
            "The Play Console listing needs a 512×512 PNG (32-bit, up to 1 MB) and a 1024×500 feature graphic; they are not part of the app.")
        // Splash screen: Android 12+ always shows one; the core splash screen theme makes older versions match.
        val styles = File(res, "values/styles.xml").takeIf { it.isFile }?.readText().orEmpty()
        out += if (styles.contains("windowSplashScreenAnimatedIcon") || styles.contains("Theme.SplashScreen")) Finding(Severity.OK, "Launch screen", Platform.ANDROID, "Splash screen theme")
        else Finding(Severity.INFO, "Launch screen", Platform.ANDROID, "No splash screen theme",
            "Android 12+ shows the app icon on the window background while the app starts. Set windowSplashScreenBackground and windowSplashScreenAnimatedIcon (androidx.core:core-splashscreen) to choose them.", File(res, "values/styles.xml"))
        return out
    }

    /** Declared permissions no linked code needs, permissions libraries add, and those Play restricts. */
    fun androidPermissions(app: AppFiles): List<Finding> {
        val out = mutableListOf<Finding>()
        val declared = app.permissions(app.manifest)
        val removed = declared.filter { it.removed }.map { it.name }.toSet()
        val libraries = NativeCode.androidLibraries(app.root)
        val byLibrary = libraries.mapNotNull { lib -> NativeCode.androidManifest(lib)?.let { m -> lib.name to app.permissions(m.readText()).filter { !it.removed }.map { it.name } } }
        val hits = NativeCode.find(libraries, ANDROID_PERMISSION_APIS, ios = false)
        val js = jsUses(app.root)
        val target = app.androidSdk("target")?.first ?: PLAY_TARGET_SDK
        for (p in declared.filter { !it.removed }.distinctBy { it.name }) {
            val short = p.name.removePrefix("android.permission.")
            val addedBy = byLibrary.filter { (lib, perms) -> lib != "(app)" && p.name in perms }.map { it.first }
            val api = hits[short].orEmpty()
            val evidence = when {
                addedBy.isNotEmpty() -> "Also added by ${addedBy.joinToString()}"
                api.isNotEmpty() -> "Used by " + api.take(3).joinToString("; ") { "${it.library} (${it.file.name}:${it.line})" }
                short == "VIBRATE" && js.vibration != null -> "Used by the app's JavaScript (Vibration, ${js.vibration})"
                else -> null
            }
            when {
                short == "SYSTEM_ALERT_WINDOW" && api.isEmpty() -> out += Finding(Severity.WARNING, "Permissions", Platform.ANDROID, "SYSTEM_ALERT_WINDOW in release builds",
                    "Only React Native's dev menu needs it, in development builds. In a release build users see \"Display over other apps\". " +
                        (if (app.isExpo) "Add it to expo.android.blockedPermissions in app.json." else "Keep it in src/debug/AndroidManifest.xml only (as React Native's template does)."),
                    app.manifestFile, p.line)
                short == "WRITE_EXTERNAL_STORAGE" && target >= 30 && (p.maxSdk == null || p.maxSdk > 29) && api.isEmpty() -> out += Finding(Severity.WARNING, "Permissions", Platform.ANDROID,
                    "WRITE_EXTERNAL_STORAGE" + (p.maxSdk?.let { " up to API $it" } ?: ""),
                    "It has no effect from Android 11 (API 30): apps write to their own folders and MediaStore without it. Limit it with android:maxSdkVersion=\"29\" or remove it.", app.manifestFile, p.line)
                short in PLAY_DECLARATION -> out += Finding(Severity.WARNING, "Permissions", Platform.ANDROID, "$short needs a Play Console declaration",
                    "Google Play only allows it for apps whose core feature needs it, after a declaration form; " + (evidence ?: "no linked code uses it") + ".", app.manifestFile, p.line)
                short == "USE_FINGERPRINT" -> out += Finding(Severity.INFO, "Permissions", Platform.ANDROID, "USE_FINGERPRINT is deprecated",
                    "USE_BIOMETRIC replaced it in Android 9." + (evidence?.let { " $it." } ?: ""), app.manifestFile, p.line)
                short in ANDROID_PERMISSION_APIS && evidence == null -> out += Finding(Severity.WARNING, "Permissions", Platform.ANDROID, "$short is never used",
                    "No linked library declares or uses it, and no native code calls the APIs that need it. Google Play shows it on the store page, and users see the prompt for nothing: remove it" +
                        (if (app.isExpo) " (expo.android.permissions in app.json, or expo.android.blockedPermissions if a plugin adds it)." else "."), app.manifestFile, p.line)
                evidence != null && short in DANGEROUS -> out += Finding(Severity.OK, "Permissions", Platform.ANDROID, short, "$evidence.")
            }
        }
        // Permissions libraries add to the merged manifest, which the app may not know about.
        val own = declared.map { it.name }.toSet()
        byLibrary.filter { it.first != "(app)" }.flatMap { (lib, perms) -> perms.map { it to lib } }
            .filter { (perm, _) -> perm !in own && perm !in removed && perm.removePrefix("android.permission.") in DANGEROUS }
            .groupBy({ it.first }, { it.second })
            .forEach { (perm, libs) ->
                out += Finding(Severity.INFO, "Permissions", Platform.ANDROID, "${perm.removePrefix("android.permission.")} added by ${libs.joinToString()}",
                    "The library's manifest adds it to the app. If the app does not use that feature, remove it with <uses-permission android:name=\"$perm\" tools:node=\"remove\"/>" +
                        (if (app.isExpo) " (expo.android.blockedPermissions)." else "."), app.manifestFile)
            }
        // Cleartext and debuggable flags are security checks; debuggable also blocks the upload.
        if (app.applicationAttribute(app.manifest, "debuggable") == "true") {
            out += Finding(Severity.ERROR, "Signing", Platform.ANDROID, "android:debuggable=\"true\" in the main manifest", "Google Play refuses debuggable apps: remove it (debug builds are debuggable anyway).", app.manifestFile, app.lineInManifest("android:debuggable"))
        }
        return out
    }

    data class JsUses(val vibration: String?)

    /** Uses in the app's own JavaScript that native permissions depend on. */
    fun jsUses(root: File): JsUses {
        var vibration: String? = null
        val skipped = setOf("node_modules", "ios", "android", ".expo", ".git", "build", "dist", ".dockside")
        root.walkTopDown().onEnter { it == root || it.name !in skipped }.filter { it.isFile && it.extension in setOf("js", "jsx", "ts", "tsx") }.forEach { f ->
            if (vibration != null) return@forEach
            val text = runCatching { f.readText() }.getOrNull() ?: return@forEach
            Regex("""\bVibration\.vibrate\s*\(""").find(text)?.let { m -> vibration = "${f.name}:${text.substring(0, m.range.first).count { it == '\n' } + 1}" }
        }
        return JsUses(vibration)
    }

    /* Both ------------------------------------------------------------------------------------- */

    fun shared(app: AppFiles): List<Finding> {
        val out = mutableListOf<Finding>()
        val iosVersion = if (app.hasIos) app.plistString("CFBundleShortVersionString") else null
        val iosBuild = if (app.hasIos) app.plistString("CFBundleVersion") else null
        val androidVersion = if (app.hasAndroid) app.gradleValue("versionName") else null
        val androidCode = if (app.hasAndroid) app.gradleValue("versionCode") else null
        if (iosVersion != null && androidVersion != null && iosVersion != androidVersion) {
            out += Finding(Severity.WARNING, "Versions", Platform.BOTH, "iOS is $iosVersion, Android is $androidVersion",
                "The two stores will show different versions of the same release.", app.gradleFile, Finding.lineOf(app.gradleFile, "versionName"))
        }
        val remote = ((app.easJson?.get("cli") as? JsonObject)?.get("appVersionSource") as? JsonPrimitive)?.contentOrNull == "remote"
        if (app.isExpo && app.expo != null) {
            val expoVersion = app.expoString("version")
            listOfNotNull(iosVersion?.let { "iOS" to it }, androidVersion?.let { "Android" to it }).forEach { (platform, native) ->
                if (expoVersion != null && native != expoVersion && !remote) {
                    out += Finding(Severity.WARNING, "Versions", if (platform == "iOS") Platform.IOS else Platform.ANDROID, "app.json says $expoVersion, the $platform project says $native",
                        "The native project is what gets built: run `npx expo prebuild` after changing the version in app.json, or change both.", app.appJsonFile, Finding.lineOf(app.appJsonFile, "\"version\""))
                }
            }
            val buildNumber = app.expoString("ios", "buildNumber")
            if (buildNumber != null && iosBuild != null && buildNumber != iosBuild && !remote) {
                out += Finding(Severity.WARNING, "Versions", Platform.IOS, "app.json's buildNumber $buildNumber, the iOS project's $iosBuild", "Run `npx expo prebuild` so they match.", app.appJsonFile, Finding.lineOf(app.appJsonFile, "buildNumber"))
            }
            val versionCode = app.expoString("android", "versionCode")
            if (versionCode != null && androidCode != null && versionCode != androidCode && !remote) {
                out += Finding(Severity.WARNING, "Versions", Platform.ANDROID, "app.json's versionCode $versionCode, the Android project's $androidCode", "Run `npx expo prebuild` so they match.", app.appJsonFile, Finding.lineOf(app.appJsonFile, "versionCode"))
            }
            // The source images in app.json.
            app.expoString("icon")?.let { path ->
                val file = File(app.root, path)
                out += if (!file.isFile) Finding(Severity.ERROR, "Icons", Platform.BOTH, "app.json's icon $path is missing", "", app.appJsonFile, Finding.lineOf(app.appJsonFile, "\"icon\""))
                else imageFinding(file, Platform.BOTH, "app.json icon", needsOpaque = app.expoString("ios", "icon") == null, size = 1024)
            }
            splashImage(app)?.let { path ->
                if (!File(app.root, path).isFile) out += Finding(Severity.ERROR, "Launch screen", Platform.BOTH, "Splash image $path is missing", "expo-splash-screen's image is not in the project.", app.appJsonFile, Finding.lineOf(app.appJsonFile, path))
            }
        }
        if (remote) {
            out += Finding(Severity.INFO, "Versions", Platform.BOTH, "EAS manages the version numbers", "eas.json sets appVersionSource to remote: EAS Build sets the build number and versionCode, so the native project's are not used.")
        }
        return out
    }

    private fun splashImage(app: AppFiles): String? {
        val plugins = app.expo?.get("plugins") as? JsonArray ?: return null
        val entry = plugins.firstOrNull { (it as? JsonArray)?.firstOrNull()?.let { n -> (n as? JsonPrimitive)?.contentOrNull } == "expo-splash-screen" } as? JsonArray ?: return null
        return ((entry.getOrNull(1) as? JsonObject)?.get("image") as? JsonPrimitive)?.contentOrNull
    }
}
