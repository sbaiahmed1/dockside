package dev.dockside.crash

import junit.framework.TestCase
import java.io.File
import java.nio.file.Files

class CrashParsingTest : TestCase() {
    private val ips = """
        {"app_name":"expoapp","timestamp":"2026-11-22 02:11:58.00 +0100","bundleID":"dev.example.app","name":"expoapp","bug_type":"309"}
        {
          "captureTime" : "2026-11-22 02:11:58.1234 +0100",
          "procName" : "expoapp",
          "procPath" : "/Users/me/Library/Developer/CoreSimulator/Devices/AAAA-1111/data/Containers/Bundle/Application/X/expoapp.app/expoapp",
          "exception" : {"type" : "EXC_CRASH", "signal" : "SIGABRT"},
          "termination" : {"indicator" : "Abort trap: 6", "namespace" : "SIGNAL"},
          "exceptionReason" : {"name" : "RCTFatalException: Unhandled JS Exception: TypeError: undefined is not a function", "composed_message" : "Unhandled JS Exception: TypeError: undefined is not a function"},
          "usedImages" : [{"name" : "expoapp"}, {"name" : "CoreFoundation"}],
          "lastExceptionBacktrace" : [
            {"imageIndex" : 1, "symbol" : "__exceptionPreprocess", "imageOffset" : 100},
            {"imageIndex" : 0, "symbol" : "RCTFatal", "imageOffset" : 200, "sourceFile" : "SOURCE", "sourceLine" : 12}
          ],
          "threads" : [{"triggered" : true, "frames" : [{"imageIndex" : 1, "symbol" : "abort"}]}]
        }
    """.trimIndent()

    fun testIosReportOfTheAppOnThatSimulator() {
        val root = Files.createTempDirectory("app").toFile()
        val source = File(root, "ios/AppDelegate.mm").apply { parentFile.mkdirs(); writeText("//") }
        val text = ips.replace("SOURCE", source.path)
        val crash = CrashService.parseIps(text, "dev.example.app", "AAAA-1111", root, "expoapp.ips")!!
        assertEquals("RCTFatalException: Unhandled JS Exception: TypeError: undefined is not a function", crash.title)
        assertEquals("Unhandled JS Exception: TypeError: undefined is not a function", crash.reason)
        // Where the exception was thrown, not where the process ended.
        assertEquals(listOf("CoreFoundation  __exceptionPreprocess", "expoapp  RCTFatal (AppDelegate.mm:12)"), crash.frames.map { it.text })
        assertEquals(source.path, crash.frames[1].file)
        assertEquals(12, crash.frames[1].line)
        assertTrue(crash.frames[1].ours)
        assertFalse(crash.frames[0].ours)
        // Another app, or the same app on another simulator: not this one's.
        assertNull(CrashService.parseIps(text, "dev.other.app", "AAAA-1111", root, "x.ips"))
        assertNull(CrashService.parseIps(text, "dev.example.app", "BBBB-2222", root, "x.ips"))
        root.deleteRecursively()
    }

    fun testIosSignalSentByAnotherProcess() {
        val text = """
            {"bundleID":"dev.example.app","name":"expoapp","timestamp":"2026-11-22 02:11:58.00 +0100"}
            {"procName":"expoapp","exception":{"type":"EXC_CRASH","signal":"SIGSEGV"},"termination":{"indicator":"Segmentation fault: 11","byProc":"zsh"},"usedImages":[{"name":"libsystem_kernel.dylib"}],"threads":[{"triggered":true,"frames":[{"imageIndex":0,"symbol":"mach_msg2_trap"}]}]}
        """.trimIndent()
        val crash = CrashService.parseIps(text, "dev.example.app", null, null, "x.ips")!!
        assertEquals("SIGSEGV", crash.title)
        assertEquals("Segmentation fault: 11 (sent by zsh)", crash.reason)
        assertEquals(listOf("libsystem_kernel.dylib  mach_msg2_trap"), crash.frames.map { it.text })
    }

    private val dropbox = """
        Drop box contents: 3 entries
        Max entries: 1000

        ========================================
        2026-11-22 02:12:14 data_app_crash (text, 1295 bytes)
        Process: dev.example.app
        PID: 30285
        Flags: 0x38c8bf46

        java.lang.RuntimeException: Unable to start activity
        	at android.app.ActivityThread.performLaunchActivity(ActivityThread.java:4000)
        	at dev.example.app.MainActivity.onCreate(MainActivity.kt:21)
        Caused by: java.lang.IllegalStateException: Boom
        	at dev.example.app.MainActivity.onCreate(MainActivity.kt:21)

        ========================================
        2026-11-22 02:12:20 data_app_crash (text, 900 bytes)
        Process: com.other.app

        java.lang.NullPointerException
        	at com.other.app.X.y(X.java:1)

        ========================================
        2026-11-22 02:12:31 data_app_native_crash (text, 9100 bytes)
        Process: dev.example.app

        *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***
        pid: 31267, ppid: 386, tid: 31267, name: xample.app  >>> dev.example.app <<<
        signal 11 (SIGSEGV), code 0 (SI_USER from pid 31328, uid 10235), fault addr --------

        backtrace:
              #00 pc 00000000000e1508  /apex/com.android.runtime/lib64/bionic/libc.so (__epoll_pwait+8) (BuildId: 2b45d17e)
              #01 pc 0000000000016994  /system/lib64/libutils.so (android::Looper::pollOnce(int, int*, int*, void**)+252) (BuildId: a1e05513)

        memory near x1:
    """.trimIndent()

    fun testAndroidJavaAndNativeCrashesOfThePackage() {
        val crashes = CrashService.parseDropbox(dropbox, "dev.example.app")
        assertEquals(2, crashes.size)
        val java = crashes.first { it.id.endsWith("data_app_crash") }
        // The cause is shown, not the wrapper.
        assertEquals("java.lang.IllegalStateException", java.title)
        assertEquals("Boom", java.reason)
        assertTrue(java.frames.any { it.text == "at dev.example.app.MainActivity.onCreate(MainActivity.kt:21)" })
        val native = crashes.first { it.id.endsWith("native_crash") }
        assertEquals("SIGSEGV", native.title)
        assertEquals("sent by process 31328", native.reason)
        assertEquals(
            listOf(
                "#00 pc 00000000000e1508  /apex/com.android.runtime/lib64/bionic/libc.so (__epoll_pwait+8)",
                "#01 pc 0000000000016994  /system/lib64/libutils.so (android::Looper::pollOnce(int, int*, int*, void**)+252)",
            ),
            native.frames.map { it.text },
        )
    }
}
