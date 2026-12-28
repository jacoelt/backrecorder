package com.backrecorderapp.build

import org.gradle.api.GradleException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InstrumentedTestDeviceGuardTest {

    private val adb = FakeAdb()

    @Test
    fun `one emulator is accepted`() {
        adb.connect(EMULATOR, OLD_EMULATOR_PROPERTIES)
        check()
    }

    @Test
    fun `an emulator reached through adb connect is accepted`() {
        adb.connect("192.168.1.20:5555", NEW_EMULATOR_PROPERTIES)
        check()
    }

    @Test
    fun `one phone is refused with its name and the way out`() {
        adb.connect(PHONE, PHONE_PROPERTIES)
        val message = refusal()
        assertTrue(message, "'$PHONE' is not an emulator" in message)
        assertTrue(message, "Disconnect" in message && "wireless debugging" in message)
        assertTrue(message, "ANDROID_SERIAL" in message)
    }

    @Test
    fun `a phone whose serial looks like an emulator is refused`() {
        adb.connect("emulator-5554", PHONE_PROPERTIES)
        assertRefuses("emulator-5554")
    }

    @Test
    fun `a phone beside an emulator is refused, naming only the phone`() {
        connectBoth()
        val message = refusal()
        assertTrue(message, "'$PHONE'" in message)
        assertTrue(message, "'$EMULATOR'" !in message)
    }

    @Test
    fun `a wireless phone with a space in its serial is refused by its whole name`() {
        val wireless = "adb-R5CT1 (2)._adb-tls-connect._tcp"
        adb.connect(EMULATOR, NEW_EMULATOR_PROPERTIES)
        adb.connect(wireless, PHONE_PROPERTIES)
        assertRefuses(wireless)
    }

    @Test
    fun `ANDROID_SERIAL naming the emulator is accepted beside a phone, which is left alone`() {
        connectBoth()
        check(androidSerial = EMULATOR)
        assertEquals(listOf(EMULATOR), adb.questioned)
    }

    @Test
    fun `ANDROID_SERIAL naming the phone is refused`() {
        connectBoth()
        assertRefuses(PHONE, androidSerial = PHONE)
    }

    @Test
    fun `ANDROID_SERIAL naming both is refused`() {
        connectBoth()
        assertRefuses(PHONE, androidSerial = "$EMULATOR,$PHONE")
    }

    @Test
    fun `an empty ANDROID_SERIAL means every device`() {
        connectBoth()
        assertRefuses(PHONE, androidSerial = "")
    }

    @Test
    fun `the serial option wins over ANDROID_SERIAL`() {
        connectBoth()
        assertRefuses(PHONE, taskSerials = listOf(PHONE), androidSerial = EMULATOR)
        check(taskSerials = listOf(EMULATOR), androidSerial = PHONE)
    }

    @Test
    fun `no device is refused`() {
        assertTrue("no device is connected" in refusal())
    }

    @Test
    fun `a requested device that is not connected is refused`() {
        adb.connect(EMULATOR, NEW_EMULATOR_PROPERTIES)
        assertRefuses(PHONE, androidSerial = PHONE)
    }

    @Test
    fun `a device that is not ready is refused`() {
        adb.connect(EMULATOR, NEW_EMULATOR_PROPERTIES)
        adb.connect(PHONE, properties = null, state = "unauthorized")
        assertRefuses(PHONE)
    }

    @Test
    fun `a device that does not answer is refused`() {
        adb.connect(EMULATOR, properties = null)
        assertRefuses(EMULATOR)
    }

    @Test
    fun `a device list that cannot be read is refused`() {
        adb.deviceList = null
        assertTrue("could not list" in refusal())
        adb.deviceList = "something else entirely"
        assertTrue("could not list" in refusal())
    }

    @Test
    fun `messages about starting the adb server are not devices`() {
        adb.connect(EMULATOR, NEW_EMULATOR_PROPERTIES)
        adb.preamble = "* daemon not running; starting now at tcp:5037\r\n* daemon started successfully\r\n"
        check()
    }

    @Test
    fun `the opt-in allows the device it names`() {
        connectBoth()
        check(allowedSerial = PHONE)
    }

    @Test
    fun `the opt-in does not allow another phone`() {
        connectBoth()
        adb.connect("SPARE", PHONE_PROPERTIES)
        assertRefuses(PHONE, allowedSerial = "SPARE")
    }

    private fun connectBoth() {
        adb.connect(EMULATOR, NEW_EMULATOR_PROPERTIES)
        adb.connect(PHONE, PHONE_PROPERTIES)
    }

    private fun check(
        taskSerials: List<String> = emptyList(),
        androidSerial: String? = null,
        allowedSerial: String? = null,
    ) = InstrumentedTestDeviceGuard(adb).check(taskSerials, androidSerial, allowedSerial)

    private fun refusal(
        taskSerials: List<String> = emptyList(),
        androidSerial: String? = null,
        allowedSerial: String? = null,
    ): String = assertThrows(GradleException::class.java) {
        check(taskSerials, androidSerial, allowedSerial)
    }.message.orEmpty()

    private fun assertRefuses(
        serial: String,
        taskSerials: List<String> = emptyList(),
        androidSerial: String? = null,
        allowedSerial: String? = null,
    ) {
        val message = refusal(taskSerials, androidSerial, allowedSerial)
        assertTrue(message, "'$serial'" in message)
    }

    private class FakeAdb : Adb {
        var preamble = ""
        var deviceList: String? = ""
        val questioned = mutableListOf<String>()
        private val properties = mutableMapOf<String, String?>()

        fun connect(serial: String, properties: String?, state: String = "device") {
            deviceList += "$serial\t$state\r\n"
            this.properties[serial] = properties
        }

        override fun run(vararg arguments: String): String? {
            if (arguments.contentEquals(arrayOf("devices"))) {
                val devices = deviceList ?: return null
                return if ('\t' in devices || devices.isEmpty()) {
                    "${preamble}List of devices attached\r\n$devices\r\n"
                } else {
                    devices
                }
            }
            assertEquals("-s", arguments[0])
            questioned += arguments[1]
            return properties[arguments[1]]
        }
    }

    private companion object {
        const val EMULATOR = "emulator-5554"
        const val PHONE = "R5CT1234567"
        const val OLD_EMULATOR_PROPERTIES = "1\n\n"
        const val NEW_EMULATOR_PROPERTIES = "\r\n1\r\n"
        const val PHONE_PROPERTIES = "\n\n"
    }
}
