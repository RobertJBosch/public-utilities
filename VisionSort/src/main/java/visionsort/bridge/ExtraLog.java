/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import com.google.common.eventbus.Subscribe;

import forge.card.CardStateName;
import forge.game.Game;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.event.GameEvent;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventCardStatsChanged;
import forge.game.event.GameEventDayTimeChanged;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import java.util.HashMap;
import java.util.Map;

/**
 * Lines in Forge's own game log for what Forge 2.0.16 doesn't log, written as its events fire:
 *  - day and night, transforms and melds (0.17.0; VisionSort's report #15: werewolves did transform, but nothing on the
 *    table or in the log said so): "It becomes night.", "Hound Tamer transforms into Untamed Pup.", "Wolfkin Outcast
 *    enters transformed as Wedding Crasher.", "Bruna, the Fading Light and Gisela, the Broken Blade meld into Brisela,
 *    Voice of Nightmares.";
 *  - a card an effect puts onto the battlefield from a hand (report #17): "Cityscape Leveler was put onto the
 *    battlefield from Konstari's hand." Forge logs only moves from the battlefield.
 * What a player answered - a villainous choice, an "unless" payment - is ChoiceLog's: Forge fires no event for those.
 *
 * The lines go into the {@code GameLog} itself, not into the messages, so every way a log reaches the app carries
 * them - live, resumed, walked back, watched, a Test game's log - and a replay writes them again, because the same
 * events fire. Writing to the log fires no game event, so a game record's events are unchanged, and the state
 * checksums ({@code StateSnapshot}) never read the log: seeds, checksums and replays are as before.
 *
 * Forge fires {@code GameEventDayTimeChanged} on every {@code setDayTime}, day to day included, so the last value
 * logged is kept and only a change is written. A transform has no event of its own: {@code Card.changeCardState}
 * flips the card's back side and then fires {@code GameEventCardStatsChanged}, as many other changes do (counters,
 * power), so each battlefield card's last face is kept by id and a flip of {@code isTransformed()} is the
 * transform. Forge's {@code CardView} has no transformed flag (it's commented out), so the {@code Card} is kept.
 * Only {@code isTransformed()} counts: a morph turned face up or a Clone copying something isn't a transform, and
 * Forge says a meld card isn't transformed ({@code isMeldable()}).
 *
 * From a hand straight to the battlefield is an effect's doing, or a land being played (a spell goes by the stack). A
 * land was put in when something is resolving - unless that's a Play effect (Word of Command), which has the player play
 * it: Forge logs that as played. A card that enters face down is never named: the name would give a hidden card away.
 */
final class ExtraLog {
    private record Face(Card card, String name, boolean transformed) {}

    private Game game;
    private String logged;                                       // "day" / "night": the last change written
    private final Map<Integer, Face> faces = new HashMap<>();    // the battlefield's cards, by id
    private boolean complained;                                  // one stderr line per game is enough

    void attach(final Game g) {
        game = g;
        g.subscribeToEvents(this);
    }

    @Subscribe
    public void onEvent(final GameEvent event) {
        try {
            if (event instanceof GameEventDayTimeChanged) {
                dayTime();
            } else if (event instanceof GameEventCardChangeZone z) {
                zone(z);
            } else if (event instanceof GameEventCardStatsChanged s) {
                for (final CardView v : s.cards()) {
                    stats(v);
                }
            }
        } catch (final RuntimeException e) {
            // never let a log line stop the game; say once which event, so a report can be followed up
            if (!complained) {
                complained = true;
                System.err.println("VisionSort log: couldn't read " + event.getClass().getSimpleName()
                        + " (" + cardIds(event) + "): " + e);
            }
        }
    }

    /** Read through isDay() / isNight(): Forge's own Boolean is true at night. */
    private void dayTime() {
        final String now = game.isDay() ? "day" : game.isNight() ? "night" : null;
        if (now != null && !now.equals(logged)) {
            logged = now;
            log("It becomes " + now + ".", null);
        }
    }

    private void zone(final GameEventCardChangeZone z) {
        final CardView v = z.card();
        if (v == null) {
            return;
        }
        final boolean from = z.from() != null && z.from().zoneType() == ZoneType.Battlefield;
        final boolean to = z.to() != null && z.to().zoneType() == ZoneType.Battlefield;
        if (from && !to) {
            faces.remove(v.getId());
            return;
        }
        if (!to || from) {
            return;
        }
        final Card c = game.findByView(v);
        if (c == null) {
            return;
        }
        if (z.from() != null && z.from().zoneType() == ZoneType.Hand && putIn(c)) {
            log(ChoiceLog.start(ChoiceLog.named(c)) + " was put onto the battlefield from "
                    + ChoiceLog.whose(game.getPlayer(z.from().player())) + " hand.", c);
        }
        final Card other = c.getMeldedWith();
        if (other != null) {
            // MeldEffect turns its primary to the meld face and moves it in; the other stays in exile, under it. The
            // two are named in alphabetical order: which one is the primary is Forge's choice (Gisela's script holds
            // Brisela, so Gisela), not the players'
            final String one = c.getState(CardStateName.Original).getName();
            final String two = other.getName();
            log((one.compareTo(two) <= 0 ? one + " and " + two : two + " and " + one) + " meld into " + c.getName()
                    + ".", c);
        } else if (c.isTransformed()) {
            log(c.getState(CardStateName.Original).getName() + " enters transformed as " + c.getName() + ".", c);
        }
        faces.put(c.getId(), new Face(c, c.getName(), c.isTransformed()));
    }

    /** Whether an effect put this card in from a hand, rather than its player playing it as a land. */
    private boolean putIn(final Card c) {
        if (c.isFaceDown() || !c.isLand()) {
            return true;
        }
        if (!game.getStack().isResolving()) {
            return false;
        }
        for (SpellAbility sa = game.getStack().getResolvingAbility(); sa != null; sa = sa.getSubAbility()) {
            if (sa.getApi() == ApiType.Play || sa.getApi() == ApiType.PlayLandVariant) {
                return false;
            }
        }
        return true;
    }

    /** The common path: one map lookup and one comparison. */
    private void stats(final CardView v) {
        final Face f = faces.get(v.getId());
        if (f == null) {
            return;
        }
        final Card c = f.card();
        if (c.isTransformed() != f.transformed()) {
            log(f.name() + " transforms into " + c.getName() + ".", c);
            faces.put(c.getId(), new Face(c, c.getName(), c.isTransformed()));
        } else if (!f.name().equals(c.getName()) && !c.isFaceDown()) {
            faces.put(c.getId(), new Face(c, c.getName(), f.transformed()));   // renamed (a copy): its name now
        }
    }

    private void log(final String line, final Card about) {
        ChoiceLog.log(game, line, about);
    }

    private static String cardIds(final GameEvent event) {
        if (event instanceof GameEventCardChangeZone z && z.card() != null) {
            return "card " + z.card().getId();
        }
        if (event instanceof GameEventCardStatsChanged s) {
            final StringBuilder b = new StringBuilder("cards");
            for (final CardView v : s.cards()) {
                b.append(' ').append(v.getId());
            }
            return b.toString();
        }
        return "no card";
    }
}
