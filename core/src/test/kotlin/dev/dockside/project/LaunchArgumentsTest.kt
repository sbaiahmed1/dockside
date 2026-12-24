package dev.dockside.project

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LaunchArgumentsTest {
    @Test
    fun `each platform gets them its way`() {
        val a = LaunchArguments.parse("""{"skip": true, "retries": 3, "since": 1767225600000, "ratio": 0.5, "user": "Ada's; rm", "id": "42"}""")
        assertEquals(listOf("-skip", "true", "-retries", "3", "-since", "1767225600000", "-ratio", "0.5", "-user", "Ada's; rm", "-id", "42"), a.ios())
        val android = a.android().chunked(3)
        assertEquals(listOf("--ez skip", "--ei retries", "--el since", "--ef ratio", "--es user", "--es id"), android.map { "${it[0]} ${it[1]}" })
        assertEquals("quoted for the device's shell", dev.dockside.device.android.AdbShell.quote("Ada's; rm"), android[4][2])
        assertEquals(LaunchArguments.NONE, LaunchArguments.parse(" "))
        assertEquals(mapOf("a" to "x!", "b" to 1L), LaunchArguments(mapOf("a" to "x", "b" to 1L)).map { "$it!" }.values)
    }

    @Test
    fun `a number that Android cannot hold is refused there`() {
        for (number in listOf("1e39", "-1e39", "1e-50")) {
            val a = LaunchArguments.parse("""{"ratio": $number}""")
            assertThrows(number, IllegalStateException::class.java) { a.android() }
            assertEquals(2, a.ios().size)
        }
        assertEquals(listOf("--ef", "--ef", "--ef"), LaunchArguments.parse("""{"a": 0.0, "b": 0.1, "c": 3e38}""").android().chunked(3).map { it[0] })
    }

    @Test
    fun `a plain word is typed by what it looks like`() {
        val numbers = mapOf("true" to true, "3" to 3L, "-3" to -3L, "0.5" to 0.5, "1.0E-7" to 1.0E-7, "2e3" to 2000.0, "0e5" to 0.0)
        val texts = listOf("False", "007", "0612345678", "1.2.3", "99999999999999999999", "1e-999", "Ada").associateWith { it }
        val all = numbers + texts
        assertEquals(all, all.keys.associateWith(LaunchArguments::typed))
    }

    @Test
    fun `what cannot be passed is refused`() {
        for (json in listOf("[1]", "skip", """{"a": null}""", """{"a": {"b": 1}}""", """{"a b": 1}""", """{"-a": 1}""", """{"a;reboot": 1}""", """{"RCT_jsLocation": "x"}""", """{"a": 1e-999}""", """{"a": 1e999}""")) {
            assertThrows(json, IllegalArgumentException::class.java) { LaunchArguments.parse(json) }
        }
    }
}
