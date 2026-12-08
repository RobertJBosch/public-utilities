/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.staticability.StaticAbility;
import forge.game.zone.ZoneType;

/**
 * The static abilities that may apply in a game, walked as Forge's own checks walk them: every card in
 * STATIC_ABILITIES_SOURCE_ZONES, each card's abilities in its order. The combat words (CombatRules) and the blockers
 * decision (HumanSeat) ask which card's ability says a creature must attack, can't block, costs something to attack
 * with... - the same walk nine times before the bridge-tidy pass (2026-12-07), now this one. Reading only.
 */
final class Statics {
    private Statics() {}

    /**
     * The first non-null answer of `ask` over the statics, or null. `first`: cards asked before the game's (an attacker
     * and a blocker whose own abilities speak first), in that order - a card among them is asked again with the rest,
     * as the walks this replaces did.
     */
    static <T> T first(final Game game, final BiFunction<Card, StaticAbility, T> ask, final Card... first) {
        final List<Card> hosts = new ArrayList<>(List.of(first));
        hosts.addAll(game.getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES));
        for (final Card host : hosts) {
            for (final StaticAbility st : host.getStaticAbilities()) {
                final T out = ask.apply(host, st);
                if (out != null) {
                    return out;
                }
            }
        }
        return null;
    }

    /** Every static, in the same order: for answers that collect (the cards behind an attack cost). */
    static void each(final Game game, final BiConsumer<Card, StaticAbility> visit) {
        for (final Card host : game.getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
            for (final StaticAbility st : host.getStaticAbilities()) {
                visit.accept(host, st);
            }
        }
    }
}
