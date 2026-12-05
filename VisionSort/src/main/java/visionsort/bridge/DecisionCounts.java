/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.util.Map;
import java.util.TreeMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * Per seat: how many decisions of each kind it made, and how many its policy changed. Always kept.
 * Also the game's look-ahead re-asks (0.16.0, LookaheadRepeats), in order, for every game: a game against a person
 * keeps no decision log, and its "ended" must still say what was re-asked.
 */
final class DecisionCounts {
    private final Map<String, Map<String, int[]>> bySeat = new TreeMap<>();
    private final JsonArray reasked = new JsonArray();

    void count(final String seat, final String decision, final boolean changed) {
        final int[] c = bySeat.computeIfAbsent(seat, s -> new TreeMap<>()).computeIfAbsent(decision, d -> new int[2]);
        c[0]++;
        if (changed) {
            c[1]++;
        }
    }

    void reasked(final String seat, final JsonObject reask) {
        bySeat.computeIfAbsent(seat, s -> new TreeMap<>());
        reasked.add(reask);
    }

    /** {"seat": {"decision": [made, changed], ...}, ...} */
    JsonObject toJson() {
        final JsonObject out = new JsonObject();
        bySeat.forEach((seat, decisions) -> {
            final JsonObject o = new JsonObject();
            decisions.forEach((d, c) -> {
                final JsonArray a = new JsonArray();
                a.add(c[0]);
                a.add(c[1]);
                o.add(d, a);
            });
            out.add(seat, o);
        });
        return out;
    }

    /** "reasks": {"seat": how many of its decisions were re-asked, ...}, every AI seat (0 included). */
    JsonObject reasksJson() {
        final JsonObject out = new JsonObject();
        bySeat.keySet().forEach(seat -> out.addProperty(seat, 0));
        reasked.forEach(r -> {
            final String seat = r.getAsJsonObject().get("seat").getAsString();
            out.addProperty(seat, out.get(seat).getAsInt() + 1);
        });
        return out;
    }

    /** "reasked": each re-ask, in order: {seat, turn, phase, play, reason, nth, key, instead}. */
    JsonArray reaskedJson() {
        return reasked.deepCopy();
    }

    /** Both, in a reply: the play result or a game's "ended". */
    void addReasks(final JsonObject reply) {
        reply.add("reasks", reasksJson());
        reply.add("reasked", reaskedJson());
    }
}
