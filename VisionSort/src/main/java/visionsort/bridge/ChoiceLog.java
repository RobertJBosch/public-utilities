/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import forge.game.Game;
import forge.game.GameLogEntryType;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardLists;
import forge.game.card.CardPredicates;
import forge.game.cost.Cost;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import java.util.List;

/**
 * What a player answered, in Forge's own game log, where Forge 2.0.16 says nothing (VisionSort's report #17: Dr.
 * Eggman's ability resolved six times and the AI chose its other option each time, three times with an empty hand -
 * legal, rule 701.55b - but the log never said so, and the card looked broken):
 *
 *  - a villainous choice: {@code Konstari chose for eggman's Dr. Eggman: "Opponent discards a card." (no cards in
 *    hand)}. Forge fires no event for it (ChooseGenericEffect does), so it's written where it's answered: by
 *    DecisionHook for an AI, after its policy's change, and by HumanController for the person. The option stays in the
 *    card's words, where "you" is the card's controller - named just before it;
 *  - a payment asked "unless" (payCostToPreventEffect): "Athreos, God of Passage: Konstari paid 3 life", "Rhystic
 *    Study: you didn't pay {1} - Isamaru draws a card". Not once another player has paid (Forge still asks the rest),
 *    and not for a cost paid for something the player wants ("You may pay. If you do ...", UnlessSwitched).
 *
 * The lines go into the GameLog itself, as ExtraLog's do, so a resumed, watched or replayed game has them; nothing in
 * the game or its checksums reads them. Working the words out only looks, and anything it can't read costs the line
 * (one stderr line naming the card), never the game.
 */
final class ChoiceLog {
    private ChoiceLog() {
    }

    /** The options `chooser` picked for sa, a line for each; nothing unless sa is a villainous choice. */
    static void chose(final Player chooser, final SpellAbility sa, final List<?> chosen) {
        if (sa.getApi() != ApiType.VillainousChoice || chosen == null) {
            return;
        }
        try {
            for (final Object o : chosen) {
                final SpellAbility option = (SpellAbility) o;
                log(chooser.getGame(), start(who(chooser)) + " chose for " + whose(sa.getActivatingPlayer()) + " "
                        + named(sa.getHostCard()) + ": \""
                        + HumanSeat.withoutIds(HumanSeat.clean(option.toUnsuppressedString())) + "\""
                        + cantDo(chooser, option), sa.getHostCard());
            }
        } catch (final RuntimeException e) {
            System.err.println("VisionSort log: couldn't say what was chosen for " + numbered(sa.getHostCard()) + ": " + e);
        }
    }

    /** Why the option will do nothing, read before it resolves: an empty hand, nothing that fits to sacrifice. */
    private static String cantDo(final Player p, final SpellAbility option) {
        if (option.getApi() == ApiType.Discard && p.getCardsIn(ZoneType.Hand).isEmpty()) {
            return " (no cards in hand)";
        }
        if (option.getApi() == ApiType.Sacrifice && option.hasParam("SacValid")
                && CardLists.filter(AbilityUtils.filterListByType(p.getCardsIn(ZoneType.Battlefield),
                        option.getParam("SacValid"), option), CardPredicates.canBeSacrificedBy(option, true)).isEmpty()) {
            return " (nothing to sacrifice)";
        }
        return "";
    }

    /** A payment being asked, its words read before Forge resolves anything: afterwards the countered spell or the
     *  dead creature has moved. */
    record Payment(Game game, String payer, String card, String cost, String otherwise, Card source) {
        void done(final boolean paid) {
            log(game, start(card) + ": " + payer + (paid ? " paid " + cost : " didn't pay " + cost + " - " + otherwise), source);
        }

        /** Forge doesn't ask a person for a cost they can't pay (life): this stands in for "didn't pay". */
        void cantPay() {
            log(game, start(payer) + " can't pay " + cost + " for " + card + ", so " + otherwise, source);
        }
    }

    /** The payment Forge is about to ask `payer` for, or null when it gets no line (or can't be read). */
    static Payment payment(final Player payer, final Cost cost, final SpellAbility sa, final boolean alreadyPaid) {
        if (alreadyPaid || sa.hasParam("UnlessSwitched")) {
            return null;
        }
        try {
            return new Payment(payer.getGame(), who(payer), named(sa.getHostCard()), Taxes.costSaid(cost, sa, payer),
                    Taxes.otherwise(sa, payer), sa.getHostCard());
        } catch (final RuntimeException e) {
            System.err.println("VisionSort log: couldn't say what " + numbered(sa.getHostCard()) + " asks to be paid: " + e);
            return null;
        }
    }

    // --- words every line of ours uses (ExtraLog and Taxes too) ----------------------------------------------
    static boolean isYou(final Player p) {
        return p != null && p.getLobbyPlayer() instanceof HumanController.Lobby;
    }

    static String who(final Player p) {
        return isYou(p) ? "you" : p.getName();
    }

    static String whose(final Player p) {
        return isYou(p) ? "your" : p.getName() + "'s";
    }

    /** A card as the log may name it: never one that's face down. */
    static String named(final Card c) {
        return c.isFaceDown() ? "a face-down card" : c.getName();
    }

    /** For bridge.log: the same name, with the card's number to find it by. */
    private static String numbered(final Card c) {
        return named(c) + " (" + c.getId() + ")";
    }

    static String start(final String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** card: the one the line is about, or null. Forge's own lines carry theirs; one written this way can't. */
    static void log(final Game game, final String line, final Card card) {
        Moves.flush(game);                                   // what moved before this is told before it
        game.getGameLog().add(GameLogEntryType.STACK_RESOLVE, line);
        if (card != null) {
            PlayReasons.about(game, card);
        }
    }
}
