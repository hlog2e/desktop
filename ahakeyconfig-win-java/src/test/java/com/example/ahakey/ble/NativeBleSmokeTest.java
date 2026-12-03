package com.example.ahakey.ble;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Loads the real {@code ahakey_ble.dll} and runs one automatic connect. CI
 * runners have no Bluetooth, so the connect must fail, but with a code the
 * native module reported (ADAPTER_MISSING, RADIO_OFF or NOT_FOUND). That
 * proves the DLL loads, the FFI calls work and the JSON events reach Java.
 *
 * <p>Runs only with {@code -Dahakey.ble.smoke=true}; point
 * {@code -Dahakey.ble.native.path} at the folder holding the DLL.
 */
@EnabledIfSystemProperty(named = "ahakey.ble.smoke", matches = "true")
class NativeBleSmokeTest {

    @Test
    void automaticConnectFailsWithANativeProblemCode() throws Exception {
        System.out.println("NATIVE_BLE_SMOKE native path: "
            + System.getProperty(JnaNativeBleApi.PATH_PROPERTY));
        System.out.println("NATIVE_BLE_SMOKE search dirs: " + JnaNativeBleApi.searchDirectories());
        NativeBleLink link = new NativeBleLink(JnaNativeBleApi::new, SavedKeyboardStore.inMemory(),
            NativeBleLink.Timing.DEFAULT);
        try {
            BleLink.ConnectResult result = link.connect(BleLink.ConnectRequest.automatic());
            System.out.println("NATIVE_BLE_SMOKE result: " + result);
            BleLink.Failed failed = assertInstanceOf(BleLink.Failed.class, result,
                "a runner without Bluetooth cannot connect: " + result);
            ConnectionProblem problem = failed.problem();
            System.out.println("NATIVE_BLE_SMOKE code: " + problem.code());
            System.out.print(problem.detailText());
            assertNotEquals(ProblemCode.NATIVE_UNAVAILABLE, problem.code(), problem.detailText());
            assertNotEquals(ProblemCode.INTERNAL, problem.code(), problem.detailText());
            // NativeBleLink also reports ADAPTER_MISSING when no adapter event
            // arrives at all; that would mean the event path is broken.
            assertNotEquals("the Bluetooth adapter did not answer", problem.detail(),
                problem.detailText());
        } finally {
            link.close();
        }
    }
}
