package dev.dockside.device

import dev.dockside.cdp.CdpClient
import dev.dockside.device.ios.Devicectl
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class DevicectlTest {
    @Test
    fun `lists paired iPhones and iPads, not watches or simulators`() {
        fun device(type: String, udid: String, name: String, reality: String, tunnel: String) =
            """{"hardwareProperties":{"deviceType":"$type","udid":"$udid","reality":"$reality"},"deviceProperties":{"name":"$name","osVersionNumber":"27.2"},"connectionProperties":{"pairingState":"paired","tunnelState":"$tunnel"}}"""
        val json = """{"result":{"devices":[
            ${device("appleWatch", "W1", "Watch", "physical", "disconnected")},
            ${device("iPad", "P1", "Test iPad", "physical", "disconnected")},
            ${device("iPhone", "S1", "iPhone 18 Pro", "simulated", "connected")},
            ${device("iPhone", "I1", "Test iPhone", "physical", "connected")}
        ]}}"""
        val devices = Devicectl.parse(CdpClient.json.parseToJsonElement(json).jsonObject)
        assertEquals(listOf("device:P1 Test iPad false", "device:I1 Test iPhone true"), devices.map { "${it.id} ${it.name} ${it.running}" })
        assertEquals("I1", Devicectl.udid(devices[1]))
    }
}
