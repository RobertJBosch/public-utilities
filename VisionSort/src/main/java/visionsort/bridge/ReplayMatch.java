/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether a replayed game that fails a checksum is still the recorded one, but for the numbers Forge gives its own hidden
 * effects (replays-stay-on-track, design Decision 1).
 *
 * Forge names such an effect "Static Effect #50347294" (GameAction), after a count of every ability the process has
 * built. The AI's look-ahead builds abilities too, and how many can differ between two runs of the same game. The name is
 * in the state, so it's in the checksum. Seen: three games that were identical to what was played stopped replaying
 * there, off by -26 to +9.
 *
 * A recorded answer has only the checksum, so the number is searched for: the first text that gives the recorded checksum
 * is the recorded state. Nothing else can pass for it: 64 bits, against tens of thousands of tries. The check itself
 * stays what it was, so older saves gain from this too, and a real difference is found at the decision where it shows.
 */
final class ReplayMatch {
    /** How far off a number may be. Forge's count itself was seen 7,200 off with the game still the same. */
    static final int REACH = 10_000;
    /** The same for two effects that are new at the same decision, each off by its own amount: every pair is tried. */
    static final int PAIR_REACH = 50;

    private static final Pattern EFFECT = Pattern.compile("Static Effect #(\\d{1,18})");

    /** This run's number -> the recorded one, for every effect met so far (the same number twice: it didn't differ). */
    private final Map<Long, Long> recorded = new TreeMap<>();
    private final List<String> found = new ArrayList<>();
    private int tried;

    /** The state fitted as it is: so the numbers in it are the recorded ones. */
    void fits(final String state) {
        final Matcher m = EFFECT.matcher(state);
        while (m.find()) {
            final long n = Long.parseLong(m.group(1));
            recorded.put(n, n);
        }
    }

    /** `state` doesn't have the recorded checksum: does it with other numbers for its effects? They're remembered. */
    boolean matches(final String state, final String checksum) {
        found.clear();
        tried = 0;
        final Search s = new Search(state, checksum);
        final List<Long> open = new ArrayList<>(s.numbers);
        open.removeAll(recorded.keySet());
        if (!(s.wanted != null && !s.numbers.isEmpty() && (s.with(List.of(), 0, 0) || alone(s, open) || together(s, open)
                || inPairs(s, open)))) {
            return false;
        }
        s.now.forEach((n, was) -> {
            if (!was.equals(recorded.put(n, was)) && !was.equals(n)) {
                found.add("Static Effect #" + n + " was #" + was);
            }
        });
        return true;
    }

    private static boolean alone(final Search s, final List<Long> open) {
        for (final Long n : open) {
            if (upTo(s, List.of(n))) {
                return true;
            }
        }
        return false;
    }

    private static boolean together(final Search s, final List<Long> open) {
        return open.size() > 1 && upTo(s, open);
    }

    /** The same amount off for all of `open`: from the nearest outwards, either way. */
    private static boolean upTo(final Search s, final List<Long> open) {
        for (int off = 1; off <= REACH; off++) {
            if (s.with(open, off, off) || s.with(open, -off, -off)) {
                return true;
            }
        }
        return false;
    }

    private static boolean inPairs(final Search s, final List<Long> open) {
        if (open.size() != 2) {
            return false;
        }
        for (int a = -PAIR_REACH; a <= PAIR_REACH; a++) {
            for (int b = -PAIR_REACH; b <= PAIR_REACH; b++) {
                if (s.with(open, a, b)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The numbers the last match put right for the first time, in words, for bridge.log. */
    List<String> found() {
        return found;
    }

    /** How many texts the last search tried. */
    int tried() {
        return tried;
    }

    /** How many effects had another number than the recorded game's. */
    int differed() {
        return (int) recorded.entrySet().stream().filter(e -> !e.getKey().equals(e.getValue())).count();
    }

    /** For VisionSort's test (visionsort.effects.off): the state with each effect's number off, by up to 4 more than `by`,
     *  so two effects are usually off by different amounts. */
    static String off(final String state, final int by) {
        return EFFECT.matcher(state).replaceAll(m -> {
            final long n = Long.parseLong(m.group(1));
            return "Static Effect #" + (n + by + n % 5);
        });
    }

    /** One state's text, cut at its effects' numbers. */
    private final class Search {
        private final byte[] wanted;                            // null: no checksum to look for
        private final List<byte[]> between = new ArrayList<>(); // the text around the numbers: one more than those
        private final List<Long> places = new ArrayList<>();    // the numbers, as they come
        private final List<Long> numbers;                       // each once
        private Map<Long, Long> now = Map.of();                 // the last try's

        Search(final String state, final String checksum) {
            wanted = checksum != null && checksum.matches("[0-9a-f]{16}") ? HexFormat.of().parseHex(checksum) : null;
            final Matcher m = EFFECT.matcher(state);
            int from = 0;
            while (m.find()) {
                between.add(state.substring(from, m.start(1)).getBytes(StandardCharsets.UTF_8));
                places.add(Long.parseLong(m.group(1)));
                from = m.end(1);
            }
            between.add(state.substring(from).getBytes(StandardCharsets.UTF_8));
            numbers = places.stream().distinct().toList();
        }

        /** Does the text with the numbers known so far, and those of `open` off by `first` (its first) and `rest`, have
         *  the checksum? */
        boolean with(final List<Long> open, final int first, final int rest) {
            final Map<Long, Long> as = new TreeMap<>();
            for (final Long n : numbers) {
                final int i = open.indexOf(n);
                as.put(n, i < 0 ? recorded.getOrDefault(n, n) : n + (i == 0 ? first : rest));
            }
            if (as.values().stream().anyMatch(n -> n < 0)) {
                return false;
            }
            tried++;
            now = as;
            final MessageDigest d = StateSnapshot.sha256();
            for (int i = 0; i < places.size(); i++) {
                d.update(between.get(i));
                d.update(Long.toString(as.get(places.get(i))).getBytes(StandardCharsets.UTF_8));
            }
            d.update(between.get(places.size()));
            return Arrays.equals(d.digest(), 0, wanted.length, wanted, 0, wanted.length);
        }
    }
}
