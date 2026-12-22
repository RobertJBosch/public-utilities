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

import forge.game.Game;
import forge.game.GameLogEntry;
import forge.game.GameLogEntryType;
import forge.game.GameStage;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.cost.CostPartWithList;
import forge.game.event.GameEventAddLog;
import forge.game.event.GameEventAttackersDeclared;
import forge.game.event.GameEventBlockersDeclared;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventCardDamaged;
import forge.game.event.GameEventCardDestroyed;
import forge.game.event.GameEventCardForetold;
import forge.game.event.GameEventCardModeChosen;
import forge.game.event.GameEventCardPlotted;
import forge.game.event.GameEventCardSacrificed;
import forge.game.event.GameEventDayTimeChanged;
import forge.game.event.GameEventDoorChanged;
import forge.game.event.GameEventGameOutcome;
import forge.game.event.GameEventLandPlayed;
import forge.game.event.GameEventPlayerControl;
import forge.game.event.GameEventPlayerDamaged;
import forge.game.event.GameEventPlayerLivesChanged;
import forge.game.event.GameEventPlayerPoisoned;
import forge.game.event.GameEventPlayerRadiation;
import forge.game.event.GameEventRandomLog;
import forge.game.event.GameEventScry;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.event.GameEventSpellResolved;
import forge.game.event.GameEventSurveil;
import forge.game.event.GameEventTurnBegan;
import forge.game.event.GameEventTurnPhase;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.CostPaymentStack;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Where cards go, and what sent them there (0.19.0; the user's own game: Birthing Pod found Junji, Meren of Clan Nel Toth
 * returned Cankerbloom, and the log said neither). Forge logs one kind of move, from the battlefield to the graveyard or
 * exile. Here every move gets a line in the game's log, but for a short list ({@link #toldAlready}) whose own line tells
 * it: "Birthing Pod put Junji, the Midnight Sky onto the battlefield from eggman's library."
 *
 * The cause is the one Forge moves the card with. Its event leaves that out, so WorkClock's agent makes
 * GameAction.changeZone call {@link #moving} first. What's resolving wouldn't do: Murder resolves while Banisher Priest's
 * prisoner comes back. How it went is Forge's word as well: a sacrifice and a destruction are events fired just before the
 * move, a cost is on its payment stack, a discard is in the move's parameters. Without a cause the line says where the
 * card went and no more.
 *
 * A move that's replaced (Rest in Peace) is changeZone inside changeZone for the same card: the outer one says what
 * happened to it, the inner one ("via") where it went instead.
 *
 * Cards moved together share a line. They're held until something else is logged or a player is asked something, both of
 * which come at the same places when the game is replayed. EventBus calls a listener for one kind of event before one for
 * all of them (Forge's log formatter), so what's held is written ahead of the line that event brings.
 *
 * A card's name is the one the viewer could see before the move, or can as the line is written (PlayReasons' test): one
 * that went from a library to another player's hand is counted, not named. As it's written and not as it arrives, for
 * Forge exiles a card face up and turns it down a moment later (Necropotence). This only looks: it draws no random number, fires no event, and
 * puts Forge's counters back (PlayReasons.looking). An AI's look-ahead plays on a copy of the game, which isn't listened to.
 */
public final class Moves {
    /** How many names one line gives before "and 9 more". */
    private static final int NAMES = 12;
    /** Zones that are Forge's bookkeeping, not places in the game. */
    private static final Set<ZoneType> INTERNAL = EnumSet.of(ZoneType.None, ZoneType.Merged,
            ZoneType.Flashback, ZoneType.Subgame);
    private static volatile Moves current;

    /** One move Forge has begun: what its event won't say. ref: the card as the viewer saw it before, or null. */
    private static final class Moving {
        SpellAbility cause;
        JsonObject by;                 // the cause as a WHY has it, taken before the move: the card may be the one that goes
        String via = "";               // the card that sent it elsewhere (a replacement effect's)
        boolean paying;
        boolean sacrificed;
        boolean destroyed;
        boolean discarded;
        boolean drawn;
        boolean milled;
        JsonObject ref;
        String exiledWith = "";
    }

    /** A card in the line that's held. ref: as it was seen before the move or after it, or null; before: it was seen before. */
    private record Gone(Card card, JsonObject ref, boolean before) {
    }

    /** What the cards of one line have in common. */
    private record Same(SpellAbility cause, String via, String how, boolean paying, String exiledWith,
            ZoneType from, int fromSeat, ZoneType to, int toSeat) {
        /** By identity: two abilities of two cards may count as equal to Forge. */
        boolean like(final Same o) {
            return cause == o.cause && via.equals(o.via) && how.equals(o.how) && paying == o.paying
                    && exiledWith.equals(o.exiledWith) && from == o.from && fromSeat == o.fromSeat && to == o.to
                    && toSeat == o.toSeat;
        }
    }

    private final Game game;
    private final PlayReasons reasons;               // null in a Test game: its log goes without facts
    private final Changes changes;                   // what changed besides: held and written with the moves
    private final Map<Integer, Moving> begun = new HashMap<>();
    private final Map<Integer, JsonObject> forgesOwn = new HashMap<>();     // a card -> the facts of the line Forge is about to write
    private SpellAbility lastCause;                  // the last cause put in words, for the many cards one ability moves
    private boolean lastPaying;
    private JsonObject lastBy;
    private Same held;
    private JsonObject heldBy;
    private JsonObject milledBy;
    private Same mill;                               // the cards of the "milled" line Forge is about to write: apart, for
    private final List<JsonObject> milled = new ArrayList<>();       // a replacement's own lines come between them (Rest in Peace)
    private boolean writing;                         // the line being added is ours
    private final List<Gone> cards = new ArrayList<>();
    private int sacrificed = -1;                     // the card Forge just said is being sacrificed
    private boolean destroyed;                       // Forge just said a card is being destroyed: the next one to leave
    private boolean complained;

    private Moves(final Game game, final PlayReasons reasons) {
        this.game = game;
        this.reasons = reasons;
        this.changes = Changes.attach(game, reasons, this);
    }

    static Moves attach(final Game g, final PlayReasons reasons) {
        final Moves m = new Moves(g, reasons);
        current = m;
        g.subscribeToEvents(m);
        return m;
    }

    /** What's held goes in the log now: a player is about to be asked something, or a line of ours is about to be written. */
    static void flush(final Game g) {
        final Moves m = current;
        if (m != null && m.game == g) {
            m.flushAll();
        }
    }

    // --- 1. as a move begins, called from GameAction.changeZone -----------------------------------------------------
    /** Called by Forge itself, so public, and it never throws. */
    public static void moving(final Zone from, final Zone to, final Card c, final SpellAbility cause,
            final Map<AbilityKey, Object> params) {
        final Moves m = current;
        if (m != null && c != null && c.getGame() == m.game) {
            m.safely("move", c, () -> m.begin(from, to, c, cause, params));
        }
    }

    private synchronized void begin(final Zone from, final Zone to, final Card c, final SpellAbility cause,
            final Map<AbilityKey, Object> params) {
        if (depth() < 2) {
            begun.clear();                           // (a move that came to nothing leaves its note behind)
            changes.nothingMoves();
        }
        if (changes.holds(c) || cards.stream().anyMatch(g -> !g.before() && g.card().getId() == c.getId())) {
            flushAll();                              // it goes on: what's seen of it where it is now is asked now
        }
        final Moving outer = begun.get(c.getId());
        if (outer != null) {                         // replaced: what happened to it stays, and this is where it goes
            if (cause != null && cause != outer.cause && cause.getHostCard() != null && !effectOnly(cause.getHostCard())) {
                outer.via = named(cause.getHostCard());
            }
            return;
        }
        final Moving m = new Moving();
        m.discarded = params != null && params.containsKey(AbilityKey.Discard);
        final CostPaymentStack.Entry cost = game.costPaymentStack.peek();
        final SpellAbility paid = cost == null ? null : cost.payment().getAbility();
        // most costs move their cards without a cause (a pitched card, ninjutsu, cycling, eternalize): the part being paid says so
        final SpellAbility unsaid = cause != null ? null
                : paid != null && (m.discarded || cost.cost() instanceof CostPartWithList) ? paid
                : to.is(ZoneType.Exile) && is(from, ZoneType.Graveyard) ? delving(c) : null;
        m.cause = unsaid != null ? unsaid : cause;
        m.paying = unsaid != null || cause != null && (paid != null && paid.getRootAbility() == cause.getRootAbility()
                || c.equals(cause.getSacrificedAsEmerge()) || c.equals(cause.getSacrificedAsOffering()));
        m.by = by(m.cause, m.paying);
        m.sacrificed = sacrificed == c.getId();
        m.destroyed = destroyed && !m.sacrificed && is(from, ZoneType.Battlefield);
        sacrificed = -1;
        destroyed = false;
        if (is(from, ZoneType.Library)) {
            m.drawn = to.is(ZoneType.Hand) && within("doDraw");
            m.milled = !m.drawn && within("mill");
        }
        m.ref = made(from) ? null : seen(c);
        if (is(from, ZoneType.Exile) && cause == null && c.getExiledWith() != null) {
            m.exiledWith = named(c.getExiledWith());
        }
        begun.put(c.getId(), m);
    }

    /** The spell this card is being exiled for with delve, or null. Forge moves it without a cause, but first notes it on
     *  that spell, which is on the stack already. */
    private SpellAbility delving(final Card c) {
        for (final Card spell : game.getCardsIn(ZoneType.Stack)) {
            if (spell.getDelved().contains(c)) {
                return spell.getCastSA();
            }
        }
        return null;
    }

    /** How many of these moves are going on, one inside the other. */
    private static long depth() {
        return StackWalker.getInstance().walk(s -> s.filter(f -> f.getMethodName().equals("changeZone")
                && f.getClassName().equals("forge.game.GameAction")).limit(2).count());
    }

    /** Whether the move is part of a draw or a mill: only Forge's one method for each says so. */
    private static boolean within(final String playerMethod) {
        return StackWalker.getInstance().walk(s -> s.limit(16).anyMatch(f -> f.getMethodName().equals(playerMethod)
                && f.getClassName().equals("forge.game.player.Player")));
    }

    // --- 2. when it has moved ---------------------------------------------------------------------------------------
    @Subscribe
    public void before(final GameEventCardSacrificed e) {
        sacrificed = e.card() == null ? -1 : e.card().getId();
    }

    @Subscribe
    public void before(final GameEventCardDestroyed e) {
        destroyed = true;
    }

    @Subscribe
    public void before(final GameEventCardChangeZone e) {
        final Card c = e.card() == null ? null : game.findByView(e.card());
        if (c != null && e.to() != null) {
            safely("move", c, () -> {
                moved(c, e.from() == null ? ZoneType.None : e.from().zoneType(), seat(e.from() == null ? null
                        : game.getPlayer(e.from().player())), e.to().zoneType(), seat(game.getPlayer(e.to().player())));
                arrived(c.getId());
            });
        }
    }

    private synchronized void arrived(final int card) {
        changes.arrived(card);
    }

    private synchronized void moved(final Card c, final ZoneType from, final int fromSeat, final ZoneType to, final int toSeat) {
        final Moving noted = begun.remove(c.getId());
        final Moving m = noted == null ? new Moving() : noted;
        if (toldAlready(c, from, to, m)) {
            return;
        }
        final String how = m.sacrificed ? "sacrificed" : m.destroyed ? "destroyed"
                : m.discarded ? m.cause == null && game.getPhaseHandler().is(PhaseType.CLEANUP) ? "hand_size" : "discarded"
                : m.milled ? "milled" : made(from) ? "created"
                : from == ZoneType.Stack && to == ZoneType.Graveyard && m.cause != null ? "countered"
                : m.cause == null && to == ZoneType.Command && c.isCommander() ? "commander" : "";
        final JsonObject after = seen(c);
        final JsonObject ref = after != null ? after : m.ref;       // seen where it went, or where it came from
        final Same same = new Same(m.cause, m.via, how, m.paying, m.exiledWith, from, fromSeat, to, toSeat);
        if (m.discarded || from == ZoneType.Battlefield && (to == ZoneType.Graveyard || to == ZoneType.Exile)) {
            flushAll();                              // Forge writes this one itself, next: only its facts are ours
            if (reasons != null) {
                final JsonObject facts = facts(same, m.by, ref == null ? List.of() : List.of(ref), ref == null ? 1 : 0);
                forgesOwn.put(c.getId(), facts);
            }
            return;
        }
        if (m.milled && ref != null) {
            if (mill == null) {
                mill = same;
                milledBy = m.by;
                milled.clear();
            }
            milled.add(ref);
            return;
        }
        if (held == null || !held.like(same) || changes.between()) {
            flushAll();
            held = same;
            heldBy = m.by;
        }
        cards.add(new Gone(c, ref, m.ref != null && m.ref.has("card")));
    }

    /** The moves with no line of ours. Everything else gets one. */
    private boolean toldAlready(final Card c, final ZoneType from, final ZoneType to, final Moving m) {
        return c.isImmutable()                                       // an effect Forge keeps as a card
                || game.getAge() != GameStage.Play                   // opening hands, commanders put in their zone
                || from == to                                        // put elsewhere in the same library
                || INTERNAL.contains(from) && !made(from) || INTERNAL.contains(to)
                || from == ZoneType.None && !c.isToken()
                || to == ZoneType.Stack                              // "cast"
                || from == ZoneType.Stack && m.via.isEmpty() && ofItsOwn(c, to, m)
                || m.drawn                                           // every turn, and never named
                || to == ZoneType.Battlefield && m.cause != null && m.cause.isLandAbility();               // "played"
    }

    /** A spell that resolved, or came to nothing, or couldn't be cast after all: each has its line of Forge's. */
    private static boolean ofItsOwn(final Card c, final ZoneType to, final Moving m) {
        return m.cause == null || (to == ZoneType.Battlefield || to == ZoneType.Graveyard) && m.cause.getHostCard() != null
                && m.cause.getHostCard().getId() == c.getId();
    }

    /** Whether the card is moved by its own ability. */
    private static boolean itself(final Card c, final SpellAbility cause) {
        final Card host = cause.getRootAbility().getHostCard();
        return host != null && host.getId() == c.getId();
    }

    private static boolean made(final ZoneType from) {
        return from == ZoneType.None;
    }

    private static boolean made(final Zone from) {
        return from == null || from.is(ZoneType.None);
    }

    private static boolean is(final Zone z, final ZoneType type) {
        return z != null && z.is(type);
    }

    /** The facts of the line Forge just wrote about this card, or null when it isn't about a move of ours. */
    synchronized JsonObject about(final GameLogEntry e) {
        if (writing) {
            return null;
        }
        if (e.type() == GameLogEntryType.ZONE_CHANGE && e.sourceCard() == null && mill != null && e.message().contains(" milled ")) {
            final JsonObject facts = facts(mill, milledBy, milled, 0);
            mill = null;
            return facts;
        }
        return e.sourceCard() == null || e.type() != GameLogEntryType.ZONE_CHANGE && e.type() != GameLogEntryType.DISCARD
                ? null : forgesOwn.remove(e.sourceCard().getId());
    }

    // --- 3. the line ------------------------------------------------------------------------------------------------
    synchronized void flushAll() {
        flush();
        changes.flush();
        lastCause = null;                            // (what's read of an ability is good for one go of moves)
    }

    private void flush() {
        final Same s = held;
        if (s == null) {
            return;
        }
        held = null;                                 // (first: adding the line tells whoever listens to the log)
        final List<Gone> gone = List.copyOf(cards);
        final JsonObject was = heldBy;
        cards.clear();
        heldBy = null;
        safely("move", null, () -> {
            final List<JsonObject> of = new ArrayList<>();
            JsonObject by = was;
            for (final Gone g : gone) {
                final JsonObject now = g.before() ? g.ref() : seen(g.card());
                if (now != null) {
                    of.add(now);
                    if (by != null && !by.has("card") && now.has("card") && itself(g.card(), s.cause())) {
                        by = said(s.cause(), s.paying());    // (a Leyline begins the game on the battlefield: hidden till then)
                    }
                }
            }
            final int unnamed = gone.size() - of.size();
            final JsonObject facts = facts(s, by, of, unnamed);
            write(GameLogEntryType.ZONE_CHANGE, line(s, facts, of, unnamed), facts);
        });
    }

    /** A line of ours, with its facts. */
    void write(final GameLogEntryType type, final String line, final JsonObject facts) {
        writing = true;
        game.getGameLog().add(type, line);
        writing = false;
        if (reasons != null) {
            reasons.newestIs(facts);
        }
    }

    /** Whether this card is on its way somewhere (only while it is: what's left of a move that failed goes with the next). */
    boolean arriving(final int card) {
        return begun.containsKey(card);
    }

    /** The card as the viewer saw it before the move it's in, or null. */
    JsonObject before(final int card) {
        final Moving m = begun.get(card);
        return m == null ? null : m.ref;
    }

    private JsonObject facts(final Same s, final JsonObject by, final List<JsonObject> of, final int unnamed) {
        final JsonObject o = new JsonObject();
        o.addProperty("kind", "move");
        if (of.isEmpty()) {
            o.addProperty("name", "");
        } else {
            of.get(0).entrySet().forEach(e -> o.add(e.getKey(), e.getValue()));
        }
        if (of.size() > 1) {
            final JsonArray all = new JsonArray();
            of.forEach(all::add);
            o.add("cards", all);
        }
        if (unnamed > 0) {
            o.addProperty("hidden", unnamed);
        }
        o.addProperty("from", zone(s.from()));
        o.addProperty("from_seat", s.fromSeat());
        o.addProperty("to", zone(s.to()));
        o.addProperty("to_seat", s.toSeat());
        if (!s.how().isEmpty()) {
            o.addProperty("how", s.how());
        }
        if (s.paying()) {
            o.addProperty("paying", true);
        }
        if (by != null) {
            o.add("by", by);
        }
        if (!s.via().isEmpty()) {
            o.addProperty("via", s.via());
        }
        if (!s.exiledWith().isEmpty()) {
            o.addProperty("exiled_with", s.exiledWith());
        }
        return o;
    }

    /**
     * "Birthing Pod put Junji, the Midnight Sky onto the battlefield from eggman's library." The card that sent it
     * elsewhere (via) is the one that did it: "Rest in Peace exiled Opt from your library". A card that moves itself is
     * said without a doer.
     */
    private String line(final Same s, final JsonObject facts, final List<JsonObject> of, final int unnamed) {
        final List<String> names = of.stream().map(o -> o.get("name").getAsString()).toList();
        final int n = names.size() + unnamed;
        final JsonObject mover = facts.getAsJsonObject("by");
        final boolean itself = mover != null && mover.has("card") && of.size() == 1 && unnamed == 0
                && mover.get("card").equals(of.get(0).get("card"));
        final boolean ownVia = n == 1 && names.contains(s.via());          // (flashback: "Lingering Souls was exiled")
        final String by = !s.via().isEmpty() ? ownVia ? "" : s.via()
                : mover == null || itself && !s.paying() ? "" : mover.get("name").getAsString();
        final String what = list(names, unnamed);
        final String from = where(s.from(), s.fromSeat(), s.fromSeat() == s.toSeat() && whoseMatters(s.to()));
        final String was = n == 1 ? " was " : " were ";
        if (s.how().equals("commander")) {
            return ChoiceLog.start(what) + " went to the command zone from " + where(s.from(), s.fromSeat(), false) + ".";
        }
        if (s.how().equals("countered")) {
            return ChoiceLog.start(by) + " countered " + what + ".";
        }
        final String under = s.to() == ZoneType.Battlefield && s.fromSeat() >= 0 && s.fromSeat() != s.toSeat()
                ? " under " + whose(s.toSeat()) + " control" : "";
        // the verb, and what follows the cards; "returned" is a card going back to a hand it isn't fetched to
        final String[] said = switch (s.to()) {
            case Battlefield -> made(s.from())
                    ? new String[] {"created", " under " + whose(s.toSeat()) + " control"}
                    : new String[] {"put", " onto the battlefield from " + from + under};
            case Hand -> new String[] {s.from() == ZoneType.Library || s.from() == ZoneType.Command ? "put" : "returned",
                    (s.from() == ZoneType.Library || s.from() == ZoneType.Command ? " into " : " to ") + whose(s.toSeat())
                            + " hand from " + from};
            case Exile -> new String[] {"exiled", " from " + where(s.from(), s.fromSeat(), false)};
            case Command -> new String[] {"put", " into the command zone from " + where(s.from(), s.fromSeat(), false)};
            default -> new String[] {"put", " into " + (s.toSeat() < 0 ? "the" : whose(s.toSeat())) + " " + zone(s.to())
                    + " from " + from};
        };
        if (by.isEmpty()) {
            return ChoiceLog.start(what) + was + said[0] + said[1] + ".";
        }
        return s.paying() && s.via().isEmpty()
                ? ChoiceLog.start(what) + was + said[0] + said[1] + " to pay for " + (itself ? "its own ability" : by) + "."
                : ChoiceLog.start(by) + " " + said[0] + " " + what + said[1] + ".";
    }

    private static boolean whoseMatters(final ZoneType to) {
        return to != ZoneType.Battlefield && to != ZoneType.Exile && to != ZoneType.Command;
    }

    /** "the battlefield", "exile", "your library"; same: whose it is has just been said ("to your hand from the graveyard"). */
    private String where(final ZoneType z, final int seat, final boolean same) {
        return switch (z) {
            case Battlefield -> "the battlefield";
            case Exile -> "exile";
            case Stack -> "the stack";
            case Command -> "the command zone";
            default -> (same || seat < 0 ? "the" : whose(seat)) + " " + zone(z);
        };
    }

    /** "Forest, Insect (5) and 2 cards": each name once with its number. */
    static String list(final List<String> names, final int unnamed) {
        final Map<String, Integer> times = new LinkedHashMap<>();
        names.forEach(n -> times.merge(n, 1, Integer::sum));
        final List<String> said = new ArrayList<>();
        times.forEach((name, n) -> said.add(n == 1 ? name : name.equals(ViewState.FACE_DOWN)
                ? n + " face-down cards" : name + " (" + n + ")"));
        if (said.size() > NAMES) {
            final int more = said.size() - NAMES;
            said.subList(NAMES, said.size()).clear();
            said.add(more + " more");
        }
        if (unnamed > 0) {
            said.add(unnamed == 1 ? "a card" : unnamed + " cards");
        }
        return said.size() == 1 ? said.get(0)
                : String.join(", ", said.subList(0, said.size() - 1)) + " and " + said.get(said.size() - 1);
    }

    private static String zone(final ZoneType z) {
        return z == ZoneType.None ? "" : z.name().toLowerCase(Locale.ROOT);
    }

    private String whose(final int seat) {
        return ChoiceLog.whose(game.getRegisteredPlayers().get(seat));
    }

    int seat(final Player p) {
        return p == null ? -1 : ViewState.seatOf(game.getRegisteredPlayers(), p);
    }

    // --- who may see what: PlayReasons' word for it, and in a Test game nobody sees a hand, a library or a face-down card
    /** The card as a WHY has it, or null for one the viewer can't see where it is now. */
    JsonObject seen(final Card c) {
        if (reasons != null) {
            final JsonObject o = reasons.about("move", c);
            return o.has("card") ? o : c.isInZone(ZoneType.Hand) || c.isInZone(ZoneType.Library) ? null : o;
        }
        if (c.isInZone(ZoneType.Hand) || c.isInZone(ZoneType.Library)) {
            return null;
        }
        final JsonObject o = new JsonObject();
        o.addProperty("name", ChoiceLog.named(c));
        return o;
    }

    /** The card behind a WHY's `by` when no ability did it (a static ability's). */
    JsonObject card(final String kind, final Card c) {
        if (reasons != null) {
            return reasons.about(kind, c);
        }
        final JsonObject o = new JsonObject();
        o.addProperty("name", named(c));
        return o;
    }

    String named(final Card c) {
        return reasons != null ? reasons.named(c) : ChoiceLog.named(c);
    }

    JsonObject by(final SpellAbility cause, final boolean paying) {
        if (cause == null || cause != lastCause || paying != lastPaying) {
            lastCause = cause;
            lastPaying = paying;
            lastBy = said(cause, paying);
        }
        return lastBy;
    }

    private JsonObject said(final SpellAbility cause, final boolean paying) {
        if (cause == null || cause.getRootAbility().getHostCard() == null || effectOnly(cause.getRootAbility().getHostCard())) {
            return null;
        }
        if (reasons != null) {
            return reasons.origin(cause, paying);
        }
        final JsonObject o = new JsonObject();
        o.addProperty("name", named(cause.getRootAbility().getHostCard()));
        return o;
    }

    /**
     * An effect Forge keeps as a card with no card behind it and a name of its own making ("Commander Effect", "Keyword
     * Effects"). The Ring, The Monarch, The Initiative and Radiation are kept so too, but those a player knows: seen in a
     * saved game, the discard of a Ring-bearer's attack was nobody's.
     */
    private static boolean effectOnly(final Card host) {
        return host.isImmutable() && host.getEffectSource() == null && host.getName().contains("Effect");
    }

    void safely(final String kind, final Card c, final Runnable look) {
        if (reasons != null) {
            reasons.looking(kind, c, look);
            return;
        }
        final int[] ids = GameIds.mark();
        try {
            look.run();
        } catch (final RuntimeException | LinkageError e) {
            if (!complained) {
                complained = true;
                System.err.println("VisionSort log: couldn't say where " + (c == null ? "cards" : "card " + c.getId())
                        + " went: " + e);
            }
        } finally {
            GameIds.restore(ids);
        }
    }

    // --- every event Forge's formatter writes a line for: what's held goes first ------------------------------------
    @Subscribe
    public void before(final GameEventAddLog e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventAttackersDeclared e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventBlockersDeclared e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventCardDamaged e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventCardForetold e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventCardModeChosen e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventCardPlotted e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventDayTimeChanged e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventDoorChanged e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventGameOutcome e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventLandPlayed e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventPlayerControl e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventPlayerDamaged e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventPlayerLivesChanged e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventPlayerPoisoned e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventPlayerRadiation e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventRandomLog e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventScry e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventSpellAbilityCast e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventSpellResolved e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventSurveil e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventTurnBegan e) {
        flushAll();
    }

    @Subscribe
    public void before(final GameEventTurnPhase e) {
        flushAll();
    }
}
