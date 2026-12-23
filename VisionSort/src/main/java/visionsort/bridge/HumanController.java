/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.util.Collection;
import java.util.List;
import java.util.Map;

import forge.LobbyPlayer;
import forge.card.ColorSet;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.combat.Combat;
import forge.game.cost.Cost;
import forge.game.cost.CostPartMana;
import forge.game.mana.ManaConversionMatrix;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.AlternativeCost;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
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

    /** Your attack, before anything is tapped or paid: what let each creature attack, or made it, is noted now. */
    @Override
    public void declareAttackers(final Player attacker, final Combat combat) {
        super.declareAttackers(attacker, combat);
        owner.reasons().attack(attacker, combat);
    }

    @Override
    public void declareBlockers(final Player defender, final Combat combat) {
        super.declareBlockers(defender, combat);
        owner.reasons().block(defender, combat);
    }

    // your payments, for why a cost wasn't the printed one (CostChanges), as DecisionHook does for an AI's: Forge decides
    // and asks as it always does
    @Override
    public boolean payManaCost(final ManaCost toPay, final CostPartMana part, final SpellAbility sa, final String prompt,
            final ManaConversionMatrix matrix, final boolean effect) {
        if (effect) {
            return super.payManaCost(toPay, part, sa, prompt, matrix, true);
        }
        owner.reasons().pays(toPay, sa);
        boolean went = false;
        try {
            went = super.payManaCost(toPay, part, sa, prompt, matrix, false);
            return went;
        } finally {
            owner.reasons().paid(went);
        }
    }

    /**
     * Auto pays for an emerge cost too (0.19.0). Forge finds out whether Auto could pay with a payment of its own that it
     * takes back, and that one forgets which creature is sacrificed (CostPayment.handleOfferings); Auto then finds none and
     * pays nothing, however often it's pressed (seen: Wretched Gryff, 2026-12-22). The creature's mana value is off the
     * cost by now and Forge sacrifices it once the mana is paid, so while you pay, the mana is all there is to it. An
     * offering is the same.
     */
    @Override
    public boolean applyManaToCost(final ManaCostBeingPaid toPay, final SpellAbility sa, final String prompt,
            final ManaConversionMatrix matrix, final boolean effect) {
        final AlternativeCost emerge = sa.isEmerge() ? sa.getAlternativeCost() : null;
        final boolean offering = sa.isOffering() && sa.getOptionalCosts() instanceof Collection<OptionalCost>;
        if (emerge == null && !offering) {
            return super.applyManaToCost(toPay, sa, prompt, matrix, effect);
        }
        if (emerge != null) {
            sa.setAlternativeCost(null);
        }
        if (offering) {
            ((Collection<OptionalCost>) sa.getOptionalCosts()).remove(OptionalCost.Offering);
        }
        try {
            return super.applyManaToCost(toPay, sa, prompt, matrix, effect);
        } finally {
            if (emerge != null) {
                sa.setAlternativeCost(emerge);
            }
            if (offering) {
                ((Collection<OptionalCost>) sa.getOptionalCosts()).add(OptionalCost.Offering);
            }
        }
    }

    /** What a creature of two colors pays for with convoke: asked by the seat, which knows the cards tapped after it. */
    @Override
    public byte chooseColorAllowColorless(final String message, final Card c, final ColorSet colors) {
        final HumanSeat seat = owner.seat();
        final Byte color = seat == null ? null : seat.colorToPay(c);
        return color != null ? color : super.chooseColorAllowColorless(message, c, colors);
    }

    @Override
    public StaticAbility chooseSingleStaticAbility(final List<StaticAbility> possible) {
        final StaticAbility next = super.chooseSingleStaticAbility(possible);
        owner.reasons().discount(possible.size(), next);
        return next;
    }

    @Override
    public CardCollectionView chooseCardsToDelve(final int generic, final CardCollection grave) {
        final CardCollectionView cards = super.chooseCardsToDelve(generic, grave);
        owner.reasons().delved(cards.size());
        return cards;
    }

    @Override
    public Map<Card, ManaCostShard> chooseCardsForConvokeOrImprovise(final SpellAbility sa, final ManaCost cost,
            final CardCollectionView untapped, final boolean artifacts, final boolean creatures, final Integer most) {
        final Map<Card, ManaCostShard> cards = super.chooseCardsForConvokeOrImprovise(sa, cost, untapped, artifacts,
                creatures, most);
        if (cards != null) {                                 // (null: you cancelled)
            owner.reasons().tapped(cards, artifacts, creatures);
        }
        return cards;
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
