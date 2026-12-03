package com.example.ahakey.ble;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Decides which keyboard to connect to after a scan. Follows the macOS app:
 * a keyboard is found by its name and service, not only by a remembered
 * address, because AhaKey keyboards can come back with a new address
 * (seen in the field: "AhaKey 685E" DC:7F:68:5E:CA:18 became
 * "AhaKey 665E" DC:7F:66:5E:CA:18). Pure logic, tested without a radio.
 */
public final class KeyboardPicker {
    private KeyboardPicker() {}

    public sealed interface Decision permits Connect, Choose, NotFound {}

    /**
     * Connect to {@code target}. {@code previousAddress} is the saved address
     * when it differs (the keyboard's address changed). {@code pairedOnly}
     * means no live signal was seen and this is a last try on a Windows record.
     */
    public record Connect(KeyboardCandidate target, String previousAddress, boolean pairedOnly)
        implements Decision {
        public boolean addressChanged() {
            return previousAddress != null;
        }
    }

    /** Several live keyboards and none is the saved one: ask the user. */
    public record Choose(List<KeyboardCandidate> candidates) implements Decision {}

    /** Nothing to connect to. {@code pairedRecords} lists stale Windows records, if any. */
    public record NotFound(List<KeyboardCandidate> pairedRecords) implements Decision {}

    public static Decision pick(
        Optional<SavedKeyboard> saved,
        List<KeyboardCandidate> candidates,
        String preferredAddress
    ) {
        String savedAddress = saved.map(SavedKeyboard::address).orElse(null);
        if (preferredAddress != null && !preferredAddress.isBlank()) {
            KeyboardCandidate chosen = find(candidates, preferredAddress)
                .orElse(new KeyboardCandidate(preferredAddress, "", null, false, false, false, false));
            return new Connect(chosen, changedFrom(savedAddress, chosen), !chosen.live());
        }

        Optional<KeyboardCandidate> savedMatch = savedAddress == null
            ? Optional.empty() : find(candidates, savedAddress);
        if (savedMatch.isPresent() && savedMatch.get().live()) {
            return new Connect(savedMatch.get(), null, false);
        }

        List<KeyboardCandidate> live = candidates.stream().filter(KeyboardCandidate::live).toList();
        List<KeyboardCandidate> connected = live.stream()
            .filter(KeyboardCandidate::systemConnected).toList();
        if (connected.size() == 1) {
            return new Connect(connected.get(0), changedFrom(savedAddress, connected.get(0)), false);
        }
        if (live.size() == 1) {
            return new Connect(live.get(0), changedFrom(savedAddress, live.get(0)), false);
        }
        if (live.size() > 1) {
            List<KeyboardCandidate> ordered = new ArrayList<>(live);
            ordered.sort(Comparator
                .comparing(KeyboardCandidate::systemConnected).reversed()
                .thenComparing(c -> c.rssi() == null ? Integer.MIN_VALUE : c.rssi(),
                    Comparator.reverseOrder()));
            return new Choose(List.copyOf(ordered));
        }

        // No live signal. One last try on a Windows record: the saved one,
        // or the only paired AhaKey. Anything else is "not found".
        List<KeyboardCandidate> paired = candidates.stream()
            .filter(KeyboardCandidate::paired).toList();
        if (savedMatch.isPresent()) {
            return new Connect(savedMatch.get(), null, true);
        }
        if (paired.size() == 1) {
            return new Connect(paired.get(0), changedFrom(savedAddress, paired.get(0)), true);
        }
        return new NotFound(paired);
    }

    /** Merges raw device reports by address, keeping the first-seen order. */
    public static List<KeyboardCandidate> merge(List<KeyboardCandidate> reports) {
        List<KeyboardCandidate> merged = new ArrayList<>();
        for (KeyboardCandidate report : reports) {
            boolean combined = false;
            for (int i = 0; i < merged.size(); i++) {
                if (merged.get(i).address().equals(report.address())) {
                    merged.set(i, merged.get(i).merge(report));
                    combined = true;
                    break;
                }
            }
            if (!combined) merged.add(report);
        }
        return merged;
    }

    private static Optional<KeyboardCandidate> find(List<KeyboardCandidate> candidates, String address) {
        return candidates.stream()
            .filter(c -> KeyboardCandidate.sameAddress(c.address(), address))
            .findFirst();
    }

    private static String changedFrom(String savedAddress, KeyboardCandidate target) {
        return savedAddress != null && !KeyboardCandidate.sameAddress(savedAddress, target.address())
            ? savedAddress : null;
    }
}
