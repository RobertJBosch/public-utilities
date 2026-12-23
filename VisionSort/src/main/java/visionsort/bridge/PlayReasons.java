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
import com.google.gson.JsonObject;

import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.GameLogEntry;
import forge.game.GameLogEntryType;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCopyService;
import forge.game.card.CardPlayOption;
import forge.game.combat.Combat;
import forge.game.cost.Cost;
import forge.game.cost.CostPayLife;
import forge.game.event.GameEvent;
import forge.game.event.GameEventAttackersDeclared;
import forge.game.event.GameEventBlockersDeclared;
import forge.game.event.GameEventLandPlayed;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordInterface;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.AlternativeCost;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityCastWithFlash;
import forge.game.staticability.StaticAbilityMode;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.item.IPaperCard;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Why a play was allowed, as facts beside the log's lines (0.19.0; VisionSort's "Why was that legal?"). Forge answers
 * only yes or no when asked whether something can be played, but each of its tests can be asked by itself, so this asks
 * them in Forge's order at the moment they're true:
 *
 *  1. when a play is chosen ({@link #chosen}: HumanController and DecisionHook, around playChosenSpellAbility), its
 *     timing, the zone and what allowed it there. The event comes too late for that: the spell is on the stack by then,
 *     so "could a sorcery be cast?" is always no;
 *  2. as it's paid for, what changed the cost ({@link CostChanges});
 *  3. on GameEventSpellAbilityCast / GameEventLandPlayed, what was paid, known only then. The note is matched by card and
 *     player, not by object: Forge may play a copy of the chosen ability (one with its kicker paid). A cast with no note
 *     is an effect's, a trigger's or a copy, each told by Forge's own flags.
 *
 * The facts are tied to the log entry itself. Forge's log formatter subscribes in Game's constructor, before this, so an
 * event's line is already the newest entry; its type and card are checked all the same, because the bridge writes lines
 * of its own (ExtraLog, ChoiceLog). By identity, so an undo that cuts the log short leaves nothing pointing at the wrong
 * line. Every other line about one card the viewer may see is a "card": its card, no reasons.
 *
 * A trigger has what set it off (TriggerCause). A card that was moved has what moved it (Moves), and each play, trigger
 * and copy a number, "n", that what it moved carries too: so a play can say what it did, and what was given up for it.
 * A step's name and a card tapped for mana are marked ("step", "mana"): what the app's log can leave out.
 *
 * An attack or a player's blocks is one line with facts for each creature (CombatReasons), noted as they're chosen too.
 *
 * An empty code means no test explained it, and is sent as that: the app says the reason isn't known. Nothing here
 * guesses.
 *
 * This only looks. It draws no random number, fires no event, writes no log line, isn't in StateSnapshot, never asks a
 * player's controller anything (an AI's goes through DecisionHook), and puts Forge's counters back (GameIds): some of
 * Forge's questions copy cards and abilities. An AI's look-ahead never reaches it. Anything that can't be read costs the
 * facts (the line keeps its card), never the game: one bridge.log line for each kind of play, once a game.
 */
final class PlayReasons {
    /** The game running now: ChoiceLog's lines are written by static methods. One game runs at a time. */
    private static volatile PlayReasons current;
    /** For the real-Forge tests only: the kinds of play whose facts throw ("cast,attack"), to see that the game doesn't
     *  mind. */
    private static final Set<String> BROKEN = Set.of(System.getProperty("visionsort.why.fail", "").split(","));

    /** The alternative costs that let a card be cast from where it is, so they're the permission as well as the cost. */
    private static final Set<AlternativeCost> FROM_ELSEWHERE = Set.of(AlternativeCost.BeamMeUp, AlternativeCost.Disturb,
            AlternativeCost.Escape, AlternativeCost.Flashback, AlternativeCost.Foretold, AlternativeCost.Harmonize,
            AlternativeCost.Mayhem, AlternativeCost.Plotted);

    private record Timing(String code, String from) {
        static final Timing NONE = new Timing("", "");
    }

    /** What let a card be played from its zone: "" (its player's hand, or not known), "command", "self", "permission",
     *  "effect" or a keyword's name; and the card behind it. */
    private record Allowed(String by, String card) {
        static final Allowed NONE = new Allowed("", "");
    }

    private record Note(int card, int player, SpellAbility sa, Timing timing, ZoneType zone, int zoneSeat,
            Allowed allowed) {}

    private final HumanGame owner;
    private final Map<GameLogEntry, JsonObject> facts = Collections.synchronizedMap(new IdentityHashMap<>());
    private final Set<String> complained = new HashSet<>();
    /** How many of the last plays are kept to tell which one moved a card: far more than a stack ever holds. */
    private static final int KEPT = 256;

    private record Numbered(SpellAbility sa, int n) {}

    private Game game;
    private Moves moves;
    private Note note;
    private int plays;                                       // the number of the last play, trigger or copy
    private final Deque<Numbered> recent = new ArrayDeque<>();
    private final Map<Long, Integer> reserved = new HashMap<>();     // the number of one being paid for, by card and player
    private final CostChanges payments = new CostChanges(this::named);
    private final CombatReasons combats = new CombatReasons(this);

    PlayReasons(final HumanGame owner) {
        this.owner = owner;
    }

    void attach(final Game g) {
        game = g;
        current = this;
        moves = Moves.attach(g, this);
        g.subscribeToEvents(this);
        g.getGameLog().addObserver((log, x) -> aboutACard());
    }

    /** The facts of these entries, oldest first, each with its place among them. */
    JsonArray of(final List<GameLogEntry> entries) {
        final JsonArray out = new JsonArray();
        for (int i = 0; i < entries.size(); i++) {
            final JsonObject o = facts.get(entries.get(i));
            if (o != null) {
                final JsonObject sent = new JsonObject();
                sent.addProperty("at", i);
                o.entrySet().forEach(e -> sent.add(e.getKey(), e.getValue()));
                out.add(sent);
            }
        }
        return out;
    }

    // --- 1. as a play is chosen ----------------------------------------------------------------------------------
    /** The player with priority chose this, and nothing of it has happened yet. */
    void chosen(final SpellAbility sa) {
        note = null;
        looking(kind(sa), sa.getHostCard(), () -> {
            final Card c = sa.getHostCard();
            final Player p = game.getPhaseHandler().getPriorityPlayer();
            if (sa.getActivatingPlayer() == null) {
                sa.setActivatingPlayer(p);                  // as Forge does first thing when it plays it
            }
            final Zone z = c.getZone();
            note = new Note(c.getId(), p.getId(), sa, timing(sa, asPlayed(sa, c, p), p, p.canCastSorcery()),
                    z == null ? null : z.getZoneType(), seat(z == null ? null : z.getPlayer()), allowed(sa, c, z, p));
        });
    }

    /** That play is over, whether it went through or not. */
    void done() {
        note = null;
        reserved.clear();
    }

    /** This player just chose their attackers, and nothing is tapped or paid yet (CombatReasons). */
    void attack(final Player p, final Combat combat) {
        combats.attack(p, combat);
    }

    void block(final Player p, final Combat combat) {
        combats.block(p, combat);
    }

    /** The card as it would be while played, as Spell.canPlayFromHost makes it: its adventure, its other face, face down. */
    private static Card asPlayed(final SpellAbility sa, final Card c, final Player p) {
        if (!sa.isSpell() || sa.hasParam("Prototype")) {    // (a prototype differs in cost and size; making it takes a timestamp)
            return c;
        }
        Card as = c;
        if (c.getController() != p) {
            as = CardCopyService.getLKICopy(c);
            as.setController(p, 0);
        }
        final Card other = sa.getAlternateHost(as);
        return other == null ? as : other;
    }

    /** Which of Forge's tests let it be played now: the card's own reason first, then the main phase, then another card. */
    private Timing timing(final SpellAbility sa, final Card c, final Player p, final boolean main) {
        if (sa.isActivatedAbility()) {
            if (sa.isPwAbility()) {
                // "its first this turn" is part of the reason; what allows a second one isn't looked for
                return !main ? flashFromAnother(sa, c, p)
                        : c.getPlaneswalkerAbilityActivated() == 0 ? new Timing("loyalty", "") : Timing.NONE;
            }
            if (sa.getRestrictions().isSorcerySpeed()) {
                return main ? new Timing("sorcery_speed", "") : flashFromAnother(sa, c, p);
            }
            return new Timing("ability", "");
        }
        if (!sa.isLandAbility() && c.isInstant()) {
            return new Timing("instant", "");
        }
        if (c.hasKeyword(Keyword.FLASH)) {
            for (final KeywordInterface k : c.getKeywords(Keyword.FLASH)) {
                if (k.getStatic() == null || k.getStatic().getHostCard().getId() == c.getId()) {
                    return new Timing("flash", "");         // its own
                }
            }
            for (final KeywordInterface k : c.getKeywords(Keyword.FLASH)) {
                return new Timing("flash", named(k.getStatic().getHostCard()));       // Teferi, Mage of Zhalfir gives it
            }
            return new Timing("flash", "");
        }
        if (main) {
            return new Timing("main", "");
        }
        final CardPlayOption o = sa.getMayPlayOption();
        if (o != null && o.isWithFlash()) {
            return flash(o.getHost(), c);
        }
        if (sa.getRestrictions().isInstantSpeed()) {
            return new Timing("flash_self", "");            // Rout, with {2} more paid
        }
        return flashFromAnother(sa, c, p);
    }

    /** The first card whose ability lets this be played as though it had flash (Leyline of Anticipation), or none. */
    private Timing flashFromAnother(final SpellAbility sa, final Card c, final Player p) {
        final Card from = Statics.first(game, (host, st) -> st.checkConditions(StaticAbilityMode.CastWithFlash)
                && StaticAbilityCastWithFlash.applyWithFlashAbility(st, sa, c, p) ? host : null, c);
        return from == null ? Timing.NONE : flash(from, c);
    }

    private Timing flash(final Card from, final Card c) {
        return from.getId() == c.getId() ? new Timing("flash_self", "") : new Timing("flash_from", named(from));
    }

    private Allowed allowed(final SpellAbility sa, final Card c, final Zone z, final Player p) {
        if (z == null || sa.isActivatedAbility() || z.is(ZoneType.Hand) && z.getPlayer() == p) {
            return Allowed.NONE;
        }
        if (z.is(ZoneType.Command) && c.isCommander() && c.getOwner() == p) {
            return new Allowed("command", "");
        }
        final AlternativeCost alt = sa.getAlternativeCost();
        if (alt != null && FROM_ELSEWHERE.contains(alt)) {
            return new Allowed(keyword(alt), "");
        }
        if (sa.isAftermath()) {
            return new Allowed("Aftermath", "");
        }
        if (sa.isOptionalCostPaid(OptionalCost.Retrace)) {
            return new Allowed(OptionalCost.Retrace.getName(), "");
        }
        if (sa.isOptionalCostPaid(OptionalCost.Jumpstart)) {
            return new Allowed(OptionalCost.Jumpstart.getName(), "");
        }
        CardPlayOption o = sa.getMayPlayOption();
        if (o == null || !o.grantsZonePermissions()) {
            o = c.mayPlay(p).stream().filter(CardPlayOption::grantsZonePermissions).findFirst().orElse(null);
        }
        if (o == null) {
            return Allowed.NONE;
        }
        final Card by = source(o.getHost());
        return by.getId() == c.getId() ? new Allowed("self", "") : new Allowed("permission", named(o.getHost()));
    }

    // --- 2. when it has been played ------------------------------------------------------------------------------
    @Subscribe
    public void onEvent(final GameEvent event) {
        if (event instanceof GameEventSpellAbilityCast cast) {
            final SpellAbilityStackInstance si = game.getStack().peek();
            final GameLogEntry e = newest();
            if (si == null || e == null || si.getId() != cast.si().getId() || e.type() != GameLogEntryType.STACK_ADD
                    || e.sourceCard() == null || e.sourceCard().getId() != cast.sa().getHostCard().getId()) {
                return;
            }
            final SpellAbility sa = si.getSpellAbility();
            final int n = numbered(sa);                      // (first: facts that fail don't renumber the plays after them)
            looking(kind(sa), sa.getHostCard(), () -> facts.put(e, onStack(sa, n)));
        } else if (event instanceof GameEventLandPlayed land) {
            final GameLogEntry e = newest();
            if (e == null || e.type() != GameLogEntryType.LAND || e.sourceCard() == null
                    || e.sourceCard().getId() != land.land().getId()) {
                return;
            }
            final Card c = game.findById(land.land().getId());
            looking("land", c, () -> facts.put(e, land(c, game.getPlayer(land.player()))));
        } else if (event instanceof GameEventAttackersDeclared a) {
            final JsonObject o = combats.attacked(game.getPlayer(a.player()), game.getCombat());
            if (o != null) {                                 // (Forge writes no line about nobody attacking)
                declared(o);
            }
        } else if (event instanceof GameEventBlockersDeclared b) {
            final JsonObject o = combats.blocked(game.getPlayer(b.defendingPlayer()), game.getCombat());
            if (o != null) {
                declared(o);
            }
        }
    }

    private void declared(final JsonObject o) {
        final GameLogEntry e = newest();
        if (e != null && e.type() == GameLogEntryType.COMBAT) {
            facts.put(e, o);
        }
    }

    private static String kind(final SpellAbility sa) {
        return sa.isCopied() ? "copy" : sa.isTrigger() ? "trigger" : sa.isLandAbility() ? "land"
                : sa.isSpell() ? "cast" : "activate";
    }

    /** This play's number: the one kept for it as it was paid for, or the next. */
    private int numbered(final SpellAbility sa) {
        final Integer promised = reserved.remove(key(sa.getHostCard(), sa.getActivatingPlayer()));
        final int n = promised == null ? ++plays : promised;
        recent.addLast(new Numbered(unwrapped(sa), n));
        if (recent.size() > KEPT) {
            recent.removeFirst();
        }
        return n;
    }

    private JsonObject onStack(final SpellAbility sa, final int number) {
        final String kind = kind(sa);
        final Card c = sa.getHostCard();
        final Player p = sa.getActivatingPlayer();
        final JsonObject o = about(kind, c);
        o.addProperty("seat", seat(p));
        o.addProperty("n", number);
        final boolean seen = o.has("card");
        if (kind.equals("copy")) {
            return o;
        }
        if (seen && !kind.equals("cast")) {
            o.addProperty("text", words(kind.equals("trigger") ? sa.getTrigger().toString() : sa.toString()));
        }
        if (kind.equals("trigger")) {
            final JsonObject cause = TriggerCause.of(game, sa, this::named, this::seat);
            if (cause != null) {
                o.add("cause", cause);
            }
            return o;
        }
        final Note n = noteFor(c, p, sa);
        final SpellAbility by = sa.isCastFromPlayEffect() ? game.getStack().getResolvingAbility() : null;
        Timing t = n == null ? Timing.NONE : n.timing();
        if (sa.isCastFromPlayEffect()) {
            t = new Timing("effect", by == null ? "" : named(by.getHostCard()));
        } else if (n != null && t.code().isEmpty()) {
            t = timing(sa, c, p, false);          // what only its choices tell: Rout's {2}, a target that gives it flash
        }
        final Zone from = c.getCastFrom();
        final ZoneType zone = n != null ? n.zone() : kind.equals("cast") && from != null ? from.getZoneType() : null;
        Allowed a = n == null ? Allowed.NONE : n.allowed();
        if (sa.isCastFromPlayEffect()) {
            a = new Allowed("effect", t.from());
        } else if (n != null && a.by().isEmpty() && zone != ZoneType.Hand) {
            a = allowed(sa, c, zone == null || n.zoneSeat() < 0 ? null
                    : game.getRegisteredPlayers().get(n.zoneSeat()).getZone(zone), p);      // retrace, jump-start
        }
        allowedBy(o, t, zone, n != null ? n.zoneSeat() : seat(from == null ? null : from.getPlayer()), a);
        if (kind.equals("cast")) {
            costs(o, sa, c, p, seen, by);
        } else {
            abilityCosts(o, sa, seen);
        }
        return o;
    }

    private JsonObject land(final Card c, final Player p) {
        final JsonObject o = about("land", c);
        o.addProperty("seat", seat(p));
        final Note n = noteFor(c, p, null);
        if (n != null) {
            allowedBy(o, n.timing(), n.zone(), n.zoneSeat(), n.allowed());
        } else {
            final SpellAbility by = game.getStack().getResolvingAbility();
            final String name = by == null ? "" : named(by.getHostCard());
            allowedBy(o, by == null ? Timing.NONE : new Timing("effect", name), null, -1,
                    by == null ? Allowed.NONE : new Allowed("effect", name));
        }
        final JsonArray count = new JsonArray();            // [this turn's how-manieth, how many they may play (0: any number)]
        count.add(p.getLandsPlayedThisTurn());
        count.add(p.getMaxLandPlaysInfinite() ? 0 : p.getMaxLandPlays());
        o.add("land", count);
        return o;
    }

    /** The note taken as this was chosen, used once; null for anything else that happens while that play goes on. */
    private Note noteFor(final Card c, final Player p, final SpellAbility sa) {
        final Note n = note;
        if (n == null || n.card() != c.getId() || n.player() != p.getId()) {
            return null;
        }
        if (sa == null ? !n.sa().isLandAbility() : sa.isCastFromPlayEffect() || sa.isSpell() != n.sa().isSpell()) {
            return null;
        }
        note = null;
        return n;
    }

    private static void allowedBy(final JsonObject o, final Timing t, final ZoneType zone, final int zoneSeat,
            final Allowed a) {
        o.addProperty("timing", t.code());
        o.addProperty("timing_from", t.from());
        o.addProperty("zone", zone == null ? "" : ViewState.zone(zone));
        o.addProperty("zone_seat", zoneSeat);
        o.addProperty("by", a.by());
        o.addProperty("by_card", a.card());
    }

    // --- what was paid -------------------------------------------------------------------------------------------
    /**
     * The printed cost, the mana paid, and each reason for a difference: an alternative cost, optional costs, the
     * commander tax or no mana cost at all, which Forge keeps, and what changed the cost as it was paid (paid()).
     */
    private void costs(final JsonObject o, final SpellAbility sa, final Card c, final Player p, final boolean seen,
            final SpellAbility by) {
        final ManaCost printed = c.getManaCost() == null || c.getManaCost().isNoCost() ? null : c.getManaCost();
        final boolean faceDown = c.isFaceDown();
        final Cost cost = sa.getPayCosts();
        final ManaCost asked = cost == null ? ManaCost.ZERO : cost.getTotalMana().isNoCost() ? ManaCost.ZERO : cost.getTotalMana();
        final JsonArray why = new JsonArray();
        final CardPlayOption option = sa.getMayPlayOption();
        final AlternativeCost alt = sa.getAlternativeCost();
        final boolean byPlayCost = asksAnotherCost(by);
        boolean known = true;                                // is the cost asked the printed one, or one with a reason?
        if (sa.hasParam("WithoutManaCost")) {
            why.add(reason("free", alt != null ? keyword(alt) : by != null ? named(by.getHostCard())
                    : option != null ? named(option.getHost()) : "", ""));
        } else if (alt != null) {
            why.add(reason("alternative", keyword(alt), said(cost)));
        } else if (faceDown) {
            why.add(reason("alternative", "", said(cost)));
        } else if (byPlayCost) {
            why.add(reason("alternative", named(by.getHostCard()), said(cost)));
        } else if (option != null && option.getAltManaCost() != null) {
            why.add(reason("alternative", named(option.getHost()), said(cost)));
        } else if (sa.isOptionalCostPaid(OptionalCost.AltCost)) {
            why.add(reason("alternative", named(c), said(cost)));
        } else {
            known = false;
        }
        boolean more = false;
        for (final OptionalCost x : sa.getOptionalCosts()) {
            if (x != OptionalCost.AltCost && x.getPip().isEmpty()) {
                why.add(reason("additional", x == OptionalCost.Generic ? "" : x.getName(), price(c, x)));
                more = true;
            }
        }
        for (final Keyword k : sa.getOptionalKeywords()) {
            final int times = sa.getOptionalKeywordAmount(k);
            if (times > 0) {
                final JsonObject r = reason("additional", k.toString(), price(c, k, 1));
                r.addProperty("times", times);
                why.add(r);
                more = true;
            }
        }
        if (!known && !more) {
            known = printed != null && asked.getCMC() == printed.getCMC() && asked.countX() == printed.countX();
        } else {
            known = true;
        }
        int tax = 0;
        if (c.isCommander() && c.getCastFrom() != null && c.getCastFrom().is(ZoneType.Command) && !faceDown) {
            final int casts = p.getCommanderCast(c);         // before this one: Forge counts it after the event
            tax = casts * 2;
            if (tax > 0) {
                final JsonObject r = reason("tax", "", "{" + tax + "}");
                r.addProperty("times", casts);
                why.add(r);
            }
        }
        o.addProperty("cost", !seen || printed == null ? "" : printed.toString());
        paid(o, sa, asked, tax, known, why);
    }

    /** What an activated ability's mana cost was, as the ability says it, and what was paid: nothing of one without mana. */
    private void abilityCosts(final JsonObject o, final SpellAbility sa, final boolean seen) {
        final Cost cost = sa.getPayCosts();
        final ManaCost asked = cost == null || cost.getTotalMana().isNoCost() ? ManaCost.ZERO : cost.getTotalMana();
        if (asked.getCMC() > 0 || asked.countX() > 0) {
            o.addProperty("cost", seen ? asked.toString() : "");
            paid(o, sa, asked, 0, true, new JsonArray());
        }
    }

    /**
     * The mana paid, and what changed the cost, if that leads from the cost asked to it. The changes are Forge's own
     * (CostChanges); when they don't add up, or the cost asked has no reason, none is sent and it's "unexplained".
     */
    private void paid(final JsonObject o, final SpellAbility sa, final ManaCost asked, final int tax, final boolean known,
            final JsonArray why) {
        final CostChanges.Changes[] found = {null};
        looking("payment", sa.getHostCard(), () -> found[0] = payments.of(sa));
        final CostChanges.Changes c = found[0];
        final Integer x = sa.getXManaCostPaid();
        final List<Mana> mana = new ArrayList<>(sa.getPayingMana());
        final int generic = asked.getGenericCost() + (x == null ? 0 : x * asked.countX()) + tax;
        final int expected = asked.getCMC() + (x == null ? 0 : x * asked.countX()) + tax;
        boolean adds = true;
        if (known && c != null && !c.why.isEmpty() && c.asked.getCMC() == asked.getCMC() + tax + c.more()
                && covers(c.left().getConvertedManaCost(), sa, asked, mana)) {
            why.addAll(c.why);
            final List<ManaCostShard> shards = c.left().getUnpaidShards();
            shards.removeIf(s -> s == ManaCostShard.GENERIC);
            o.addProperty("paid", symbols(c.left().getGenericManaAmount(), shards));
            if (!c.over().isEmpty()) {
                o.addProperty("over", c.over());
            }
        } else {
            adds = covers(expected, sa, asked, mana);
            o.addProperty("paid", adds ? symbols(generic, shards(asked)) : covered(asked, mana));
        }
        if (x != null && asked.countX() > 0) {
            o.addProperty("x", x);
        }
        o.add("cost_why", why);
        if (!adds || !known) {
            o.addProperty("unexplained", true);
        }
    }

    /** Does this much mana pay a cost of that size? Phyrexian symbols paid with life are the cost paid as printed. */
    private static boolean covers(final int cost, final SpellAbility sa, final ManaCost asked, final List<Mana> mana) {
        final int life = cost - mana.size();
        return life == 0 || life > 0 && life <= asked.getPhyrexianCount() && sa.getSpendPhyrexianMana() == 2 * life
                && !sa.getPayCosts().hasSpecificCostType(CostPayLife.class);
    }

    // a payment, as the player's controller makes it (HumanController, DecisionHook): CostChanges follows it
    void pays(final ManaCost asked, final SpellAbility sa) {
        looking("payment", sa.getHostCard(), () -> payments.start(asked, sa));
    }

    void paid(final boolean went) {
        payments.end(went);
    }

    void discount(final int possible, final StaticAbility st) {
        looking("payment", st.getHostCard(), () -> payments.cut(possible, st));
    }

    void delved(final int cards) {
        payments.delved(cards);
    }

    void tapped(final Map<Card, ManaCostShard> cards, final boolean artifacts, final boolean creatures) {
        payments.tapped(cards, artifacts, creatures);
    }

    /** Does the effect that has it cast name a cost of its own (Amped Raptor's energy)? Its Play step may be a later one. */
    private static boolean asksAnotherCost(final SpellAbility by) {
        for (SpellAbility s = by; s != null; s = s.getSubAbility()) {
            if (s.getApi() == ApiType.Play && s.hasParam("PlayCost")) {
                return !s.getParam("PlayCost").equals("ManaCost");      // (that one is its mana cost, as printed)
            }
        }
        return false;
    }

    static JsonObject reason(final String why, final String name, final String amount) {
        final JsonObject r = new JsonObject();
        r.addProperty("why", why);
        r.addProperty("name", name);
        r.addProperty("amount", amount);
        return r;
    }

    private static String said(final Cost cost) {
        return words(cost.toSimpleString());
    }

    /** An optional cost as the card's keyword gives it ("Kicker:2 G:1 R"), "" when it isn't one. */
    private static String price(final Card c, final OptionalCost x) {
        return switch (x) {
            case Kicker1 -> price(c, Keyword.KICKER, 1);
            case Kicker2 -> price(c, Keyword.KICKER, 2);
            case Buyback -> price(c, Keyword.BUYBACK, 1);
            case Entwine -> price(c, Keyword.ENTWINE, 1);
            default -> "";
        };
    }

    private static String price(final Card c, final Keyword k, final int nth) {
        for (final KeywordInterface i : c.getKeywords(k)) {
            final String[] parts = i.getOriginal().split(":");
            if (parts.length > nth) {
                return said(new Cost(parts[nth], false));
            }
        }
        return "";
    }

    private static List<ManaCostShard> shards(final ManaCost cost) {
        final List<ManaCostShard> out = new ArrayList<>();
        for (final ManaCostShard s : cost) {
            if (s != ManaCostShard.X) {
                out.add(s);
            }
        }
        return out;
    }

    /** The mana paid when it isn't what was asked: the cost's symbols it covers, and the rest as a number. */
    private static String covered(final ManaCost asked, final List<Mana> mana) {
        final List<Mana> left = new ArrayList<>(mana);
        final List<ManaCostShard> paid = new ArrayList<>();
        for (final ManaCostShard s : shards(asked)) {
            for (final Mana m : left) {
                if (s.canBePaidWithManaOfColor(m.getColor())) {
                    paid.add(s);
                    left.remove(m);
                    break;
                }
            }
        }
        return symbols(left.size(), paid);
    }

    private static String symbols(final int generic, final List<ManaCostShard> shards) {
        final StringBuilder s = new StringBuilder();
        if (generic > 0 || shards.isEmpty()) {
            s.append('{').append(generic).append('}');
        }
        shards.forEach(s::append);
        return s.toString();
    }

    private static String keyword(final AlternativeCost alt) {
        return switch (alt) {                                // as the rules head them ("702.143. Foretell")
            case BeamMeUp -> "Beam me up";
            case Foretold -> "Foretell";
            case MTMtE -> "More Than Meets the Eye";
            case Plotted -> "Plot";
            case WebSlinging -> "Web-slinging";
            default -> alt.name();
        };
    }

    // --- what moved a card (Moves) -------------------------------------------------------------------------------
    /**
     * The ability a card was moved by, or was given up to pay for: {"kind", "name", "card"?, "seat", "text"?, "cause"?,
     * "n"?}. n is its line's, the play's number; one still being paid for has no line yet, so its number is kept for it.
     */
    JsonObject origin(final SpellAbility cause, final boolean paying) {
        final SpellAbility root = cause.getRootAbility();
        final Card c = root.getHostCard();
        final String kind = root.isReplacementAbility() ? "replacement" : kind(root);
        final JsonObject o = about(kind, c);
        o.addProperty("name", named(c));                    // (public even when the card has gone to a hidden zone since)
        o.addProperty("seat", seat(root.getActivatingPlayer()));
        if (o.has("card") && (kind.equals("trigger") || kind.equals("activate"))) {
            o.addProperty("text", words(kind.equals("trigger") ? root.getTrigger().toString() : root.toString()));
        }
        if (kind.equals("trigger")) {
            final JsonObject set = TriggerCause.of(game, root, this::named, this::seat);
            if (set != null) {
                o.add("cause", set);
            }
        }
        final int n = number(root, paying);
        if (n > 0) {
            o.addProperty("n", n);
        }
        return o;
    }

    /** On the stack a trigger is a wrapper around the ability that does the work, which is the one a move or a change is by. */
    private static SpellAbility unwrapped(final SpellAbility sa) {
        return sa instanceof WrappedAbility w ? w.getWrappedAbility() : sa;
    }

    private int number(final SpellAbility root, final boolean paying) {
        for (final Numbered r : recent) {
            if (r.sa() == unwrapped(root)) {
                return r.n();
            }
        }
        if (!paying || root.isManaAbility() || root.isTrigger() || root.getActivatingPlayer() == null) {
            return 0;
        }
        return reserved.computeIfAbsent(key(root.getHostCard(), root.getActivatingPlayer()), k -> ++plays);
    }

    private static long key(final Card c, final Player p) {
        return ((long) c.getId() << 32) + (p == null ? -1 : p.getId());
    }

    /** The line just written is this one's (Moves). */
    void newestIs(final JsonObject o) {
        final GameLogEntry e = newest();
        if (e != null) {
            facts.put(e, o);
        }
    }

    // --- any other line about one card ---------------------------------------------------------------------------
    /** The log has a new line (or lost its last ones: an undo): if Forge says which card it's about, keep that. */
    private void aboutACard() {
        final GameLogEntry e = newest();
        if (e == null || facts.containsKey(e)) {
            return;
        }
        final JsonObject move = moves.about(e);
        if (move != null) {
            facts.put(e, move);
        } else if (e.type() == GameLogEntryType.PHASE || e.type() == GameLogEntryType.MANA) {
            final JsonObject o = new JsonObject();           // what the log can leave out
            o.addProperty("kind", e.type() == GameLogEntryType.PHASE ? "step" : "mana");
            facts.put(e, o);
        } else if (e.sourceCard() != null) {
            final Card c = game.findById(e.sourceCard().getId());
            looking("card", c, () -> card(e, c));
        }
    }

    /** The line of ours just written (ExtraLog, ChoiceLog) is about this card. */
    static void about(final Game g, final Card c) {
        final PlayReasons r = current;
        if (r != null && r.game == g) {
            final GameLogEntry e = r.newest();
            r.looking("card", c, () -> r.card(e, c));
        }
    }

    private void card(final GameLogEntry e, final Card c) {
        if (e != null && c != null && sees(c)) {             // one you may not see: a line with nothing to open
            facts.put(e, about("card", c));
        }
    }

    // --- shared --------------------------------------------------------------------------------------------------
    private GameLogEntry newest() {
        final List<GameLogEntry> all = game.getGameLog().getAllEntries();
        return all.isEmpty() ? null : all.get(all.size() - 1);
    }

    /** The card a line is about: its number, name and printing if the viewer may see it, else no more than that. */
    JsonObject about(final String kind, final Card c) {
        final JsonObject o = new JsonObject();
        o.addProperty("kind", kind);
        return describe(o, c);
    }

    JsonObject describe(final JsonObject o, final Card c) {
        final Card real = source(c);
        if (!sees(real)) {
            o.addProperty("name", ViewState.FACE_DOWN);
            return o;
        }
        o.addProperty("card", real.getId());
        o.addProperty("name", ViewState.nameOf(real, owner.viewer()));
        final IPaperCard paper = real.getPaperCard();
        o.addProperty("set", paper == null || paper.getEdition() == null ? "" : paper.getEdition());
        o.addProperty("number", paper == null || paper.getCollectorNumber() == null ? "" : paper.getCollectorNumber());
        if (real.isToken()) {
            o.addProperty("token", true);                    // (its name alone could be another card's)
        }
        return o;
    }

    /** The card behind an effect Forge keeps as a card of its own ("Gonti, Lord of Luxury's Effect", an emblem). */
    static Card source(final Card c) {
        return c.isImmutable() && c.getEffectSource() != null ? c.getEffectSource() : c;
    }

    /** The one test for a hidden card, the state's own. */
    private boolean sees(final Card c) {
        return ViewState.sees(c, owner.viewer(), owner.showsHands());
    }

    /** A card that allowed something. An effect's is public (its effect sits in the command zone, by name), so where the
     *  card has gone since doesn't matter - only whether it's face down. */
    String named(final Card c) {
        final Card real = source(c);
        return real != c || sees(c) ? ViewState.nameOf(real, owner.viewer()) : ViewState.FACE_DOWN;
    }

    /** Who the facts are for: the player at the table, or the seat a watched game is seen from. */
    Player viewer() {
        return owner.viewer();
    }

    int seat(final Player p) {
        return p == null ? -1 : ViewState.seatOf(game.getRegisteredPlayers(), p);
    }

    static String words(final String s) {
        return HumanSeat.withoutIds(HumanSeat.clean(s));
    }

    void looking(final String kind, final Card c, final Runnable look) {
        final int[] ids = GameIds.mark();
        try {
            if (BROKEN.contains(kind)) {
                throw new IllegalStateException("asked to fail");
            }
            look.run();
        } catch (final RuntimeException | LinkageError e) {
            if (complained.add(kind)) {
                System.err.println("VisionSort why: couldn't read the facts of this " + kind + ": "
                        + (c == null ? "no card" : named(c) + " (" + c.getId() + ")") + ": " + e);
            }
        } finally {
            GameIds.restore(ids);
        }
    }
}
