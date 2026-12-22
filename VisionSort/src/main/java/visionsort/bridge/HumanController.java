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
import java.util.Map;

import forge.LobbyPlayer;
import forge.game.Game;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.cost.Cost;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.player.LobbyPlayerHuman;
import forge.player.PlayerControllerHuman;
import forge.util.collect.FCollectionView;

/**
 * Forge's human player with VisionSort's two setup options, and its taxes and villainous choices marked and logged:
 *  - who plays first, when the game names a seat: Forge flips for it and asks the winner; if that's
 *    you, the named seat is returned without asking (an AI winner is handled by DecisionHook);
 *  - the practice option of redrawing your opening hand for free, before any mulligan: the hand goes
 *    back, the library is shuffled and the same number drawn, then the keep / mulligan question comes
 *    again. On the game thread, as Forge's own Serum Powder redraw is.
 *  - "unless that player pays" taxes (payCostToPreventEffect: Rhystic Study, Mana Leak, cumulative upkeep...): Forge
 *    asks them as it always does, and every decision it sends meanwhile carries the tax (Taxes.describe) as "unless",
 *    so VisionSort can word the question and keep a "Don't pay for the rest of the game". Nothing is answered here.
 *  - a villainous choice (chooseSpellAbilitiesForEffect): Forge passes only a title and the options on, so the decision
 *    carries the card and who gives the choice (HumanSeat.markVillainous).
 *  - what you answered to either goes into the game's log (ChoiceLog), as an AI's does from DecisionHook.
 */
final class HumanController extends PlayerControllerHuman {
    private final HumanGame owner;

    HumanController(final Game game, final Player p, final LobbyPlayer lp, final HumanGame owner) {
        super(game, p, lp);
        this.owner = owner;
    }

    @Override
    public Player chooseStartingPlayer(final boolean isFirstGame) {
        final Player forced = owner.forcedFirst();
        return forced != null ? forced : super.chooseStartingPlayer(isFirstGame);
    }

    /**
     * combatfix (design Decision 11): Forge asks "divide <card>'s combat damage as you choose?" (Butcher Orgg) here,
     * just before the damage it divides; the seat keeps the answer, so the damage decision says it may go to the
     * defending player. Asked and answered as always - this only notes the answer.
     */
    @Override
    public boolean confirmStaticApplication(final Card hostCard, final forge.game.player.PlayerActionConfirmMode mode,
            final String message, final String logic) {
        final boolean yes = super.confirmStaticApplication(hostCard, mode, message, logic);
        final HumanSeat seat = owner.seat();
        if (seat != null && mode == forge.game.player.PlayerActionConfirmMode.AlternativeDamageAssignment) {
            seat.dividing(hostCard, yes);
        }
        return yes;
    }

    /** Your play, before anything of it happens: why it's allowed is read now (PlayReasons), as DecisionHook does for an AI. */
    @Override
    public boolean playChosenSpellAbility(final SpellAbility chosen) {
        owner.reasons().chosen(chosen);
        try {
            return super.playChosenSpellAbility(chosen);
        } finally {
            owner.reasons().done();
        }
    }

    @Override
    public boolean mulliganKeepHand(final Player mulliganingPlayer, final int cardsToReturn) {
        while (true) {
            final boolean keep = super.mulliganKeepHand(mulliganingPlayer, cardsToReturn);
            final HumanSeat seat = owner.seat();
            if (seat == null || !seat.takeRedraw()) {
                return keep;
            }
            final Player me = getPlayer();
            final CardCollection hand = new CardCollection(me.getCardsIn(ZoneType.Hand));
            for (final Card c : hand) {
                getGame().getAction().moveToLibrary(c, null);
            }
            me.shuffle(null);
            me.drawCards(hand.size());
            owner.note("You redraw your opening hand (practice)");
        }
    }

    @Override
    public boolean payCostToPreventEffect(final Cost cost, final SpellAbility sa, final boolean alreadyPaid,
            final FCollectionView<Player> allPayers) {
        final HumanSeat seat = owner.seat();
        final Card host = sa.getHostCard();
        if (seat == null || alreadyPaid) {
            // another player paid it already: Forge still asks, but paying changes nothing - not a tax question
            System.err.println("tax: " + host + " asked after another player paid it: unmarked");
            return super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers);
        }
        final ChoiceLog.Payment payment = ChoiceLog.payment(getPlayer(), cost, sa, false);
        final com.google.gson.JsonObject tax = Taxes.describe(cost, sa, getPlayer(), seat.nextTaxAsk());
        System.err.println("tax: asked " + tax);
        final com.google.gson.JsonObject was = seat.markTax(tax);
        boolean paid = false;
        int sent = 0;
        try {
            paid = super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers);
        } finally {
            sent = seat.taxDecisionsSent();
            seat.markTax(was);
            System.err.println("tax: " + host + " " + (paid ? "paid" : "not paid")
                    + (sent == 0 ? " (Forge answered without asking: it can't be paid)" : ""));
        }
        if (payment != null && !seat.aborted()) {          // (the game ended while it was asked: not an answer)
            if (sent == 0 && !paid) {
                payment.cantPay();
            } else {
                payment.done(paid);
            }
        }
        return paid;
    }

    @Override
    public List<SpellAbility> chooseSpellAbilitiesForEffect(final List<SpellAbility> spells, final SpellAbility sa,
            final String title, final int num, final Map<String, Object> params) {
        final HumanSeat seat = owner.seat();
        if (seat == null || sa.getApi() != ApiType.VillainousChoice) {
            return super.chooseSpellAbilitiesForEffect(spells, sa, title, num, params);
        }
        final List<SpellAbility> chosen;
        seat.markVillainous(sa);
        try {
            chosen = super.chooseSpellAbilitiesForEffect(spells, sa, title, num, params);
        } finally {
            seat.markVillainous(null);
        }
        if (!seat.aborted()) {
            ChoiceLog.chose(getPlayer(), sa, chosen);
        }
        return chosen;
    }

    /** The human seat in the lobby: its in-game player gets a HumanController. */
    static final class Lobby extends LobbyPlayerHuman {
        private final HumanGame owner;

        Lobby(final String name, final HumanGame owner) {
            super(name);
            this.owner = owner;
        }

        @Override
        public Player createIngamePlayer(final Game game, final int id) {
            final Player p = new Player(getName(), game, id);
            p.setFirstController(new HumanController(game, p, this, owner));
            return p;
        }
    }
}
