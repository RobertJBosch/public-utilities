/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.cost.Cost;
import forge.game.cost.CostAdjustment;
import forge.game.cost.CostPart;
import forge.game.cost.CostPartMana;
import forge.game.keyword.KeywordInterface;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityMode;
import forge.game.zone.ZoneType;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * What made a spell or an ability cost more or less, as Forge applies it (0.19.0, for PlayReasons): Goblin Electromancer,
 * Thalia, affinity, Trinisphere, convoke, delve. Every real mana payment, a person's and an AI's, goes through the
 * controller's payManaCost with the ability being paid for and what it costs before discounts, and inside it Forge asks
 * the same controller which discount comes next, and what to delve and tap. So this follows a payment from there:
 *
 *  1. {@link #start}: the cost asked, and which abilities made it cost more (already in it);
 *  2. {@link #cut}: each discount as Forge applies it, its amount worked out by Forge's own method on a cost of our own,
 *     thrown away. Afterwards is too late: creatures are tapped by then, and "your first spell this turn" is over;
 *  3. {@link #of}: once it's on the stack, the changes and the cost they lead to. PlayReasons sends them only if that's
 *     the mana that was paid; if not, the cost is said to be unexplained.
 *
 * CostAdjustment keeps its tests and amounts private, so they're called by reflection, as GameIds reaches Forge's
 * counters. They only read the game, but for one: a discount of "up to" asks the player, so it's never called (no card in
 * Forge 2.0.16 has it). Copying them here instead would drift from Forge's with each version, and nobody would notice.
 *
 * An offering, assist and Defiler's mana symbols aren't followed: such a cost doesn't add up, and stays unexplained.
 */
final class CostChanges {
    /** The amounts of a card's own "costs more" that are extra modes or targets it was cast with, by the rules' names. */
    private static final Set<String> MODES = Set.of("Escalate", "Strive", "Spree", "Tiered");

    /** A payment: what was asked, what changed it, and the cost worked out along with Forge's. */
    static final class Changes {
        final ManaCost asked;
        final JsonArray why = new JsonArray();
        private final SpellAbility sa;
        private final List<StaticAbility> least = new ArrayList<>();
        private final List<Consumer<Changes>> helped = new ArrayList<>();
        private ManaCostBeingPaid left;
        private int more;                          // mana the raises added: already in what was asked
        private int off;                           // generic mana taken off so far: Forge takes it all at once, at the end
        private int offered;                       // what the discounts would have taken off
        private int still = -1;                    // discounts to come (-1: none asked yet); 0: Forge is done with them
        private boolean capped;                    // a discount that says "not below one mana" took less than it offers
        private boolean tooMuch;

        private Changes(final ManaCost asked, final SpellAbility sa) {
            this.asked = asked;
            this.sa = sa;
        }

        int more() {
            return more;
        }

        /** The cost these changes lead to. */
        ManaCostBeingPaid left() {
            return left;
        }

        /** "generic" when the discounts were bigger than the generic mana there was, "least" when a card's own limit
         *  stopped one, "" when all of each came off. */
        String over() {
            return tooMuch ? "generic" : capped ? "least" : "";
        }
    }

    private final Function<Card, String> named;
    private final Deque<Changes> paying = new ArrayDeque<>();     // (a payment inside another: a mana ability that costs mana)
    private final Deque<Changes> paid = new ArrayDeque<>();

    CostChanges(final Function<Card, String> named) {
        this.named = named;
    }

    // --- one payment ---------------------------------------------------------------------------------------------
    /** The player starts to pay this for the ability. */
    void start(final ManaCost asked, final SpellAbility sa) {
        final Changes c = new Changes(asked, sa);
        paying.push(c);
        final Game game = sa.getHostCard().getGame();
        for (final Card host : hosts(game, sa.getHostCard())) {
            for (final StaticAbility st : host.getStaticAbilities()) {
                if (st.checkMode(StaticAbilityMode.RaiseCost) && applies(sa, st)) {
                    raised(c, st);
                }
                if (st.checkMode(StaticAbilityMode.SetCost) && applies(sa, st)) {
                    c.least.add(st);
                }
            }
        }
    }

    /** Forge applies this discount next, one of those it still has to apply. */
    void cut(final int possible, final StaticAbility st) {
        final Changes c = paying.peek();
        if (c == null || (c.still < 0 ? possible : c.still) != possible || possible == 0) {
            return;                                               // done already: a test whether something else can be paid
        }
        c.still = possible - 1;
        open(c, c.sa);
        if (st.hasParam("UpTo")) {
            return;                                               // (it would ask the player: the cost won't add up)
        }
        final List<ManaCostShard> before = c.left.getUnpaidShards();
        final int generic = (Integer) call(REDUCE, st, c.sa, c.left, c.off);
        final List<ManaCostShard> colored = gone(before, c.left.getUnpaidShards());
        int offers = generic;
        if (colored.isEmpty()) {                                  // how much it is, were there enough to take it from
            offers = (Integer) call(REDUCE, st, c.sa, new ManaCostBeingPaid(ManaCost.get(99)), 0);
            if (offers > generic && st.hasParam("MinMana")) {
                c.capped = true;
            }
        }
        if (offers == 0 && colored.isEmpty()) {
            return;                                               // affinity with nothing to count
        }
        c.off += generic;
        c.offered += offers;
        c.why.add(change(c, "less", st, symbols(offers, colored)));
    }

    void delved(final int cards) {
        helped(cards == 0 ? null : c -> {
            c.left.decreaseGenericMana(cards);
            c.why.add(PlayReasons.reason("exile", "Delve", "{" + cards + "}"));
        });
    }

    /** Tapped for convoke, improvise or waterbend: each card pays for one symbol. */
    void tapped(final Map<Card, ManaCostShard> cards, final boolean artifacts, final boolean creatures) {
        final List<ManaCostShard> pays = new ArrayList<>(cards.values());
        final JsonArray names = new JsonArray();
        cards.keySet().forEach(card -> names.add(named.apply(card)));
        helped(pays.isEmpty() ? null : c -> {
            pays.forEach(s -> c.left.decreaseShard(s, 1));
            final long generic = pays.stream().filter(s -> s == ManaCostShard.GENERIC).count();
            final JsonObject o = PlayReasons.reason("tap", artifacts && creatures ? "Waterbend" : artifacts ? "Improvise" : "Convoke",
                    symbols((int) generic, pays.stream().filter(s -> s != ManaCostShard.GENERIC).toList()));
            o.add("cards", names);
            c.why.add(o);
        });
    }

    private void helped(final Consumer<Changes> how) {
        final Changes c = paying.peek();
        if (c != null && how != null) {
            c.helped.add(how);
        }
    }

    /** That payment is over; went: it was paid. */
    void end(final boolean went) {
        final Changes c = paying.poll();
        if (c != null && went) {
            paid.addFirst(c);
            if (paid.size() > 8) {
                paid.removeLast();                                // (the mana abilities paid for on the way, and what it's for)
            }
        }
    }

    /** What changed the cost of this, now on the stack, worked out to the end; null when no mana was asked for it. An
     *  activated ability is on the stack as a copy of the one paid for, which has lost its X by then (MagicStack.add). */
    Changes of(final SpellAbility sa) {
        final Changes c = paid.stream().filter(p -> p.sa == sa || p.sa == sa.getOriginalAbility()).findFirst().orElse(null);
        paid.clear();
        if (c == null) {
            return null;
        }
        open(c, sa);
        final int generic = c.left.getGenericManaAmount();
        c.tooMuch = c.offered > generic && !c.capped;
        c.left.decreaseGenericMana(c.off);                        // (then the rest in Forge's order)
        if (sa.isSpell() && sa.isEmerge() && sa.getSacrificedAsEmerge() != null) {
            final Card gone = sa.getSacrificedAsEmerge();
            c.left.decreaseGenericMana(gone.getCMC());
            final JsonObject o = PlayReasons.reason("sacrificed", "Emerge", "{" + gone.getCMC() + "}");
            final JsonArray names = new JsonArray();
            names.add(named.apply(gone));
            o.add("cards", names);
            c.why.add(o);
        }
        for (final StaticAbility st : c.least) {
            final int before = c.left.getConvertedManaCost();
            call(SET, st, sa, c.left);
            if (c.left.getConvertedManaCost() != before) {
                c.why.add(change(c, "set", st, "{" + st.getParam("Amount") + "}"));
            }
        }
        c.helped.forEach(h -> h.accept(c));
        return c;
    }

    /** The cost of our own that the changes are taken from, with X as announced: known only after the payment started. */
    private static void open(final Changes c, final SpellAbility sa) {
        if (c.left != null) {
            return;
        }
        c.left = new ManaCostBeingPaid(c.asked);
        if (c.left.getXcounter() > 0 && sa.getXManaCostPaid() != null) {
            c.left.setXManaCostPaid(sa.getXManaCostPaid(), sa.getXColor());
        }
        if (sa.hasParam("ReduceCost")) {                          // its own: "costs {1} less for each ..." of an ability
            final String each = sa.getParam("ReduceCost");
            final int n = forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParamOrDefault("ReduceAmount", each), sa);
            if (n > 0) {
                String amount = "{" + n + "}";
                if (sa.hasParam("ReduceAmount")) {
                    final ManaCost less = new ManaCost(String.join(" ", java.util.Collections.nCopies(n, each)));
                    c.left.subtractManaCost(less);
                    amount = less.toString();
                } else {
                    c.off += n;
                    c.offered += n;
                }
                final JsonObject o = PlayReasons.reason("less", "", amount);
                o.addProperty("own", true);
                c.why.add(o);
            }
        }
    }

    private void raised(final Changes c, final StaticAbility st) {
        final Cost by = new Cost("0", c.sa.isAbility());
        call(RAISE, by, c.sa, st);
        final ManaCost mana = by.getTotalMana();
        final StringJoiner said = new StringJoiner(", ");
        if (mana != null && !mana.isNoCost() && mana.getCMC() + mana.countX() > 0) {
            c.more += mana.getCMC();
            said.add(mana.toString());
        }
        for (final CostPart part : by.getCostParts()) {
            if (!(part instanceof CostPartMana)) {
                said.add(PlayReasons.words(part.toString()));
            }
        }
        if (said.length() == 0) {
            return;
        }
        final String modes = st.getParam("Amount");
        if (modes != null && MODES.contains(modes)) {
            c.why.add(PlayReasons.reason("additional", modes, said.toString()));
        } else {
            c.why.add(change(c, "more", st, said.toString()));
        }
    }

    // --- what is said of a change --------------------------------------------------------------------------------
    /** An ability that changed the cost: its card, or the keyword it comes from and the card that gives that. */
    private JsonObject change(final Changes c, final String why, final StaticAbility st, final String amount) {
        final Card host = st.getHostCard();
        Card by = host;
        String keyword = "";
        for (final KeywordInterface k : host.getKeywords()) {
            if (k.getStaticAbilities().contains(st)) {
                keyword = k.getTitle();
                by = k.getStatic() == null ? host : k.getStatic().getHostCard();
                break;
            }
        }
        final String name = named.apply(by);
        final JsonObject o = PlayReasons.reason(why, name, amount);
        if (by.getId() == c.sa.getHostCard().getId()) {
            o.addProperty("own", true);                           // (by number: the same card's copy may give a discount)
        }
        if (!keyword.isEmpty()) {
            o.addProperty("keyword", keyword);
        }
        if (!name.equals(ViewState.FACE_DOWN)) {
            o.addProperty("text", PlayReasons.words(st.toString()));
        }
        return o;
    }

    private static String symbols(final int generic, final Collection<ManaCostShard> shards) {
        final StringBuilder s = new StringBuilder();
        if (generic > 0 || shards.isEmpty()) {
            s.append('{').append(generic).append('}');
        }
        shards.forEach(s::append);
        return s.toString();
    }

    private static List<ManaCostShard> gone(final List<ManaCostShard> before, final List<ManaCostShard> after) {
        final List<ManaCostShard> out = new ArrayList<>(before);
        after.forEach(out::remove);
        out.removeIf(s -> s == ManaCostShard.GENERIC);
        return out;
    }

    // --- Forge's own -------------------------------------------------------------------------------------------------
    /** The cards Forge asks, in its order: the battlefield's, the stack's, the command zone's, and the one paid for. */
    private static CardCollection hosts(final Game game, final Card paidFor) {
        final CardCollection out = new CardCollection(game.getCardsIn(ZoneType.Battlefield));
        out.addAll(game.getCardsIn(ZoneType.Stack));
        out.addAll(game.getCardsIn(ZoneType.Command));
        if (!out.contains(paidFor)) {
            out.add(paidFor);
        }
        return out;
    }

    private static boolean applies(final SpellAbility sa, final StaticAbility st) {
        return (Boolean) call(APPLIES, sa, st);
    }

    private static final Method APPLIES = method("checkRequirement", SpellAbility.class, StaticAbility.class);
    private static final Method RAISE = method("applyRaiseCostAbility", Cost.class, SpellAbility.class, StaticAbility.class);
    private static final Method REDUCE = method("applyReduceCostAbility", StaticAbility.class, SpellAbility.class,
            ManaCostBeingPaid.class, int.class);
    private static final Method SET = method("applySetCostAbility", StaticAbility.class, SpellAbility.class,
            ManaCostBeingPaid.class);

    /** null when a Forge upgrade renamed it: call() then says so, and costs go back to unexplained. */
    private static Method method(final String name, final Class<?>... of) {
        try {
            final Method m = CostAdjustment.class.getDeclaredMethod(name, of);
            m.setAccessible(true);
            return m;
        } catch (final ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static Object call(final Method m, final Object... args) {
        if (m == null) {
            throw new IllegalStateException("Forge's CostAdjustment has changed");
        }
        try {
            return m.invoke(null, args);
        } catch (final InvocationTargetException e) {
            throw e.getCause() instanceof RuntimeException r ? r : new IllegalStateException(e.getCause());
        } catch (final IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
