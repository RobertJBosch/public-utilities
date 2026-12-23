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
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import forge.GameCommand;
import forge.game.Game;
import forge.game.GameEntityView;
import forge.game.GameLogEntryType;
import forge.game.GameStage;
import forge.game.StaticEffect;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCloneStates;
import forge.game.card.CardView;
import forge.game.card.CounterEnumType;
import forge.game.card.CounterType;
import forge.game.event.GameEventCardAttachment;
import forge.game.event.GameEventCardCounters;
import forge.game.event.GameEventCardPhased;
import forge.game.event.GameEventCardRegenerated;
import forge.game.event.GameEventCardStatsChanged;
import forge.game.event.GameEventCardTapped;
import forge.game.event.GameEventFlipCoin;
import forge.game.event.GameEventPlayerCounters;
import forge.game.event.GameEventRollDice;
import forge.game.event.GameEventShuffle;
import forge.game.event.GameEventSpeedChanged;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbility;
import forge.game.zone.CostPaymentStack;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What changed on the board and what changed it (0.19.0; the user, shown the events the log still dropped: "add all
 * ten"): counters on cards and players, control, attachments, dice and coins, the monarch and the initiative, copies,
 * phasing, regeneration and speed. Three more are for "Show everything" alone, so they're written only when someone gets
 * the facts that say so: shuffles, cards tapped or untapped by an effect, and power, toughness and keywords.
 *
 * Forge's events don't say what caused these, and what's resolving on the stack wouldn't do (Moves has why). But Forge
 * carries out every ability in one method, AbilityUtils.resolveApiAbility, one call inside the other for an ability
 * inside an ability. WorkClock's agent has it note its ability under how deep it is ({@link #resolving}); a change then
 * looks for the nearest call that tells ({@link #source}): that method, the payment of a cost, the end of an effect, or
 * a static ability. None of them (a Saga's counter each turn, combat damage to a planeswalker): the line has no cause.
 * Four things fire no event at all, and the agent has their own methods tell it here.
 *
 * The same change by the same thing shares a line. Lines are held and written with Moves', after the moves held with
 * them, and what happens to a card while it moves (it enters with counters, as a copy, attached) waits until it's there:
 * only then can it be named. Like Moves this only looks: no random number, no event, and Forge's counters put back.
 */
public final class Changes {
    private static volatile Changes current;
    /** What only "Show everything" has. */
    static final Set<String> QUIET = Set.of("shuffled", "tapped", "untapped", "stats");
    /** The effects whose doing is power, toughness and keywords. */
    private static final Set<ApiType> STRENGTH = EnumSet.of(ApiType.Pump, ApiType.PumpAll, ApiType.Animate,
            ApiType.AnimateAll, ApiType.Debuff, ApiType.Protection, ApiType.ProtectionAll);

    /** What did it: an ability (cause), the payment for one, a static ability's card, the end of an effect or nothing
     *  known. moving: it happened inside a move. */
    private record Source(SpellAbility cause, boolean paying, boolean isStatic, boolean ended, boolean moving,
            boolean restoring) {
    }

    /** The player an ability gives a card to. */
    private record Given(Player to, Source by) {
    }

    /** What the cards of one line have in common; said: the facts that go with `what`. */
    private record Same(String what, SpellAbility cause, boolean paying, boolean entered, Card giver, JsonObject said) {
        boolean like(final Same o) {
            return what.equals(o.what) && cause == o.cause && paying == o.paying && entered == o.entered
                    && giver == o.giver && said.equals(o.said);
        }
    }

    /** One card's (or player's: card null) share of a line. over: what a copy was before. */
    private static final class One {
        final Card card;
        final int was;
        int now;
        final String over;

        One(final Card card, final int was, final int now, final String over) {
            this.card = card;
            this.was = was;
            this.now = now;
            this.over = over;
        }
    }

    private record Group(Same same, JsonObject by, List<One> of) {
        boolean has(final Card c) {
            return c != null && of.stream().anyMatch(o -> o.card != null && o.card.getId() == c.getId());
        }
    }

    private record Strength(boolean creature, int power, int toughness, List<String> keywords) {
        static Strength of(final Card c) {
            final List<String> keywords = new ArrayList<>();
            for (final JsonElement k : ViewState.keywords(c)) {
                keywords.add(k.getAsString());
            }
            return new Strength(c.isCreature(), c.getNetPower(), c.getNetToughness(), keywords);
        }

        String size() {
            return creature ? power + "/" + toughness : "";
        }
    }

    private final Game game;
    private final PlayReasons reasons;               // null in a Test game
    private final Moves moves;                       // also the lock: a question flushes from its own thread
    private final List<Group> held = new ArrayList<>();
    private final Map<Integer, List<Runnable>> waiting = new HashMap<>();      // a card that's moving -> what to tell once it's there
    private final List<SpellAbility> resolving = new ArrayList<>();            // by how deep it is, from 1
    private final Map<Integer, Deque<String>> copies = new HashMap<>();    // a card that's a copy -> of what, the last on top
    private final Map<Integer, Given> given = new HashMap<>();             // a card an ability gave to a player, not there yet
    private Player roller;
    private SpellAbility strengthens;                // the pump being carried out, and how the board was before it
    private final Map<Card, Strength> before = new LinkedHashMap<>();
    private final Set<Card> touched = new LinkedHashSet<>();

    private Changes(final Game game, final PlayReasons reasons, final Moves moves) {
        this.game = game;
        this.reasons = reasons;
        this.moves = moves;
    }

    static Changes attach(final Game g, final PlayReasons reasons, final Moves moves) {
        final Changes c = new Changes(g, reasons, moves);
        current = c;
        g.subscribeToEvents(c);
        return c;
    }

    // --- 1. what Forge itself calls (WorkClock's agent): public, and they never throw ---------------------------------
    /** Forge begins to carry out this ability. The AI's look-ahead does so on copies of the game, thousands of times. */
    public static void resolving(final SpellAbility sa, final Game g) {
        final Changes c = current;
        if (c != null && c.game == g && sa != null) {
            c.look(sa.getHostCard(), () -> c.begin(sa));
        }
    }

    /** This permanent may be about to go to another player's side: Forge puts it where its controller is now. */
    public static void controlled(final Card card) {
        final Changes c = of(card);
        if (c != null) {
            c.look(card, () -> c.control(card));
        }
    }

    /**
     * This player will control this card. An exchange only says so, and Forge moves the permanents to their new sides the
     * next time it looks at the static abilities, when nothing tells what did it any more (seen: Confusion in the Ranks,
     * in a saved game): so who said it is noted now.
     */
    public static void given(final Card card, final Player to) {
        final Changes c = of(card);
        if (c != null && to != null) {
            c.look(card, () -> c.give(card, to));
        }
    }

    /** This card gets the characteristics of another. */
    public static void cloned(final Card card, final CardCloneStates states) {
        final Changes c = of(card);
        if (c != null && states != null && states.getOrigin() != null) {
            c.look(card, () -> c.copied(card, states.getOrigin()));
        }
    }

    public static void monarch(final Game g, final Player p) {
        named(g, p, "monarch", g == null ? null : g.getMonarch());
    }

    public static void initiative(final Game g, final Player p) {
        named(g, p, "initiative", g == null ? null : g.getHasInitiative());
    }

    /** This player rolls dice: the event that follows says only what came up. */
    public static void rolling(final Player p) {
        final Changes c = current;
        if (c != null && p != null && p.getGame() == c.game) {
            c.roller = p;
        }
    }

    private static Changes of(final Card card) {
        final Changes c = current;
        return c != null && card != null && card.getGame() == c.game ? c : null;
    }

    private static void named(final Game g, final Player p, final String what, final Player was) {
        final Changes c = current;
        if (c == null || c.game != g || p == null || p == was) {
            return;
        }
        c.look(null, () -> {
            final JsonObject said = new JsonObject();
            said.addProperty("seat", c.moves.seat(p));
            said.addProperty("from_seat", c.moves.seat(was));
            c.add(c.source(), what, said, null);
        });
    }

    // --- 2. what did it -----------------------------------------------------------------------------------------------
    private void begin(final SpellAbility sa) {
        settle();
        final int depth = (int) (long) StackWalker.getInstance().walk(s -> s.filter(Changes::carriesOut).count());
        if (depth == 1) {
            given.clear();                           // an earlier ability's: Forge has looked since
        }
        while (resolving.size() <= depth) {
            resolving.add(null);
        }
        resolving.set(depth, sa);
        if (reasons != null && STRENGTH.contains(sa.getApi())) {
            strengthens = sa;
            for (final Card c : game.getCardsIn(ZoneType.Battlefield)) {
                before.put(c, Strength.of(c));
            }
        }
    }

    private static boolean carriesOut(final StackWalker.StackFrame f) {
        return f.getMethodName().equals("resolveApiAbility") && f.getClassName().equals("forge.game.ability.AbilityUtils");
    }

    /** The nearest call that says what this change comes from. */
    private Source source() {
        final int[] depth = new int[1];              // how many abilities are being carried out
        final int[] inside = new int[1];             // and how many of them the change has around it but isn't by
        final String[] by = {""};
        final boolean[] is = new boolean[2];         // inside a move; a saved state put back
        StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(s -> {
            s.forEach(f -> {
                final String in = f.getClassName();
                final String method = f.getMethodName();
                if (!in.startsWith("forge.")) {
                    return;
                }
                if (carriesOut(f)) {
                    depth[0]++;
                    if (by[0].isEmpty()) {
                        by[0] = "effect";
                    }
                } else if (in.equals("forge.game.GameAction") && method.equals("changeZone")) {
                    is[0] = true;
                } else if (in.startsWith("forge.game.GameSnapshot") || in.startsWith("forge.game.undo.")
                        || in.startsWith("forge.ai.GameState")) {
                    is[1] = true;
                } else if (by[0].isEmpty()) {
                    by[0] = in.startsWith("forge.game.cost.") || method.startsWith("payManaCost") ? "cost"
                            : GameCommand.class.isAssignableFrom(f.getDeclaringClass())
                                    || method.startsWith("run") && method.endsWith("Commands") ? "ended"
                            : in.equals("forge.game.GameAction") && method.equals("checkStaticAbilities") ? "static"
                            : in.equals("forge.game.GameAction") && method.startsWith("checkStateEffects") ? "rules" : "";
                }
            });
            return null;
        });
        final SpellAbility around = depth[0] > 0 && depth[0] < resolving.size() ? resolving.get(depth[0]) : null;
        SpellAbility cause = by[0].equals("effect") ? around : null;
        if (by[0].equals("cost")) {
            final CostPaymentStack.Entry cost = game.costPaymentStack.peek();
            cause = cost != null && cost.payment().getAbility() != null ? cost.payment().getAbility() : around;
        }
        return new Source(cause, by[0].equals("cost") && cause != null, by[0].equals("static"), by[0].equals("ended"),
                is[0], is[1] || game.getAge() != GameStage.Play);
    }

    // --- 3. the changes -----------------------------------------------------------------------------------------------
    @Subscribe
    public void before(final GameEventCardCounters e) {
        final Card c = find(e.card());
        if (c == null || e.type() == null || e.oldValue() == e.newValue() || c.isImmutable() || c.getType().isDungeon()) {
            return;                                  // (a dungeon's room is a counter to Forge)
        }
        look(c, () -> {
            final JsonObject said = new JsonObject();
            said.addProperty("type", e.type().getName());
            said.addProperty("off", e.newValue() < e.oldValue());
            add(source(), "counters", said, new One(c, e.oldValue(), e.newValue(), ""));
        });
    }

    @Subscribe
    public void before(final GameEventPlayerCounters e) {
        final CounterType type = e.type();
        if (type == null || type.is(CounterEnumType.POISON) || type.is(CounterEnumType.RAD) || e.oldValue() == e.amount()) {
            return;                                  // (those two have Forge's own lines)
        }
        look(null, () -> {
            final JsonObject said = new JsonObject();
            said.addProperty("seat", seat(e.receiver()));
            said.addProperty("type", type.getName());
            said.addProperty("off", e.amount() < e.oldValue());
            add(source(), "player_counters", said, new One(null, e.oldValue(), e.amount(), ""));
        });
    }

    private void give(final Card c, final Player to) {
        final Source s = source();
        if (s.cause() != null) {                     // (a static ability says so again at every look: control() finds it)
            given.put(c.getId(), new Given(to, s));
        }
    }

    private void control(final Card c) {
        final Zone z = game.getZoneOf(c);
        final Player was = z == null ? null : z.getPlayer();
        final Player now = c.getController();
        if (was == null || now == null || was == now || !z.is(ZoneType.Battlefield)) {
            return;
        }
        final Given gave = given.remove(c.getId());
        final Source here = source();
        final Source s = here.cause() == null && gave != null && gave.to() == now ? gave.by() : here;
        final JsonObject said = new JsonObject();
        said.addProperty("seat", moves.seat(now));
        said.addProperty("from_seat", moves.seat(was));
        final Card giver = s.isStatic() ? giver(c) : null;
        if (now == c.getOwner() && giver == null && s.cause() == null) {
            said.addProperty("back", true);
        }
        add(s, "control", said, new One(c, 0, 0, ""), giver);
    }

    /** The card whose static ability gives control of this one (Control Magic): only when there's just one. */
    private Card giver(final Card c) {
        Card giver = null;
        for (final StaticEffect e : game.getStaticEffects().getEffects()) {
            if (e.hasParam("GainControl") && e.getAffectedCards().contains(c)) {
                if (giver != null && giver != e.getSource()) {
                    return null;
                }
                giver = e.getSource();
            }
        }
        return giver;
    }

    @Subscribe
    public void before(final GameEventCardAttachment e) {
        final Card c = find(e.equipment());
        if (c == null || c.isImmutable()) {
            return;
        }
        look(c, () -> {
            final Source s = source();
            final JsonObject said = new JsonObject();
            end(said, "from", e.oldEntity());
            if (e.newTarget() != null) {
                if (!held.isEmpty()) {               // Forge takes it off first, and says that too
                    final Group last = held.get(held.size() - 1);
                    if (last.same().what().equals("unattached") && last.same().said().equals(said)) {
                        last.of().removeIf(o -> o.card.getId() == c.getId());
                        if (last.of().isEmpty()) {
                            held.remove(last);
                        }
                    }
                }
                end(said, "to", e.newTarget());
                add(s, "attached", said, new One(c, 0, 0, ""));
                return;
            }
            // an Aura that came off goes to the graveyard, and so may the card itself: that line says it
            if (c.isAura() || s.moving() && moves.arriving(c.getId())) {
                return;
            }
            final One one = new One(c, 0, 0, "");
            if (s.moving() && e.oldEntity() instanceof CardView host && moves.arriving(host.getId())) {
                wait(host.getId(), () -> put(new Same("unattached", null, false, false, null, said), one));
            } else {
                add(s, "unattached", said, one);
            }
        });
    }

    /** What it's attached to, a card or a player, as the viewer sees it now (or did, before it left). */
    private void end(final JsonObject said, final String key, final GameEntityView at) {
        if (at instanceof PlayerView p) {
            said.addProperty(key + "_seat", seat(p));
        } else if (at instanceof CardView v) {
            final Card c = find(v);
            final JsonObject was = moves.before(v.getId());
            final JsonObject ref = was != null ? was : c == null ? null : moves.seen(c);
            final JsonObject o = new JsonObject();
            o.addProperty("name", ref == null ? "a card" : ref.get("name").getAsString());
            if (ref != null && ref.has("card")) {
                o.add("card", ref.get("card"));
            }
            said.add(key, o);
        }
    }

    private void copied(final Card c, final Card origin) {
        final Source s = source();
        if (s.cause() == null || s.cause().getApi() != ApiType.Clone || c == origin) {
            return;                                  // (Forge does prototypes and mutating this way as well)
        }
        final String of = moves.named(origin);
        copies.computeIfAbsent(c.getId(), k -> new ArrayDeque<>()).push(of);
        final JsonObject said = new JsonObject();
        said.addProperty("of", of);
        add(s, "copy", said, new One(c, 0, 0, c.isFaceDown() ? "" : c.getName()));
    }

    @Subscribe
    public void before(final GameEventCardStatsChanged e) {
        if (strengthens == null && copies.isEmpty()) {
            return;                                  // (it fires all the time)
        }
        look(null, () -> {
            Source s = null;
            for (final CardView v : e.cards()) {
                if (strengthens == null && !copies.containsKey(v.getId())) {
                    continue;
                }
                s = s == null ? source() : s;
                final Card c = find(v);
                if (c == null || s.restoring()) {
                    continue;
                }
                if (s.cause() != null && s.cause() == strengthens) {
                    touched.add(c);
                } else if (s.ended() && copies.containsKey(c.getId()) && within("forge.game.ability.effects.CloneEffect")) {
                    final Deque<String> of = copies.get(c.getId());
                    final JsonObject said = new JsonObject();
                    said.addProperty("of", of.pop());
                    said.addProperty("over", true);
                    if (of.isEmpty()) {
                        copies.remove(c.getId());
                    }
                    if (!moves.named(c).equals(said.get("of").getAsString())) {      // (a Clone of the same card still is one)
                        add(s, "copy", said, new One(c, 0, 0, ""));
                    }
                }
            }
        });
    }

    private static boolean within(final String effect) {
        return StackWalker.getInstance().walk(s -> s.anyMatch(f -> f.getClassName().startsWith(effect)));
    }

    @Subscribe
    public void before(final GameEventCardPhased e) {
        Card found = null;                           // (phased out, it's in no list Forge gives by default)
        for (final Card c : game.getCardsIncludePhasingIn(ZoneType.Battlefield)) {
            found = e.card() != null && c.getId() == e.card().getId() ? c : found;
        }
        final Card c = found;
        if (c != null) {
            look(c, () -> {
                final JsonObject said = new JsonObject();
                said.addProperty("out", e.phaseState());
                add(source(), "phased", said, new One(c, 0, 0, ""));
            });
        }
    }

    @Subscribe
    public void before(final GameEventCardRegenerated e) {
        for (final CardView v : e.cards()) {
            final Card c = find(v);
            if (c != null) {
                look(c, () -> add(source(), "regenerated", new JsonObject(), new One(c, 0, 0, "")));
            }
        }
    }

    @Subscribe
    public void before(final GameEventFlipCoin e) {
        if (!e.startingToss()) {
            look(null, () -> {
                final JsonObject said = new JsonObject();
                said.addProperty("seat", seat(e.flipper()));
                said.addProperty("heads", e.heads());
                add(source(), "coin", said, null);
            });
        }
    }

    @Subscribe
    public void before(final GameEventRollDice e) {
        if (roller == null || e.results().isEmpty()) {
            return;
        }
        look(null, () -> {
            final JsonObject said = new JsonObject();
            said.addProperty("seat", moves.seat(roller));
            said.addProperty("sides", e.sides());
            final JsonArray rolls = new JsonArray();
            e.results().forEach(rolls::add);
            said.add("rolls", rolls);
            add(source(), "dice", said, null);
        });
    }

    @Subscribe
    public void before(final GameEventSpeedChanged e) {
        look(null, () -> {
            final JsonObject said = new JsonObject();
            said.addProperty("seat", seat(e.player()));
            said.addProperty("was", e.oldValue());
            said.addProperty("now", e.newValue());
            add(source(), "speed", said, null);
        });
    }

    @Subscribe
    public void before(final GameEventShuffle e) {
        look(null, () -> {
            final JsonObject said = new JsonObject();
            said.addProperty("seat", seat(e.player()));
            add(source(), "shuffled", said, null);
        });
    }

    /** Only by an effect: attacking, mana, costs and the untap step have their own lines or need none. */
    @Subscribe
    public void before(final GameEventCardTapped e) {
        if (reasons == null) {
            return;
        }
        look(null, () -> {
            final Source s = source();
            final Card c = s.cause() == null || s.paying() || s.moving() ? null : find(e.card());
            if (c != null) {
                add(s, e.tapped() ? "tapped" : "untapped", new JsonObject(), new One(c, 0, 0, ""));
            }
        });
    }

    /** What the pump being carried out has done so far. */
    private void settle() {
        final SpellAbility by = strengthens;
        if (by == null) {
            return;
        }
        final Map<Card, Strength> had = new LinkedHashMap<>(before);
        final List<Card> changed = List.copyOf(touched);
        strengthens = null;                          // (first: a line written on the way comes back here)
        touched.clear();
        before.clear();
        for (final Card c : changed) {
            final Strength was = had.get(c);
            if (was == null || !c.isInPlay()) {
                continue;
            }
            final Strength now = Strength.of(c);
            final JsonArray gained = less(now.keywords(), was.keywords());
            final JsonArray lost = less(was.keywords(), now.keywords());
            if (now.size().equals(was.size()) && gained.isEmpty() && lost.isEmpty()) {
                continue;
            }
            final JsonObject said = new JsonObject();
            if (was.creature() == now.creature()) {                       // (a land that got hexproof is no creature after, either)
                said.addProperty("change", now.size().equals(was.size()) ? "" : signed(now.power() - was.power()) + "/"
                        + signed(now.toughness() - was.toughness()));
            } else {
                said.addProperty("size", now.size());                     // a land that's a creature now, or one that's a land again
            }
            said.add("gained", gained);
            said.add("lost", lost);
            put(new Same("stats", by, false, false, null, said), new One(c, 0, 0, now.size()));
        }
    }

    private static JsonArray less(final List<String> all, final List<String> these) {
        final JsonArray out = new JsonArray();
        all.stream().filter(k -> !these.contains(k)).forEach(out::add);
        return out;
    }

    private static String signed(final int n) {
        return n < 0 ? String.valueOf(n) : "+" + n;
    }

    // --- 4. held until there's a line to write ------------------------------------------------------------------------
    private void add(final Source s, final String what, final JsonObject said, final One one) {
        add(s, what, said, one, null);
    }

    private void add(final Source s, final String what, final JsonObject said, final One one, final Card giver) {
        if (s.restoring() || reasons == null && QUIET.contains(what)) {
            return;
        }
        final Card c = one == null ? null : one.card;
        if (c != null && s.moving() && moves.arriving(c.getId())) {     // as it enters: nothing but its own arrival to name
            wait(c.getId(), () -> put(new Same(what, null, false, true, null, said), one));
        } else {
            put(new Same(what, s.cause(), s.paying(), false, giver, said), one);
        }
    }

    private void wait(final int card, final Runnable then) {
        waiting.computeIfAbsent(card, k -> new ArrayList<>()).add(then);
    }

    /** The card is there (Moves has told it, or has it told): now what happened on its way. */
    void arrived(final int card) {
        final List<Runnable> then = waiting.remove(card);
        if (then != null) {
            then.forEach(Runnable::run);
        }
    }

    /** No move is under way: what still waits was for one that came to nothing. */
    void nothingMoves() {
        waiting.clear();
    }

    private void put(final Same same, final One one) {
        final boolean joins = one != null;           // (three coins are three lines)
        for (int i = held.size() - 1; i >= 0 && joins; i--) {
            final Group g = held.get(i);
            if (g.same().like(same)) {
                final One there = one.card == null ? g.of().get(0) : g.of().stream()
                        .filter(o -> o.card.getId() == one.card.getId()).findFirst().orElse(null);
                if (there == null) {
                    g.of().add(one);
                    return;
                }
                if (i == held.size() - 1 && there.now == one.was) {
                    there.now = one.now;             // one after another: counted together
                    return;
                }
                moves.flushAll();                    // something else happened to it in between: in order, then
                break;
            }
        }
        final List<One> of = new ArrayList<>();
        if (one != null) {
            of.add(one);
        }
        held.add(new Group(same, same.giver() != null ? moves.card("static", same.giver())
                : moves.by(same.cause(), same.paying()), of));
    }

    /** Whether a line about this card is held. */
    boolean holds(final Card c) {
        return held.stream().anyMatch(g -> g.has(c));
    }

    /** Whether anything is held but cards having entered with something: a move after it needs a line of its own. */
    boolean between() {
        return held.stream().anyMatch(g -> !g.same().entered());
    }

    void flush() {
        settle();
        if (held.isEmpty()) {
            return;
        }
        final List<Group> all = List.copyOf(held);
        held.clear();
        for (final Group g : all) {
            look(null, () -> write(g));
        }
    }

    // --- 5. the line --------------------------------------------------------------------------------------------------
    private void write(final Group g) {
        if (g.of().isEmpty()) {
            say(g, List.of(), 0, 0);
            return;
        }
        final Map<Integer, List<One>> alike = new LinkedHashMap<>();      // (Hardened Scales may give one more than another)
        g.of().forEach(o -> alike.computeIfAbsent(o.now - o.was, k -> new ArrayList<>()).add(o));
        alike.forEach((amount, of) -> {
            if (of.get(0).card == null) {
                say(g, List.of(), amount, of.get(0).now);
                return;
            }
            final List<JsonObject> refs = new ArrayList<>();
            int hidden = 0;
            for (final One o : of) {
                final JsonObject seen = moves.seen(o.card);
                if (seen == null) {
                    hidden++;
                    continue;
                }
                final JsonObject ref = seen.deepCopy();
                if (g.same().what().equals("counters")) {
                    ref.addProperty("now", o.now);
                } else if (g.same().what().equals("stats")) {
                    ref.addProperty("size", o.over);
                } else if (!o.over.isEmpty() && (ref.has("card") || reasons == null)) {
                    ref.addProperty("was", o.over);
                }
                refs.add(ref);
            }
            say(g, refs, amount, of.get(0).now, hidden);
        });
    }

    private void say(final Group g, final List<JsonObject> of, final int amount, final int now) {
        say(g, of, amount, now, 0);
    }

    private void say(final Group g, final List<JsonObject> of, final int amount, final int now, final int hidden) {
        final Same s = g.same();
        final JsonObject facts = new JsonObject();
        facts.addProperty("kind", "change");
        facts.addProperty("what", s.what());
        if (of.isEmpty()) {
            facts.addProperty("name", "");
        } else {
            of.get(0).entrySet().stream().filter(e -> !e.getKey().equals("kind")).forEach(e -> facts.add(e.getKey(), e.getValue()));
        }
        if (of.size() > 1) {
            final JsonArray all = new JsonArray();
            of.forEach(all::add);
            facts.add("cards", all);
        }
        if (hidden > 0) {
            facts.addProperty("hidden", hidden);
        }
        s.said().entrySet().forEach(e -> facts.add(e.getKey(), e.getValue()));
        if (s.what().equals("counters") || s.what().equals("player_counters")) {
            facts.remove("off");
            facts.addProperty("amount", amount);
            facts.addProperty("now", now);
        }
        if (s.entered()) {
            facts.addProperty("entered", true);
        }
        if (s.paying()) {
            facts.addProperty("paying", true);
        }
        if (g.by() != null) {
            facts.add("by", g.by());
        }
        moves.write(GameLogEntryType.STACK_RESOLVE, line(s, facts, of, amount, now, hidden), facts);
    }

    /** "Clone", or "you": who did it, "" when it isn't known or the card did it to itself. */
    private static String doer(final JsonObject facts, final List<JsonObject> of, final int hidden) {
        final JsonObject by = facts.getAsJsonObject("by");
        return by == null || of.size() == 1 && hidden == 0 && by.has("card") && by.get("card").equals(of.get(0).get("card"))
                ? "" : by.get("name").getAsString();
    }

    private String line(final Same s, final JsonObject facts, final List<JsonObject> of, final int amount, final int now,
            final int hidden) {
        final boolean one = of.size() + hidden == 1;
        final String cards = of.isEmpty() && hidden == 0 ? "" : Moves.list(of.stream().map(o -> o.get("name").getAsString()).toList(), hidden);
        final String by = doer(facts, of, hidden);
        final String pays = !s.paying() ? "" : " to pay for " + (by.isEmpty() ? facts.has("by") ? "its own ability" : "a cost" : by);
        final String were = one ? " was " : " were ";
        final JsonObject f = s.said();
        final String who = f.has("seat") ? who(f.get("seat").getAsInt()) : "";
        final String said = switch (s.what()) {
            case "counters" -> {
                final String n = counters(Math.abs(amount), f.get("type").getAsString());
                final String each = one ? "" : " each";
                final String has = one && !s.entered() ? " (now " + now + ")" : "";
                yield s.entered() ? cards + " entered with " + n + each
                        : s.paying() ? n + (Math.abs(amount) == 1 ? " was " : " were ") + (amount > 0 ? "put on " : "removed from ")
                                + (one ? "" : "each of ") + cards + pays + has
                        : by.isEmpty() ? cards + (amount > 0 ? " got " : " lost ") + n + each + has
                        : by + (amount > 0 ? " put " : " removed ") + n + (amount > 0 ? " on " : " from ")
                                + (one ? "" : "each of ") + cards + has;
            }
            case "player_counters" -> {
                final String n = counters(Math.abs(amount), f.get("type").getAsString());
                yield (s.paying() ? who + " paid " + n + (by.isEmpty() ? "" : " for " + by)
                        : by.isEmpty() ? who + (amount > 0 ? " got " : " lost ") + n
                        : amount > 0 ? by + " gave " + who + " " + n : by + " took " + n + " from " + who) + " (now " + now + ")";
            }
            case "control" -> f.has("back") ? cards + (one ? " is" : " are") + " back under " + whose(f, "seat") + " control"
                    : who + " gained control of " + whose(f, "from_seat") + " " + cards + (by.isEmpty() ? "" : " with " + by);
            case "attached" -> {
                final String to = end(f, "to");
                yield s.entered() ? cards + " entered attached to " + to
                        : f.has("from") || f.has("from_seat")
                                ? (by.isEmpty() ? cards + " moved" : by + " moved " + cards) + " from " + end(f, "from") + " to " + to
                        : by.isEmpty() ? cards + were + "attached to " + to : by + " attached " + cards + " to " + to;
            }
            case "unattached" -> by.isEmpty() ? cards + " came off " + end(f, "from")
                    : by + " took " + cards + " off " + end(f, "from");
            case "copy" -> {
                final String was = of.size() == 1 && of.get(0).has("was") ? of.get(0).get("was").getAsString() : cards;
                yield f.has("over") ? cards + (one ? " is no longer a copy of " : " are no longer copies of ") + f.get("of").getAsString()
                        : s.entered() ? was + " entered as a copy of " + f.get("of").getAsString()
                        : by.isEmpty() || one && by.equals(was) ? was + " became a copy of " + f.get("of").getAsString()
                        : by + " made " + (one ? was + " a copy of " : before(of, hidden) + " copies of ") + f.get("of").getAsString();
            }
            case "phased" -> {
                final String way = f.get("out").getAsBoolean() ? "out" : "in";
                yield by.isEmpty() ? cards + " phased " + way : by + " phased " + way + " " + cards;
            }
            case "regenerated" -> cards + " regenerated" + (by.isEmpty() ? "" : " with " + by);
            case "coin" -> who + " flipped " + (f.get("heads").getAsBoolean() ? "heads" : "tails") + (by.isEmpty() ? "" : " for " + by);
            case "dice" -> {
                final List<String> rolls = new ArrayList<>();
                f.getAsJsonArray("rolls").forEach(r -> rolls.add(r.getAsString()));
                yield who + " rolled " + (rolls.size() == 1 ? (rolls.get(0).matches("8|11|18|8\\d") ? "an " : "a ") + rolls.get(0)
                        : String.join(", ", rolls.subList(0, rolls.size() - 1)) + " and " + rolls.get(rolls.size() - 1))
                        + " (d" + f.get("sides").getAsInt() + ")" + (by.isEmpty() ? "" : " for " + by);
            }
            case "monarch" -> itself(facts) ? who + " became the monarch" : by + " made " + who + " the monarch";
            case "initiative" -> itself(facts) ? who + " took the initiative" : by + " gave " + who + " the initiative";
            case "speed" -> itself(facts) ? whose(f, "seat") + " speed is now " + f.get("now").getAsInt()
                    : by + (f.get("now").getAsInt() > f.get("was").getAsInt() ? " raised " : " lowered ") + whose(f, "seat")
                            + " speed to " + f.get("now").getAsInt();
            case "shuffled" -> by.isEmpty() ? whose(f, "seat") + " library was shuffled"
                    : by + " had " + whose(f, "seat") + " library shuffled";
            case "tapped", "untapped" -> by.isEmpty() ? cards + were + s.what() + " by its own ability"
                    : by + " " + s.what() + " " + cards;
            case "stats" -> strength(f, of, cards, by, one);
            default -> cards;
        };
        return ChoiceLog.start(said) + ".";
    }

    /** "Overrun gave Bear and Elf +3/+3 and trample", "Giant Growth gave Bear +3/+3 (now 5/5)", "Mutavault became a 2/2 creature". */
    private static String strength(final JsonObject f, final List<JsonObject> of, final String cards, final String by, final boolean one) {
        final List<String> got = new ArrayList<>();
        if (f.has("change") && !f.get("change").getAsString().isEmpty()) {
            got.add(f.get("change").getAsString());
        }
        f.getAsJsonArray("gained").forEach(k -> got.add(k.getAsString().toLowerCase(Locale.ROOT)));
        final List<String> lost = new ArrayList<>();
        f.getAsJsonArray("lost").forEach(k -> lost.add(k.getAsString().toLowerCase(Locale.ROOT)));
        final List<String> parts = new ArrayList<>();
        if (f.has("size")) {
            final String size = f.get("size").getAsString();
            parts.add((by.isEmpty() ? cards + " became " : by + " made " + cards + " ")
                    + (size.isEmpty() ? one ? "a noncreature permanent" : "noncreature permanents"
                    : one ? "a " + size + " creature" : size + " creatures") + (got.isEmpty() ? "" : " with " + Moves.list(got, 0)));
        } else if (!got.isEmpty()) {
            parts.add((by.isEmpty() ? cards + " got " : by + " gave " + cards + " ") + Moves.list(got, 0));
        }
        if (!lost.isEmpty()) {
            parts.add(parts.isEmpty() ? by.isEmpty() ? cards + " lost " + Moves.list(lost, 0)
                    : by + " took " + Moves.list(lost, 0) + " from " + cards : (by.isEmpty() ? "lost " : "took away ") + Moves.list(lost, 0));
        }
        final String now = one && of.size() == 1 && f.has("change") && !f.get("change").getAsString().isEmpty()
                ? " (now " + of.get(0).get("size").getAsString() + ")" : "";
        return String.join(" and ", parts) + now;
    }

    private static String before(final List<JsonObject> of, final int hidden) {
        return Moves.list(of.stream().map(o -> o.has("was") ? o.get("was") : o.get("name")).map(JsonElement::getAsString)
                .collect(Collectors.toList()), hidden);
    }

    /** Whether nobody is behind it but the designation's own rules, which Forge keeps as a card (The Monarch). */
    private static boolean itself(final JsonObject facts) {
        final JsonObject by = facts.getAsJsonObject("by");
        return by == null || Set.of("The Monarch", "The Initiative", "Start Your Engines!", "Max Speed!")
                .contains(by.get("name").getAsString());
    }

    /** "a +1/+1 counter", "2 loyalty counters". */
    private static String counters(final int n, final String type) {
        final String t = type.toLowerCase(Locale.ROOT);
        return n == 1 ? ("aeiou".indexOf(t.charAt(0)) < 0 ? "a " : "an ") + t + " counter" : n + " " + t + " counters";
    }

    private String end(final JsonObject f, final String key) {
        return f.has(key) ? f.getAsJsonObject(key).get("name").getAsString() : who(f.get(key + "_seat").getAsInt());
    }

    private String who(final int seat) {
        return seat < 0 ? "a player" : ChoiceLog.who(game.getRegisteredPlayers().get(seat));
    }

    private String whose(final JsonObject f, final String key) {
        final int seat = f.get(key).getAsInt();
        return seat < 0 ? "a player's" : ChoiceLog.whose(game.getRegisteredPlayers().get(seat));
    }

    // --- shared -------------------------------------------------------------------------------------------------------
    private int seat(final PlayerView p) {
        return moves.seat(p == null ? null : game.getPlayer(p));
    }

    private Card find(final CardView v) {
        return v == null ? null : game.findById(v.getId());
    }

    private void look(final Card c, final Runnable look) {
        synchronized (moves) {
            moves.safely("change", c, look);
        }
    }
}
