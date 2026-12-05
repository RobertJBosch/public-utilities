/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import forge.ai.simulation.FlatMonteCarloPicker;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.spellability.SpellAbility;

/**
 * One seat's memory of the plays its look-ahead chose over its ordinary judgment this turn (0.16.0), so the hook
 * can ask Forge again, with the look-ahead off, when the look-ahead overrules it with the same play a second time.
 *
 * Why: Forge 2.0.16's look-ahead (FlatMonteCarloPicker) keeps no state between decisions and is deterministic, so a
 * position it misjudges gets the same answer every time. Seen in VisionSort's blunder survey (96 games, seed 61000)
 * and its report #12: Lightning Greaves' Equip {0} moved back and forth 100-352 times in one main phase, and Saheeli,
 * Sublime Artificer's -2 (no legal second target, so it never reaches the stack) chosen 131 times in a row - until
 * the look-ahead's 60 s turn budget ran out and the rest of the turn was played without it. The causes are in the
 * picker (HOLD gets no playout, a failed simulated cast counts as made, the "wins" shortcut skips HOLD, a position
 * can be worth more reached than held), and the look-ahead's plays bypass the loop defenses Forge's ordinary AI
 * has (hasFailedToCast, StopRunawayActivations, AttachAi's memory). Asking again with the look-ahead off hands that
 * one decision to the ordinary AI and its defenses; every other decision keeps the look-ahead.
 *
 * An override counts when Forge's last look-ahead result ({@code AiController.getLastFlatMonteCarloResult()})
 * was decided by rollouts, isn't HOLD, has the reason "override", "target-override" or "wins" ("kept-heuristic",
 * "hold", "too-slow" and "error" are the heuristics' own answers or none), and is this decision's own answer:
 * Forge doesn't reset the result on its early returns, so the answer's first play must be the result's choice
 * (the same object). Without that check the prototype re-asked plays the look-ahead never chose.
 *
 * The key is the host card (name and game id) and the ability's text; with -Dvisionsort.reask.key=target also the
 * play's targets (measured both ways on the survey, VisionSort's openspec change ai-stops-going-in-circles).
 * The memory is cleared when the turn number changes. It comes only from the game's own decisions, which are a
 * function of its seed, decks and settings, so a replay (a resumed save, a walk back, a watched or sent game)
 * rebuilds it exactly.
 *
 * Relies on Forge 2.0.16's AiController.getLastFlatMonteCarloResult(), FlatMonteCarloPicker.Result (choice, hold,
 * decidedByRollouts, reason) and its reason strings, and Game.AI_FLAT_MONTE_CARLO: on a Forge upgrade, re-run the
 * real-Forge Greaves case and the survey's loop seeds (README).
 */
final class LookaheadRepeats {
    /** Whether the key includes the play's targets (-Dvisionsort.reask.key=target), or is the card and ability. */
    static final boolean TARGET_KEY = "target".equals(System.getProperty("visionsort.reask.key"));

    private final Map<String, Integer> overrides = new HashMap<>();   // this turn: key -> times the look-ahead chose it
    private int turn = -1;

    /** A look-ahead override this decision made, with how many times its key overrode this turn (this one included). */
    record Override(String key, String reason, int nth) {}

    /**
     * The override the look-ahead made in this decision (the answer just given), counted for this turn; null when
     * this decision wasn't a look-ahead override.
     */
    Override note(final FlatMonteCarloPicker.Result r, final Object answer, final int turnNow) {
        if (r == null || !r.decidedByRollouts || r.hold || r.choice == null || !isOverride(r.reason)) {
            return null;
        }
        // Forge keeps the last result until its next look-ahead: it must be this decision's own choice
        if (!(answer instanceof List<?> l) || l.isEmpty() || l.get(0) != r.choice) {
            return null;
        }
        if (turnNow != turn) {
            turn = turnNow;
            overrides.clear();
        }
        final String key = key(r.choice);
        return new Override(key, r.reason, overrides.merge(key, 1, Integer::sum));
    }

    static boolean isOverride(final String reason) {
        return "override".equals(reason) || "target-override".equals(reason) || "wins".equals(reason);
    }

    private static String key(final SpellAbility sa) {
        final Card host = sa.getHostCard();
        final StringBuilder k = new StringBuilder(host == null ? "?" : host.getName() + "#" + host.getId())
                .append(": ").append(sa.getDescription());
        if (TARGET_KEY && sa.usesTargeting() && sa.getTargets() != null) {
            String sep = " -> ";
            for (final GameEntity e : sa.getTargets().getTargetEntities()) {
                k.append(sep).append(e instanceof Card c ? c.getName() + "#" + c.getId() : e.getName());
                sep = ", ";
            }
        }
        return k.toString();
    }

    /** "2nd", "3rd", "11th"... */
    static String ordinal(final int n) {
        final int tens = n % 100;
        final String suffix = tens >= 11 && tens <= 13 ? "th"
                : switch (n % 10) {
                    case 1 -> "st";
                    case 2 -> "nd";
                    case 3 -> "rd";
                    default -> "th";
                };
        return n + suffix;
    }
}
