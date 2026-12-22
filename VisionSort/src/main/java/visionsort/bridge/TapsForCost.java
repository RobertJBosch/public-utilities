/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.ManaCostShard;
import forge.game.card.Card;
import forge.game.card.CardCollectionView;
import forge.game.card.CardView;
import forge.game.mana.ManaCostBeingPaid;
import forge.gamemodes.match.input.Input;
import forge.gamemodes.match.input.InputSelectCardsForConvokeOrImprovise;
import forge.gamemodes.match.input.InputSelectManyBase;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Convoke, improvise and waterbend, asked of you: which of your cards to tap to help pay (0.19.0). Forge's input for it
 * lists only what's chosen so far, as its mulligan's does, so the general way to ask found no cards and sent a confirm
 * with only OK: nobody could convoke at the table (seen: Siege Wurm, 2026-12-22). HumanSeat asks it as a "choose" with
 * every card that could help, none of them being a fine answer.
 *
 * Forge takes the cards one by one and gives each the symbol it pays: a card that finds nothing left to pay is turned
 * down, with those before it already chosen. So an answer is tried first, on a copy of the cost (fits): all of it goes, or
 * none and it's refused. A creature of two colors may pay for either; you're asked which when that makes a difference and
 * the cards after it still fit (uses). Cards that can pay in one way only go first, so as many as can be fit.
 */
final class TapsForCost {
    private static final Field SPELL = field(InputSelectManyBase.class, "card");
    private static final Field COST = field("remainingCost");
    private static final Field CARDS = field("availableCards");
    private static final Field ARTIFACTS = field("artifacts");
    private static final Field CREATURES = field("creatures");
    private static final Field MOST = field("maxSelectable");

    final List<Card> cards;
    /** The spell to pay for; null when Forge names none. */
    final CardView spell;
    /** "Convoke", "Improvise" or "Waterbend". */
    final String keyword;
    private final Input in;
    private final boolean artifacts;
    private final Integer most;
    private List<Card> after = List.of();                  // the cards still to be given a symbol, after this one

    static TapsForCost of(final Input in) {
        return in instanceof InputSelectCardsForConvokeOrImprovise ? new TapsForCost(in) : null;
    }

    private TapsForCost(final Input in) {
        this.in = in;
        artifacts = (Boolean) get(ARTIFACTS, in);
        most = (Integer) get(MOST, in);
        keyword = !artifacts ? "Convoke" : (Boolean) get(CREATURES, in) ? "Waterbend" : "Improvise";
        spell = (CardView) get(SPELL, in);
        cards = new ArrayList<>();
        ((CardCollectionView) get(CARDS, in)).forEach(cards::add);
        cards.removeIf(c -> uses(c, cost()).isEmpty());
    }

    /** What's left to pay: Forge's own count, which each card chosen takes from. */
    ManaCostBeingPaid cost() {
        return (ManaCostBeingPaid) get(COST, in);
    }

    /** How many could help at most: no more than the symbols they can pay, or than the effect allows. */
    int most() {
        final int symbols = artifacts ? cost().getUnpaidShards(ManaCostShard.GENERIC) : cost().getConvertedManaCost();
        return Math.min(cards.size(), most == null ? symbols : Math.min(symbols, most));
    }

    /** These, in the order to give them to Forge, or null when they can't all help to pay. */
    List<Card> fits(final List<Card> chosen) {
        final List<Card> order = new ArrayList<>(chosen);
        order.sort(Comparator.comparingInt(c -> artifacts || !c.getColor().isMulticolor() ? 0 : 1));
        return fits(order, cost(), new HashSet<>()) ? order : null;
    }

    /** The cards that come after the one Forge is given now: a color for it must leave them something to pay. */
    void before(final List<Card> rest) {
        after = rest;
    }

    /** The symbols this card of two colors or more could pay for now, each with the color that does it, leaving the cards
     *  after it theirs. */
    Map<ManaCostShard, Byte> choices(final Card c) {
        final Map<ManaCostShard, Byte> out = uses(c, cost());
        out.values().removeIf(color -> {
            final ManaCostBeingPaid left = new ManaCostBeingPaid(cost());
            left.payManaViaConvoke(color);
            return !fits(after, left, new HashSet<>());
        });
        return out;
    }

    private boolean fits(final List<Card> order, final ManaCostBeingPaid left, final Set<String> failed) {
        if (order.isEmpty()) {
            return true;
        }
        if (failed.contains(order.size() + " " + left)) {          // (tried: the same cost left for the same cards)
            return false;
        }
        for (final byte color : uses(order.get(0), left).values()) {
            final ManaCostBeingPaid next = new ManaCostBeingPaid(left);
            next.payManaViaConvoke(color);
            if (fits(order.subList(1, order.size()), next, failed)) {
                return true;
            }
        }
        failed.add(order.size() + " " + left);
        return false;
    }

    /** What a card can pay for, and with which color, as Forge's input works it out (onCardSelected): an artifact generic
     *  mana; a creature its color or generic mana; one of several colors any of those still asked for. */
    private Map<ManaCostShard, Byte> uses(final Card c, final ManaCostBeingPaid left) {
        final List<Byte> with = new ArrayList<>();
        if (artifacts) {
            with.add(ManaCostShard.COLORLESS.getColorMask());
        } else {
            ColorSet colors = c.getColor();
            if (colors.isMulticolor()) {
                colors = ColorSet.fromMask(colors.getColor() & left.getUnpaidColors());
            }
            if (colors.isMulticolor()) {
                for (final MagicColor.Color color : colors.getOrderedColors()) {
                    with.add(color.getColorMask());
                }
                with.add((byte) 0);
            } else {
                with.add(colors.getColor());
            }
        }
        final Map<ManaCostShard, Byte> out = new LinkedHashMap<>();
        for (final byte color : with) {
            final ManaCostShard pays = new ManaCostBeingPaid(left).payManaViaConvoke(color);
            if (pays != null) {
                out.putIfAbsent(pays, color);
            }
        }
        return out;
    }

    private static Field field(final String name) {
        return field(InputSelectCardsForConvokeOrImprovise.class, name);
    }

    private static Field field(final Class<?> of, final String name) {
        try {
            final Field f = of.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (final ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);              // a Forge version whose input changed
        }
    }

    private static Object get(final Field f, final Input in) {
        try {
            return f.get(in);
        } catch (final IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
