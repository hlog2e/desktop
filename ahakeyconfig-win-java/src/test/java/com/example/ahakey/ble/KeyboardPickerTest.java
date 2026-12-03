package com.example.ahakey.ble;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeyboardPickerTest {
    private static final String OLD = "DC:7F:68:5E:CA:18";
    private static final String NEW = "DC:7F:66:5E:CA:18";

    private static KeyboardCandidate advert(String address, String name, int rssi) {
        return new KeyboardCandidate(address, name, rssi, true, false, false, true);
    }

    private static KeyboardCandidate paired(String address, String name) {
        return new KeyboardCandidate(address, name, null, false, true, false, false);
    }

    private static Optional<SavedKeyboard> saved(String address) {
        return Optional.of(new SavedKeyboard(address, "AhaKey", 1));
    }

    @Test
    void savedKeyboardInRangeWins() {
        var decision = KeyboardPicker.pick(saved(OLD),
            List.of(advert(NEW, "AhaKey 665E", -40), advert(OLD, "AhaKey 685E", -80)), null);
        var connect = assertInstanceOf(KeyboardPicker.Connect.class, decision);
        assertEquals(OLD, connect.target().address());
        assertFalse(connect.addressChanged());
        assertFalse(connect.pairedOnly());
    }

    @Test
    void fieldCaseAddressChangedFrom685ETo665E() {
        // The stale Windows record of the old address is still listed, but only
        // the new address answers the radio.
        var decision = KeyboardPicker.pick(saved(OLD),
            List.of(paired(OLD, "AhaKey 685E"), advert(NEW, "AhaKey 665E", -55)), null);
        var connect = assertInstanceOf(KeyboardPicker.Connect.class, decision);
        assertEquals(NEW, connect.target().address());
        assertTrue(connect.addressChanged());
        assertEquals(OLD, connect.previousAddress());
        assertFalse(connect.pairedOnly());
    }

    @Test
    void keyboardAlreadyConnectedToWindowsIsUsedEvenWithoutAdvertising() {
        var hid = new KeyboardCandidate(NEW, "AhaKey 665E", null, false, true, true, false);
        var decision = KeyboardPicker.pick(Optional.empty(), List.of(hid), null);
        var connect = assertInstanceOf(KeyboardPicker.Connect.class, decision);
        assertEquals(NEW, connect.target().address());
        assertNull(connect.previousAddress());
    }

    @Test
    void severalKeyboardsWithoutASavedOneAskTheUserStrongestFirst() {
        var weak = advert("AA:00:00:00:00:01", "AhaKey 0001", -85);
        var strong = advert("AA:00:00:00:00:02", "AhaKey 0002", -45);
        var decision = KeyboardPicker.pick(Optional.empty(), List.of(weak, strong), null);
        var choose = assertInstanceOf(KeyboardPicker.Choose.class, decision);
        assertEquals(List.of(strong, weak), choose.candidates());
    }

    @Test
    void userChoiceIsConnectedEvenIfItIsNotInTheList() {
        var decision = KeyboardPicker.pick(saved(OLD), List.of(), NEW);
        var connect = assertInstanceOf(KeyboardPicker.Connect.class, decision);
        assertEquals(NEW, connect.target().address());
        assertEquals(OLD, connect.previousAddress());
    }

    @Test
    void noSignalButSavedRecordGetsOneLastTry() {
        var decision = KeyboardPicker.pick(saved(OLD), List.of(paired(OLD, "AhaKey 685E")), null);
        var connect = assertInstanceOf(KeyboardPicker.Connect.class, decision);
        assertTrue(connect.pairedOnly());
        assertEquals(OLD, connect.target().address());
    }

    @Test
    void noSignalAndNoUsableRecordIsNotFound() {
        assertInstanceOf(KeyboardPicker.NotFound.class,
            KeyboardPicker.pick(Optional.empty(), List.of(), null));
        var two = KeyboardPicker.pick(Optional.empty(),
            List.of(paired(OLD, "AhaKey 685E"), paired(NEW, "AhaKey 665E")), null);
        assertEquals(2, assertInstanceOf(KeyboardPicker.NotFound.class, two).pairedRecords().size());
    }

    @Test
    void reportsOfTheSameAddressAreMerged() {
        var merged = KeyboardPicker.merge(List.of(
            paired("dc:7f:66:5e:ca:18", "AhaKey 665E"),
            new KeyboardCandidate(NEW, "", -60, true, false, false, true)));
        assertEquals(1, merged.size());
        KeyboardCandidate one = merged.get(0);
        assertEquals(NEW, one.address());
        assertEquals("AhaKey 665E", one.name());
        assertEquals(-60, one.rssi());
        assertTrue(one.advertising() && one.paired() && one.hasConfigService());
    }
}
