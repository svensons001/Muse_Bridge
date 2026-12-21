package org.openclaw.musebridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BridgeUiDriverTest {
    @Test fun fillPairingAndSave() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val pkg = "org.openclaw.musebridge"
        device.pressBack()
        assertNotNull(instrumentation.targetContext.packageManager.getLaunchIntentForPackage(pkg))
        device.executeShellCommand("am start -n org.openclaw.musebridge/.MainActivity")
        check(device.wait(Until.hasObject(By.pkg(pkg)), 10_000))
        fun fill(id: String, value: String) {
            val field = device.wait(Until.findObject(By.res(pkg, id)), 10_000) ?: error("Missing field $id")
            field.click()
            val focused = device.wait(Until.findObject(By.res(pkg, id)), 10_000) ?: error("Field vanished $id")
            focused.setText(value)
        }
        fill("relayUrl", "https://example.invalid")
        fill("relayToken", "TEST_ONLY_NOT_A_REAL_TOKEN")
        fill("openClawPublicKey", "TEST_ONLY_NOT_A_REAL_KEY")
        device.pressBack()
        val save = device.wait(Until.findObject(By.res(pkg, "saveRelayConfig")), 10_000) ?: error("Save button missing")
        save.click()
        check(device.wait(Until.hasObject(By.textContains("verschlüsselt auf dem Gerät gespeichert")), 10_000))
    }
}
