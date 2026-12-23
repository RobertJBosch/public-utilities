/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.util.List;

/**
 * Checks ReplayMatch on made-up states, without Forge and without a test library (this bridge has none): run it after a
 * build, as README.md says. It prints what it checked, and exits with 1 at the first thing that's wrong.
 */
final class ReplayMatchCheck {
    private static int checked;

    private ReplayMatchCheck() {}

    public static void main(final String[] args) {
        final String one = state(20, 50_000_100L);
        final String two = state(20, 50_000_100L, 50_000_250L);

        ReplayMatch m = new ReplayMatch();
        check("one effect, 26 lower in the recorded game", m.matches(one, sum(state(20, 50_000_074L))));
        check("it's named once", m.found().equals(List.of("Static Effect #50000100 was #50000074")));
        check("a number found earlier is used again", m.matches(state(17, 50_000_100L), sum(state(17, 50_000_074L)))
                && m.tried() == 1 && m.found().isEmpty() && m.differed() == 1);
        check("with it, a second effect off by another amount",
                m.matches(two, sum(state(20, 50_000_074L, 50_000_259L))) && m.differed() == 2);

        m = new ReplayMatch();
        m.fits(one);
        check("the first fitted as it is, the second is off", m.matches(two, sum(state(20, 50_000_100L, 50_000_249L)))
                && m.found().equals(List.of("Static Effect #50000250 was #50000249")) && m.differed() == 1);
        check("two new ones off by the same", new ReplayMatch().matches(two, sum(state(20, 50_007_300L, 50_007_450L))));
        check("two new ones off by different amounts", new ReplayMatch().matches(two, sum(state(20, 50_000_074L, 50_000_259L))));
        check("a number at the edge of the search", new ReplayMatch().matches(one, sum(state(20, 50_000_100L + ReplayMatch.REACH))));
        m = new ReplayMatch();
        check("a number out of reach", !m.matches(one, sum(state(20, 50_000_101L + ReplayMatch.REACH))) && m.tried() > ReplayMatch.REACH);

        check("a real difference beside an effect", !new ReplayMatch().matches(one, sum(state(19, 50_000_100L))));
        check("a real difference and a number", !new ReplayMatch().matches(one, sum(state(19, 50_000_099L))));
        m = new ReplayMatch();
        check("a real difference without effects isn't searched for", !m.matches(state(20), sum(state(19))) && m.tried() == 0);
        m = new ReplayMatch();
        check("a name that only looks like one", !m.matches("{\"card\":\"Static Effect\"}", sum("{\"card\":\"Static Effects\"}"))
                && m.tried() == 0);
        check("no recorded checksum", !new ReplayMatch().matches(one, null) && !new ReplayMatch().matches(one, "x"));

        final StringBuilder big = new StringBuilder(one);
        while (big.length() < 60_000) {
            big.append("\"Grizzly Bears#").append(big.length()).append("\",");
        }
        final long start = System.nanoTime();
        new ReplayMatch().matches(big.toString(), sum(one));
        final long ms = (System.nanoTime() - start) / 1_000_000;
        System.out.println("A search that finds nothing, in a state of 60,000 characters: " + ms + " ms");
        check("a search that finds nothing takes a few seconds at most", ms < 5_000);
        System.out.println("ReplayMatch: " + checked + " checks passed");
    }

    private static String state(final int life, final long... effects) {
        final StringBuilder s = new StringBuilder("{\"turn\":7,\"life\":" + life + ",\"command\":[\"Sig, Rivér Cutthroat#200\"");
        for (int i = 0; i < effects.length; i++) {
            s.append(",\"Static Effect #").append(effects[i]).append('#').append(300 + i).append('"');
        }
        return s.append("],\"hand\":[\"Shock#12\"]}").toString();
    }

    private static String sum(final String text) {
        return StateSnapshot.checksum(text);
    }

    private static void check(final String what, final boolean right) {
        if (!right) {
            System.out.println("WRONG: " + what);
            System.exit(1);
        }
        checked++;
        System.out.println("ok: " + what);
    }
}
