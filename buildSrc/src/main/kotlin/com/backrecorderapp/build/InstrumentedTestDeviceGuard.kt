package com.backrecorderapp.build

import org.gradle.api.GradleException

/** Instrumented tests clear the app's data, which on a real phone is the user's recordings (#282). */
class InstrumentedTestDeviceGuard(private val adb: Adb) {

    /**
     * @param taskSerials what `--serial` named; like the Android plugin, it wins over [androidSerial]
     * @param androidSerial the `ANDROID_SERIAL` variable, which may hold several serials
     * @param allowedSerial the one device the caller accepts whatever it is
     */
    fun check(taskSerials: List<String>, androidSerial: String?, allowedSerial: String?) {
        val devices = connectedDevices() ?: refuse(listOf("adb could not list the connected devices"))
        val requested = taskSerials
            .ifEmpty { androidSerial.orEmpty().split(',') }
            .map(String::trim)
            .filter(String::isNotEmpty)

        val targets = requested.ifEmpty { devices.keys }
        if (targets.isEmpty()) refuse(listOf("no device is connected"))

        val problems = targets
            .filter { it != allowedSerial }
            .mapNotNull { serial -> problemWith(serial, devices[serial]) }
        if (problems.isNotEmpty()) refuse(problems)
    }

    private fun connectedDevices(): Map<String, String>? {
        val lines = adb.run("devices")?.lines()?.map(String::trim) ?: return null
        val header = lines.indexOf("List of devices attached")
        if (header < 0) return null
        // Split on the tab only: a wireless serial can contain spaces.
        return lines.drop(header + 1)
            .filter(String::isNotEmpty)
            .associate { it.substringBefore('\t') to it.substringAfter('\t', "in an unknown state") }
    }

    private fun problemWith(serial: String, state: String?): String? {
        if (state == null) return "'$serial' is not connected"
        if (state != "device") return "'$serial' cannot be identified: adb reports it as $state"
        // Asked of the device: a serial proves nothing, since `adb connect` reaches both kinds.
        // Which of the two properties an emulator sets depends on its Android version.
        val properties = adb.run("-s", serial, "shell", "getprop ro.kernel.qemu; getprop ro.boot.qemu")
            ?: return "'$serial' cannot be identified: it did not answer adb"
        val isEmulator = properties.lines().any { it.trim() == "1" }
        return if (isEmulator) null else "'$serial' is not an emulator"
    }

    private fun refuse(problems: List<String>): Nothing = throw GradleException(
        """
        |Refusing to run the instrumented tests: they erase the app's data, recordings included, on every device they run on.
        |${problems.joinToString("\n") { "  - $it" }}
        |Disconnect every device that is not an emulator (wireless debugging included), or set ANDROID_SERIAL to a running emulator.
        |To run on a spare device on purpose, and lose the app's data there: -P$ALLOW_PROPERTY=<its serial>
        """.trimMargin()
    )

    companion object {
        const val ALLOW_PROPERTY = "allowInstrumentedTestsOn"
    }
}
