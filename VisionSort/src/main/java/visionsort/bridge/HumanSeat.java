/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
import javax.swing.SwingUtilities;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import forge.LobbyPlayer;
import forge.card.CardStateName;
import forge.card.MagicColor;
import forge.card.mana.ManaCostShard;
import forge.deck.CardPool;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameEntityView;
import forge.game.card.Card;
import forge.game.card.CardFaceView;
import forge.game.card.CardView;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.DelayedReveal;
import forge.game.player.IHasIcon;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.SpellAbilityView;
import forge.game.spellability.StackItemView;
import forge.game.staticability.StaticAbilityCantAttackBlock;
import forge.game.staticability.StaticAbilityMode;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.AbstractGuiGame;
import forge.gamemodes.match.Selection;
import forge.gamemodes.match.input.Input;
import forge.gamemodes.match.input.InputAttack;
import forge.gamemodes.match.input.InputBase;
import forge.gamemodes.match.input.InputBlock;
import forge.gamemodes.match.input.InputConfirm;
import forge.gamemodes.match.input.InputConfirmMulligan;
import forge.gamemodes.match.input.InputLockUI;
import forge.gamemodes.match.input.InputLondonMulligan;
import forge.gamemodes.match.input.InputPassPriority;
import forge.gamemodes.match.input.InputPayMana;
import forge.gamemodes.match.input.InputSelectTargets;
import forge.gamemodes.match.input.InputSynchronized;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeConstants;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.localinstance.skin.FSkinProp;
import forge.model.FModel;
import forge.player.PlayerControllerHuman;
import forge.trackable.TrackableCollection;
import forge.trackable.TrackableObject;
import forge.util.FSerializableFunction;
import forge.util.ITriggerEvent;

/**
 * The human seat of a play game: Forge's own human player (PlayerControllerHuman) with a GUI that
 * turns everything Forge asks into the play protocol's decisions, and the answers back into what
 * a click on Forge's own table would have done. Forge keeps the rules: it only offers what's legal,
 * and checks what it's given.
 *
 * Forge asks a human player things two ways, and both become decisions:
 *  - Inputs (priority, paying mana, targets, attackers, blockers, confirmations, mulligans, picking
 *    cards): the game thread waits on an input until it's finished. When a new input becomes the
 *    current one, the decision for it is sent. An answer is applied on Swing's event thread - where
 *    Forge's GUI clicks run - through the input's own methods (selectCard, selectPlayer,
 *    selectAbility, OK, Cancel). If the input is still waiting afterwards, Forge didn't accept the
 *    answer ("refused", with Forge's reason where it gave one, and the same decision again) or
 *    accepted part of it (a land tapped towards a cost: a new decision for what's left).
 *  - Dialogs (getChoices, order, confirm, assignCombatDamage, getAbilityToPlay...): a method call
 *    that blocks until it returns the answer. These may come from the event thread itself (picking
 *    one of a land's mana abilities happens inside a click), so their answers are handed straight to
 *    the waiting call, never queued on the event thread.
 *
 * Practice redraws, who plays first and the stops are VisionSort's (HumanController, isUiSetToSkipPhase).
 */
final class HumanSeat {
    interface Sink {
        void send(String type, JsonObject fields);
    }

    /** What the open decision is about, to apply its answer; before: how many answers were replayed before it. */
    private record Pending(int id, String kind, Input input, List<Object> options, JsonObject decision,
            CompletableFuture<JsonObject> reply, String checksum, int before) {}

    /** Where you get priority. ownSpells (respond-to-your-own): with your own item on top of the stack. */
    private record Stops(Set<PhaseType> mine, Set<PhaseType> theirs, boolean aiSpells, boolean ownSpells) {
        static Stops of(final JsonObject s) {
            return new Stops(phases(s.has("mine") ? s.getAsJsonArray("mine") : null),
                    phases(s.has("theirs") ? s.getAsJsonArray("theirs") : null),
                    !s.has("ai_spells") || s.get("ai_spells").getAsBoolean(),
                    // absent means off, as an older app sends it
                    s.has("own_spells") && s.get("own_spells").getAsBoolean());
        }
    }

    private static final ZoneType[] ACTION_ZONES = {ZoneType.Hand, ZoneType.Battlefield, ZoneType.Command,
            ZoneType.Graveyard, ZoneType.Exile};
    /** The fourth pass's walk (0.16.0, otherCards): each player's zones in this order. */
    private static final ZoneType[] OTHER_ZONES = {ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile,
            ZoneType.Command, ZoneType.Library, ZoneType.Hand};
    private static final JsonObject ABORTED = new JsonObject();
    /** How far a number with no upper limit goes (Forge's own list stops 99 past the minimum). */
    private static final int NUMBER_SPAN = 99;
    private static final Method IS_FINISHED;
    private static final Method GET_SELECTION;
    private static final Method IS_BUSY;
    private static final Field MANA_COST;
    private static final Field PAID_FOR;
    private static final Field TO_RETURN;
    private static final Field PHY_LIFE;
    /** A list of card names longer than this is a "name a card" question, not a list to pick from. */
    private static final int NAME_LIST_MAX = 60;
    private static final Field CONFIRM_CARD;
    private static final Field CONFIRM_SA;
    private static final Field AMOUNTS;
    private static final Field ACTIVATING_PLAYER;
    static {
        try {
            IS_FINISHED = InputBase.class.getDeclaredMethod("isFinished");
            IS_FINISHED.setAccessible(true);
            GET_SELECTION = InputBase.class.getDeclaredMethod("getSelection");
            GET_SELECTION.setAccessible(true);
            IS_BUSY = InputBase.class.getDeclaredMethod("isBusy");
            IS_BUSY.setAccessible(true);
            MANA_COST = InputPayMana.class.getDeclaredField("manaCost");
            MANA_COST.setAccessible(true);
            PAID_FOR = InputPayMana.class.getDeclaredField("saPaidFor");
            PAID_FOR.setAccessible(true);
            TO_RETURN = InputLondonMulligan.class.getDeclaredField("toReturn");
            TO_RETURN.setAccessible(true);
            PHY_LIFE = InputPayMana.class.getDeclaredField("phyLifeToLose");
            PHY_LIFE.setAccessible(true);
            CONFIRM_CARD = InputConfirm.class.getDeclaredField("card");
            CONFIRM_CARD.setAccessible(true);
            CONFIRM_SA = InputConfirm.class.getDeclaredField("sa");
            CONFIRM_SA.setAccessible(true);
            AMOUNTS = InputSelectTargets.class.getDeclaredField("divisionValues");
            AMOUNTS.setAccessible(true);
            ACTIVATING_PLAYER = SpellAbility.class.getDeclaredField("activatingPlayer");
            ACTIVATING_PLAYER.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);   // a Forge version whose inputs changed: the bridge can't seat a human
        }
    }

    private final Game game;
    private final Player me;
    private final List<Player> seats;
    private static final long SAY_EVERY_NS = 500_000_000L;     // a replay's progress
    private final Sink sink;
    private final HumanGame owner;
    final boolean showHands;
    final boolean redraws;
    private final Gui gui = new Gui();
    private PlayerControllerHuman controller;

    private volatile Stops stops = new Stops(Set.of(), Set.of(), true, false);

    private int nextId;
    private volatile Pending pending;
    private volatile boolean aborted;
    private volatile boolean conceded;        // you're out, and the others play on: nothing is asked any more
    // event-thread state
    private Input shown;                  // the input the last decision was about
    private TapsForCost tapping;          // your cards are being taken to help pay: a color asked meanwhile is for one of them
    private boolean applying;             // an answer is being applied: collect Forge's complaints
    private String complaint;
    private boolean awaitingAsync;        // Auto pay runs on a game thread: its result comes later
    /** For VisionSort's test: the thread that asks is held up this long each time, as on a busy PC, while Forge's own goes on. */
    private static final int HELD_UP_MS = Integer.getInteger("visionsort.asks.held", 0);
    private String prompt = "";
    private Input noMoreLife;             // a payment that didn't take another 2 life: don't offer it again
    private final String[] buttons = {"", ""};
    private final boolean[] enabled = {false, false};
    // mulligans and practice
    private int mulligans;
    private volatile boolean redrawRequested;
    volatile boolean practiceUsed;
    private final JsonArray answers = new JsonArray();
    // replaying a recorded game (walk back, resume): answers fed in silently until they run out
    private final java.util.ArrayDeque<JsonObject> replay = new java.util.ArrayDeque<>();
    private volatile boolean replaying;
    private volatile boolean resumePending;   // the replay is over: say so before the next live message
    private int replayed;
    private int toReplay;                     // the answers a replay began with (its changes of stops not counted)
    private boolean exact = true;
    private String looked;                    // the last checksum and state stopsYou compared, and whether they fitted
    private boolean lookedFits;
    private long saidAt;                      // when "replaying" last said how far the replay is (System.nanoTime)
    private final ReplayMatch numbers = new ReplayMatch();     // Forge's own numbers for its hidden effects may differ
    private final List<String> checksums = new ArrayList<>();  // this run's, for each answer replayed
    // unless-they-pay (Taxes, HumanController.payCostToPreventEffect): the tax being asked; every decision sent
    // meanwhile carries it as "unless"
    private volatile JsonObject tax;
    private int taxAsks;
    private volatile int taxSent;
    private volatile JsonObject villainous;     // the villainous choice being asked: its card and who gives it

    HumanSeat(final HumanGame owner, final Game game, final Player me, final Sink sink, final boolean showHands,
            final boolean redraws) {
        this.owner = owner;
        this.game = game;
        this.me = me;
        this.seats = game.getRegisteredPlayers();
        this.sink = sink;
        this.showHands = showHands;
        this.redraws = redraws;
        this.practiceUsed = showHands;
    }

    /** Seat Forge's human controller at this GUI (as HostedMatch.startGame does for its own). */
    void attach(final PlayerControllerHuman c) {
        controller = c;
        c.setGui(gui);
        gui.setGameView(null);
        gui.setGameView(game.getView());
        gui.setOriginalGameController(me.getView(), c);
        game.subscribeToEvents(c.getYieldController());
        // Forge's GUI conveniences that would make a game unrepeatable or slow, for this seat only: highlights and
        // suggestions come from timed scans that run the AI; the delays pace a screen we don't have
        final forge.gamemodes.match.YieldController y = c.getYieldController();
        y.setPref(FPref.UI_SHOW_ACTIONABLE_HIGHLIGHTS, "false");
        y.setPref(FPref.UI_SHOW_AUTOTAP_PREVIEW, "false");
        y.setPref(FPref.YIELD_AUTO_PASS_NO_ACTIONS, "false");
        y.setPref(FPref.YIELD_DECLINE_SCOPE_STACK_YIELD, "NEVER");
        y.setPref(FPref.YIELD_DECLINE_SCOPE_NO_ACTIONS, "NEVER");
        y.setPref(FPref.YIELD_SKIP_PHASE_DELAY, "true");
        y.setPref(FPref.YIELD_SKIP_RESOLVE_DELAY, "true");
        // These two are read from the global preferences (in memory only; never saved). Forge's undo snapshots the
        // whole game at each of your priorities - seen: 570 s of CPU on one snapshot by turn 13 of a Commander game.
        // Walking back comes from VisionSort's replays instead.
        FModel.getPreferences().setPref(FPref.UI_UNDO_MODE, ForgeConstants.UNDO_MODE_OFF);
        FModel.getPreferences().setPref(FPref.UI_MANA_LOST_PROMPT, false);
        // with this on, scry goes through manipulateCardList (a drag-and-drop list); off, it asks which cards go
        // to the bottom and in what order (many / order), which the protocol has
        FModel.getPreferences().setPref(FPref.UI_SELECT_FROM_CARD_DISPLAYS, false);
        // A new input's decision is built when the input shows its prompt (Gui.showPromptMessage): only then
        // are its buttons and selection set. Watching the input queue instead races Forge's own prompt update.
    }

    int seat() {
        return seats.indexOf(me);
    }

    JsonArray answers() {
        return answers;
    }

    /** Where you get priority. record: a change made during the game, kept in the answers in order, since
     *  it changes which decisions come next (a replay applies it at the same point). */
    void setStops(final JsonObject s, final boolean record) {
        // checked whole before anything changes or is recorded (cleanup pass 2026-11-26: an unknown phase was kept in
        // the answers first, so the save could never be resumed, and a bad "theirs" left "mine" already changed)
        final Stops now = Stops.of(s);
        if (record) {
            final JsonObject r = new JsonObject();
            for (final String k : new String[] {"mine", "theirs", "ai_spells", "own_spells"}) {
                if (s.has(k)) {
                    r.add(k, s.get(k));
                }
            }
            r.addProperty("kind", "stops");
            synchronized (this) {
                answers.add(r);
            }
        }
        if (now.ownSpells() != stops.ownSpells()) {
            System.err.println("VisionSort stops: your own spells and abilities " + (now.ownSpells() ? "stop you" : "don't stop you"));
        }
        stops = now;
    }

    /**
     * Whether you're asked at this priority. In a replay, a change of stops recorded between two answers doesn't say when
     * it was made: with the later decision open, or while the AI was still playing towards it. Taken at the first answer
     * it came a decision early (a stop turned off at the decision it had led to: that decision never came again, and the
     * replay parted there). But the record does say where you were asked next. So the changes wait for that decision, and
     * where the stops before and after them disagree, you're asked if this is the state it was asked in.
     */
    private synchronized boolean stopsYou(final java.util.function.Predicate<Stops> asks) {
        final boolean before = asks.test(stops);
        boolean one = before;                          // any of them asks
        boolean all = before;
        boolean last = before;
        JsonObject next = null;                        // the answer after the changes
        for (final JsonObject e : replay) {
            if (!"stops".equals(str(e, "kind"))) {
                next = e;
                break;
            }
            last = asks.test(Stops.of(e));
            one |= last;
            all &= last;
        }
        if (one == all) {
            return one;
        }
        if (next == null) {
            return true;                               // the end of the record: better a decision too many than one lost
        }
        if (!"priority".equals(str(next, "kind"))) {
            return false;
        }
        final String want = str(next, "checksum");
        if (want == null) {
            return last;                               // nothing to tell by
        }
        final String now = StateSnapshot.text(StateSnapshot.of(game));
        if (!(want + now).equals(looked)) {            // (Forge asks twice about a phase it skips, and a search takes a while)
            looked = want + now;
            lookedFits = fits(now, StateSnapshot.checksum(now), want);
        }
        return lookedFits;
    }

    private static Set<PhaseType> phases(final JsonArray names) {
        final Set<PhaseType> out = EnumSet.noneOf(PhaseType.class);
        if (names != null) {
            for (final JsonElement e : names) {
                final PhaseType p = ViewState.phaseType(e.getAsString());
                if (p == null) {
                    throw new IllegalArgumentException("Unknown phase " + e.getAsString());
                }
                out.add(p);
            }
        }
        return out;
    }

    /** Replay these recorded answers (the "answers" an earlier game ended with, or VisionSort's own record
     *  of them): each is checked against the decision it answers - same kind, same state checksum, the
     *  numbers of Forge's hidden effects aside (ReplayMatch) - and given silently. When they run out, or
     *  one doesn't fit (the game went differently), "resumed" says how many were replayed and whether all
     *  fitted, and the game goes on live from there. */
    void setReplay(final JsonArray entries, final int firstId, final boolean announce) {
        nextId = Math.max(0, firstId - 1);
        for (final JsonElement e : entries) {
            final JsonObject o = e.getAsJsonObject().deepCopy();
            replay.add(o);
            if ("stops".equals(str(o, "kind"))) {
                Stops.of(o);                           // one that can't be read is said now, not in the middle of the game
            } else {
                toReplay++;
            }
        }
        replaying = !replay.isEmpty();
        saidAt = System.nanoTime();
        resumePending = !replaying && announce;        // a walk back to the first decision still says so
    }

    /** Messages other than the replay's end are held back while replaying. */
    boolean quiet() {
        return replaying || resumePending;
    }

    void endReplayQuietly() {
        if (resumePending || replaying) {
            drainStops();                              // (changed after the last answer)
            if (replaying) {                           // over with answers left: not the game that was recorded
                System.err.println("VisionSort replay: the game was over after " + replayed + " of " + toReplay + " decisions");
                exact = false;
            }
            replay.clear();
            replaying = false;
            resumePending = false;
            resumed();
        }
    }

    /** This run's checksums go along: a save of the game from here on then comes from one run, and the numbers put right
     *  in this replay aren't off again from its middle on when it's next restored (design Decision 3). */
    private void resumed() {
        owner.resumed(replayed, exact, checksums, numbers.differed());
    }

    /** How far the replay is, at most twice a second: a long one takes minutes, and a short one needs no count. */
    private void sayHowFar() {
        final long now = System.nanoTime();
        if (now - saidAt < SAY_EVERY_NS) {
            return;
        }
        saidAt = now;
        final JsonObject m = new JsonObject();
        m.addProperty("done", replayed);
        m.addProperty("of", toReplay);
        sink.send("replaying", m);
    }

    /** The changes of stops made before the decision being asked: from here on they hold (stopsYou). */
    private void drainStops() {
        while (!replay.isEmpty() && "stops".equals(str(replay.peekFirst(), "kind"))) {
            setStops(replay.pollFirst(), true);
        }
        endIfDone();
    }

    private void endIfDone() {
        if (replaying && replay.isEmpty()) {
            replaying = false;
            resumePending = true;
        }
    }

    private void drift() {
        drainStops();                                  // (after a refused answer)
        exact = false;
        replay.clear();
        replaying = false;
        resumePending = true;
    }

    private static String str(final JsonObject o, final String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
    }

    boolean takeRedraw() {
        final boolean r = redrawRequested;
        redrawRequested = false;
        return r;
    }

    /** unless-they-pay: the decisions sent from now on carry this tax as "unless" (null: none); returns the one it
     *  replaces, to put back. */
    JsonObject markTax(final JsonObject t) {
        final JsonObject was = tax;
        tax = t;
        taxSent = 0;
        return was;
    }

    /** The next tax question's number in this game (its "ask"): a replay asks them again in the same order. */
    synchronized int nextTaxAsk() {
        return ++taxAsks;
    }

    /** How many decisions the tax being asked has sent (0: Forge answered it without asking). */
    int taxDecisionsSent() {
        return taxSent;
    }

    /** The decisions sent from now on ask this villainous choice (null: none): its card, as other choices send theirs,
     *  and "villainous" {"by": seat}, who gives it - the "you" of the options' words. */
    void markVillainous(final SpellAbility sa) {
        if (sa == null) {
            villainous = null;
            return;
        }
        final int by = ViewState.seatOf(seats, sa.getActivatingPlayer());
        System.err.println("villainous choice: asked for " + sa.getHostCard() + ", from seat " + by);
        final JsonObject who = new JsonObject();
        who.addProperty("by", by);
        final JsonObject v = new JsonObject();
        v.addProperty("card", sa.getHostCard().getId());
        v.addProperty("card_name", sa.getHostCard().getName());
        v.add("villainous", who);
        villainous = v;
    }

    /** The game ended while something was being asked: what Forge got then isn't an answer. */
    boolean aborted() {
        return aborted;
    }

    // --- answers in (the protocol's reader thread) -------------------------------------------------------
    void answer(final JsonObject a) {
        final Pending p = pending;
        if (p == null || !a.has("decision") || a.get("decision").getAsInt() != p.id()) {
            return;                                   // a decision that's no longer open: VisionSort's session ignores these too
        }
        if (p.reply() != null) {
            p.reply().complete(a);                    // a dialog: its own thread checks the answer
        } else {
            SwingUtilities.invokeLater(() -> apply(p, a));
        }
    }

    /** The game is ending: release any dialog that waits for an answer. Synchronized with send(): a
     * dialog being asked either sees `aborted` there or is pending here (it waited for good otherwise). */
    synchronized void abort() {
        aborted = true;
        final Pending p = pending;
        if (p != null && p.reply() != null) {
            p.reply().complete(ABORTED);
        }
    }

    /**
     * Out of a game that goes on without you (three or more players left). Forge's own concede() releases what it's
     * asking you only when the game is over, so a four-player table waited for good on the priority you conceded with.
     *
     * Only the loss itself is noted here: Forge takes you out at its next check of state-based actions, on the game's own
     * thread. Taking your cards out from this one would change the board under an AI that's thinking.
     */
    void concede() {
        System.err.println("VisionSort concede: out of a game the others play on");
        me.concede();
        conceded = true;
        abort();                                      // a dialog takes Forge's default
        SwingUtilities.invokeLater(this::giveUp);
    }

    /** On the event thread: whatever Forge is asking you now is given up, as is anything it asks until it has taken you
     *  out. Ended the input's own way: a choice of targets that's only released counts as made, and is asked again. */
    private void giveUp() {
        final Input in = top();
        if (game.isGameOver() || !(in instanceof InputSynchronized waits) || finished(in) || busy(in)) {
            return;                                   // (busy: the payment under way shows its prompt when it's done)
        }
        if (in instanceof InputAttack || in instanceof InputBlock) {
            // Forge declares again until the declaration is legal: a creature of yours that has to attack would ask for
            // good, so you leave now. The game's thread is waiting on this very input. Forge keeps what has to attack
            // from the combat's start: counted again, or it goes on asking for creatures that are gone.
            game.getAction().checkGameOverCondition();
            if (in instanceof InputAttack && game.getCombat() != null) {
                game.getCombat().initConstraints();
            }
        }
        if (in instanceof InputConfirmMulligan) {
            in.selectButtonOK();                      // keep: a mulligan would ask about the next hand
        } else if (!(in instanceof InputPassPriority || in instanceof InputAttack || in instanceof InputBlock
                || in instanceof InputPayMana)) {
            in.selectButtonCancel();
        }
        if (!finished(in)) {
            waits.stop();
        }
    }

    // --- decisions out ------------------------------------------------------------------------------------
    private synchronized int send(final String kind, final String text, final JsonObject fields, final Input input,
            final List<Object> options, final CompletableFuture<JsonObject> reply, final int reuse) {
        Moves.flush(game);                           // a replay asks here too, so its log breaks at the same places
        final int id = reuse > 0 ? reuse : ++nextId;
        final JsonObject d = new JsonObject();
        d.addProperty("id", id);
        d.addProperty("kind", kind);
        d.addProperty("seat", seat());
        d.addProperty("prompt", text);
        fields.entrySet().forEach(e -> d.add(e.getKey(), e.getValue()));
        final JsonObject t = tax;
        if (t != null) {
            d.add("unless", t);
            taxSent++;
        }
        final JsonObject v = villainous;
        if (v != null) {
            v.entrySet().forEach(e -> d.add(e.getKey(), e.getValue()));
        }
        final String now = StateSnapshot.text(StateSnapshot.of(game));            // the whole state, libraries too
        final String checksum = StateSnapshot.checksum(now);
        d.addProperty("checksum", checksum);
        owner.step();
        if (replaying) {
            drainStops();
        }
        if (replaying) {
            final JsonObject next = replay.peekFirst();
            final String want = next == null ? null : str(next, "checksum");
            if (next != null && kind.equals(str(next, "kind")) && (want == null || fits(now, checksum, want))) {
                replay.pollFirst();
                checksums.add(checksum);
                final Pending p = new Pending(id, kind, input, options, d, reply, checksum, replayed);
                replayed++;
                pending = p;
                sayHowFar();
                final JsonObject a = next.deepCopy();
                a.addProperty("decision", id);
                endIfDone();
                if (reply != null) {
                    reply.complete(a);                  // a dialog: ask() takes it at once
                } else {
                    SwingUtilities.invokeLater(() -> apply(p, a));
                }
                return id;
            }
            // not the decision that was answered then: live from here
            System.err.println("VisionSort replay: stopped at decision " + (replayed + 1) + " of " + toReplay + ": it's " + kind
                    + ", recorded " + (next == null ? "nothing" : str(next, "kind")) + "; checksum " + checksum + ", recorded "
                    + want + "; " + (next != null && kind.equals(str(next, "kind")) ? numbers.tried() : 0) + " internal numbers tried");
            drift();
        }
        if (resumePending) {
            resumePending = false;
            resumed();
        }
        if (aborted) {                                // the game ended while this was being asked
            if (reply != null) {
                reply.complete(ABORTED);
            }
            return id;
        }
        owner.flush(false);                           // what happened first (the decision carries the state)
        final JsonObject m = new JsonObject();
        m.add("state", owner.state());
        m.add("decision", d);
        pending = new Pending(id, kind, input, options, d, reply, checksum, replayed);
        sink.send("decision", m);
        return id;
    }

    /** The recorded state - as it is, or with Forge's own numbers for its hidden effects put right. */
    private boolean fits(final String state, final String checksum, final String want) {
        if (want.equals(checksum)) {
            numbers.fits(state);
            return true;
        }
        final boolean same = numbers.matches(state, want);
        if (same) {
            numbers.found().forEach(x -> System.err.println("VisionSort replay: decision " + (replayed + 1) + ": " + x));
        }
        return same;
    }

    private void refuse(final Pending p, final String reason) {
        // every refusal in bridge.log, with the decision and its kind: a report's log then says what was refused and
        // why, whichever path refused it (the sweep, 2026-12-06: block pairs, pay_mana and dialogs said nothing)
        System.err.println("VisionSort refused: decision " + p.id() + " (" + p.kind() + ")"
                + (replaying || resumePending ? " while replaying" : "") + ": " + reason);
        if (replaying || resumePending) {
            // a recorded answer this game won't take: live from here, and it isn't counted as replayed, nor what was
            // asked in the middle of it. Its last answer too (resumePending): that used to send VisionSort a
            // "refused" for a decision it never saw, then "resumed" said exact (cleanup pass 2026-11-26)
            replayed = p.before();
            checksums.subList(replayed, checksums.size()).clear();
            drift();
            return;
        }
        final JsonObject m = new JsonObject();
        m.addProperty("decision", p.id());
        m.addProperty("reason", reason);
        sink.send("refused", m);
    }

    private void record(final Pending p, final JsonObject a) {
        final JsonObject r = a.deepCopy();
        r.remove("cmd");
        r.remove("game");
        r.addProperty("kind", p.kind());
        r.addProperty("checksum", p.checksum());
        r.remove("decision");
        synchronized (this) {
            answers.add(r);
        }
    }

    /** Ask a dialog decision and wait for an answer `check` accepts (null = accepted). */
    private JsonObject ask(final String kind, final String text, final JsonObject fields,
            final Function<JsonObject, String> check) {
        if (aborted) {
            return null;
        }
        CompletableFuture<JsonObject> reply = new CompletableFuture<>();
        final int id = send(kind, clean(text), fields, null, null, reply, 0);
        while (true) {
            final JsonObject a;
            try {
                a = reply.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (ExecutionException e) {
                return null;
            }
            if (a == ABORTED) {
                return null;
            }
            String problem;
            try {
                problem = check.apply(a);
            } catch (RuntimeException e) {
                // an answer that doesn't parse ("picks":["a"], "number":"x") is refused like any wrong one - it used
                // to throw into Forge's game loop and end the game "failed" (cleanup pass 2026-11-26)
                problem = "That answer doesn't fit this choice";
            }
            if (problem == null) {
                record(pending, a);
                return a;
            }
            refuse(pending, problem);
            reply = new CompletableFuture<>();
            send(kind, clean(text), fields, null, null, reply, id);
        }
    }

    // --- inputs: the event thread ---------------------------------------------------------------------------
    private Input top() {
        return controller == null ? null : controller.getInputQueue().getInput();
    }

    private static boolean finished(final Input in) {
        try {
            return in instanceof InputBase && (boolean) IS_FINISHED.invoke(in);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /** A payment input is busy while a mana ability or Auto runs on a game thread (Forge's own lock). */
    private static boolean busy(final Input in) {
        try {
            return in instanceof InputBase && (boolean) IS_BUSY.invoke(in);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /** This input has shown its prompt. If Forge is at another by now, that one is asked when it has shown its own: until
     *  then the text and the buttons aren't its. */
    private void inputChanged(final Input shows) {
        if (HELD_UP_MS > 0) {
            try {
                Thread.sleep(HELD_UP_MS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (conceded) {
            giveUp();
            return;
        }
        final Input in = top();
        if (in == null || in != shows || in instanceof InputLockUI || finished(in) || in == shown || aborted) {
            return;
        }
        awaitingAsync = false;
        deliver(in, 0);
    }

    private void deliver(final Input in, final int reuse) {
        try {
            build(in, reuse);
        } catch (RuntimeException e) {
            e.printStackTrace();                       // a decision we couldn't build: say so rather than hang
            owner.note("This choice couldn't be shown, so Forge chose for you");     // (the stack trace is in bridge.log)
            if (in instanceof InputPassPriority) {
                in.selectButtonOK();
            } else if (enabled[1]) {
                in.selectButtonCancel();
            } else {
                in.selectButtonOK();
            }
        }
    }

    private void build(final Input in, final int reuse) {
        shown = in;
        if (in instanceof InputPassPriority pp && autoPass()) {
            pp.selectButtonOK();                      // your own spell on the stack, or an AI spell you don't stop for
            return;
        }
        if (in instanceof InputPassPriority) {
            priority(in, reuse);
        } else if (in instanceof InputPayMana pm) {
            payMana(pm, reuse);
        } else if (in instanceof InputConfirmMulligan) {
            mulligan(in, reuse);
        } else if (in instanceof InputLondonMulligan) {
            bottom(in, reuse);
        } else if (in instanceof InputAttack) {
            attackers(in, reuse);
        } else if (in instanceof InputBlock) {
            blockers(in, reuse);
        } else if (in instanceof InputConfirm) {
            confirm(in, reuse);
        } else if (TapsForCost.of(in) instanceof TapsForCost taps && !answeredByOk()) {
            tapsForCost(taps, in, reuse);
        } else {
            final Selection sel = selection(in);
            if (sel != null && (!sel.cards().isEmpty() || !sel.targets().isEmpty())) {
                pick(in, sel, in instanceof InputSelectTargets ? "targets" : "choose", reuse);
            } else {
                confirm(in, reuse);                   // an input we don't know: its buttons
            }
        }
    }

    /**
     * Whether to pass priority without asking: something is on the stack and you don't stop for it. Forge gives the
     * caster priority again after a spell or ability (117.3c) and asks the seat; this is what passes it. Your own item
     * passes unless "Stop to respond" is on (respond-to-your-own, design Decision 2); another player's unless their
     * spells stop you; one with no activator always.
     */
    private boolean autoPass() {
        if (game.getStack().isEmpty()) {
            return false;
        }
        final Player who = game.getStack().peekAbility().getActivatingPlayer();
        if (who == null) {
            return true;
        }
        return !stopsYou(who.getId() == me.getId() ? Stops::ownSpells : Stops::aiSpells);
    }

    private void apply(final Pending p, final JsonObject a) {
        if (conceded || pending != p || p.input() != top() || finished(p.input())) {
            return;
        }
        applying = true;
        complaint = null;
        String problem;
        try {
            problem = applyTo(p, a);
        } catch (RuntimeException e) {
            e.printStackTrace();
            problem = "Forge couldn't do that: try something else";             // (the stack trace is in bridge.log)
        } finally {
            applying = false;
        }
        if (problem == null && (p.kind().equals("confirm") || TapsForCost.of(p.input()) == null)) {     // (tap records its own)
            record(p, a);
        }
        if (awaitingAsync) {
            return;
        }
        final Input in = p.input();
        if (top() == in && !finished(in)) {
            if (problem == null && complaint != null) {
                problem = complaint;
            }
            if (problem != null) {
                final Combat combat = game.getCombat();
                if (in instanceof InputAttack) {       // what a refused attack or set of blocks declared is out again:
                    takeOutMine(combat, combat.getAttackers());      // the decision asked again is the first one, as a
                } else if (in instanceof InputBlock) {               // replay sees it (the combat is in its checksum)
                    takeOutMine(combat, combat.getAllBlockers());
                }
                refuse(p, problem);
                deliver(in, p.id());
            } else {
                deliver(in, 0);                       // accepted in part: what's left
            }
        }
    }

    private String applyTo(final Pending p, final JsonObject a) {
        final Input in = p.input();
        if (a.has("cancel")) {
            if (!enabled[1]) {
                return "This can't be canceled";
            }
            in.selectButtonCancel();
            return null;
        }
        switch (p.kind()) {
            case "priority" -> {
                if (a.has("pass")) {
                    in.selectButtonOK();
                    return null;
                }
                final int i = a.get("play").getAsInt();
                if (i < 0 || i >= p.options().size()) {
                    return "There's no action " + i;
                }
                // One listed as not playable now ("why") is refused with its why, as Forge's own table never offers it:
                // Forge's priority input takes any ability and finds out only while playing it, so the try failed with
                // nothing said and priority came again as a new decision (seen, 2026-12-07: the random test player
                // chose a tapped Crashing Drawbridge's {T} 671 times; VisionSort's table sent one on a second click or
                // a drag) - and Forge's play doesn't ask again everything its offer asked (an activation limit).
                final JsonObject listed = p.decision().getAsJsonArray("actions").get(i).getAsJsonObject();
                if (listed.has("why")) {
                    return "Forge won't play that now: " + listed.get("why").getAsString();
                }
                final Object o = p.options().get(i);
                final SpellAbility sa = o instanceof Reask r ? reask(r) : (SpellAbility) o;
                return sa != null && in.selectAbility(sa) ? null : "Forge won't play that now";
            }
            case "pay_mana" -> {
                if (a.has("auto")) {
                    if (!enabled[0]) {
                        return "Forge can't pay this for you";
                    }
                    in.selectButtonOK();
                    awaitingAsync = busy(in);          // paying on a game thread: its prompt says when it's done
                    return null;
                }
                if (a.has("life")) {
                    final int before = lifeToLose(in);
                    in.selectPlayer(me, null);         // Forge's own way: click your life total
                    if (lifeToLose(in) == before) {
                        noMoreLife = in;                // seen: offering it again looped
                        return "You can't pay life for this now";
                    }
                    return null;
                }
                if (a.has("pool")) {
                    ((InputPayMana) in).useManaFromPool(MagicColor.fromName(a.get("pool").getAsString()));
                    return null;
                }
                final Card c = game.findById(a.get("tap").getAsInt());
                if (c == null) {
                    return "That card can't pay for this";
                }
                final boolean taken = in.selectCard(c, null, null);
                // a mana ability resolves on a game thread, like Auto - unless none was chosen (a land with two
                // abilities asks which; seen: no pick left the seat waiting for a payment that never started)
                awaitingAsync = busy(in);
                return taken ? null : c.getName() + " can't pay for this";
            }
            case "mulligan" -> {
                if (a.has("redraw")) {
                    if (!redraws || mulligans > 0) {
                        return "A free redraw isn't offered now";
                    }
                    practiceUsed = true;
                    redrawRequested = true;
                    in.selectButtonOK();               // HumanController shuffles the hand back and draws again
                } else if (a.has("mulligan")) {
                    mulligans++;
                    in.selectButtonCancel();
                } else {
                    in.selectButtonOK();
                }
                return null;
            }
            case "confirm" -> {
                final int i = a.getAsJsonArray("picks").get(0).getAsInt();
                if (i < 0 || i >= p.options().size()) {
                    return "There's no option " + i;
                }
                if ("ok".equals(p.options().get(i))) {
                    in.selectButtonOK();
                } else {
                    in.selectButtonCancel();
                }
                return null;
            }
            case "targets", "choose" -> {
                if (TapsForCost.of(in) instanceof TapsForCost taps) {
                    return tap(taps, p, a);
                }
                return picks(p, in, a.getAsJsonArray("picks"));
            }
            case "attackers" -> {
                return attack(p, in, a.getAsJsonArray("attacks"));
            }
            case "blockers" -> {
                return block(in, a.getAsJsonArray("blocks"));
            }
            default -> {
                return "Can't answer a " + p.kind() + " decision";
            }
        }
    }

    /**
     * The whole answer to a choice of cards, players or targets, selected through Forge's input one by one - or none of
     * it: a refusal takes back what the answer had selected (replays-stay-on-track, design Decision 4). Game #42: two
     * targets picked, the second refused, then none chosen - and Forge exiled the first, still selected from before.
     */
    private String picks(final Pending p, final Input in, final JsonArray picks) {
        final List<TrackableObject> had = selected(in);
        final List<Integer> amounts = amountsOf(in) == null ? null : new ArrayList<>(amountsOf(in));
        String problem = "";                           // (an answer that doesn't parse is taken back too)
        try {
            problem = selectAll(p, in, picks);
            return problem;
        } finally {
            if (problem != null && !finished(in)) {
                takeBack(p, in, had, amounts);
            }
        }
    }

    /** Select what's selected now and wasn't in `had` once more, newest first - every input picks() reaches takes a second
     *  selection as taking it back - and select again what `had` has and isn't now. */
    private void takeBack(final Pending p, final Input in, final List<TrackableObject> had, final List<Integer> amounts) {
        List<TrackableObject> now = selected(in);
        for (int i = 0; i <= 2 * p.options().size() && !finished(in); i++) {
            final List<TrackableObject> wrong = new ArrayList<>(had);
            wrong.removeAll(now);
            final List<TrackableObject> added = new ArrayList<>(now);
            added.removeAll(had);
            wrong.addAll(added);
            final Object o = wrong.isEmpty() ? null : optionOf(p, wrong.get(wrong.size() - 1));
            if (o == null) {
                break;
            }
            select(in, o);
            final List<TrackableObject> then = selected(in);
            if (then.equals(now)) {
                break;                                 // (it didn't help: the check below says what's left)
            }
            now = then;
        }
        final java.util.Collection<Integer> left = amountsOf(in);
        if (left != null) {                            // Forge gives an amount back at the end of its list, and an answer
            left.clear();                              // names one by its place there: the list as it was
            left.addAll(amounts);
        }
        if (!now.equals(had)) {
            System.err.println("VisionSort refused: decision " + p.id() + " (" + p.kind() + "): the refused answer couldn't be "
                    + "taken back whole: selected " + now + ", before it " + had);
        }
        if (!finished(in) && in instanceof InputBase b) {
            b.showMessageInitial();                    // its own prompt again, after a refusal's
        }
    }

    /** What this input has selected, in the order it was. */
    private static List<TrackableObject> selected(final Input in) {
        final Selection s = selection(in);
        return s == null ? List.of() : new ArrayList<>(s.chosen());
    }

    /** The amounts left to give when a spell with divided damage gets new targets (Redirect): Forge's own list, or null. */
    @SuppressWarnings("unchecked")
    private static java.util.Collection<Integer> amountsOf(final Input in) {
        try {
            return in instanceof InputSelectTargets ? (java.util.Collection<Integer>) AMOUNTS.get(in) : null;
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private static Object optionOf(final Pending p, final TrackableObject view) {
        for (final Object o : p.options()) {
            if (view.equals(o instanceof Card c ? c.getView() : o instanceof Player pl ? pl.getView()
                    : o instanceof SpellAbilityStackInstance si ? si.getView() : null)) {
                return o;
            }
        }
        return null;
    }

    /** Select one option (or un-select it): whether Forge took it. */
    private static boolean select(final Input in, final Object o) {
        if (o instanceof Card c) {
            return in.selectCard(c, null, null);
        }
        if (o instanceof Player pl) {
            in.selectPlayer(pl, null);                 // (Forge doesn't say; it offers only the players it takes)
            return true;
        }
        return o instanceof SpellAbilityStackInstance si && in.selectAbility(si.getSpellAbility());
    }

    /** Forge's reason for refusing a target, which it writes into its prompt ("<card> - Cannot target this card (must have
     *  different controllers)"), as ": Cannot target ..."; "" when it said nothing. */
    private String targetRefusal(final Input in, final String before) {
        final int at = prompt.indexOf(" - ");
        return in instanceof InputSelectTargets && at >= 0 && !prompt.equals(before)
                ? ": " + clean(withoutIds(prompt.substring(at + 3))) : "";
    }

    private String selectAll(final Pending p, final Input in, final JsonArray picks) {
        for (final JsonElement e : picks) {
            if (finished(in)) {
                break;                                 // Forge had all it needed
            }
            final int i = e.getAsInt();
            if (i < 0 || i >= p.options().size()) {
                return "There's no option " + i;
            }
            final Object o = p.options().get(i);
            final String before = prompt;
            if (!select(in, o)) {
                return complaint != null ? complaint : "Forge won't take " + label(o) + targetRefusal(in, before);
            }
        }
        if (!finished(in)) {
            if (!enabled[0]) {
                return complaint != null ? complaint : "That isn't enough: pick more";
            }
            in.selectButtonOK();
        }
        return null;
    }

    /** The whole attack, through Forge's attack input, then Forge's validateAttackers - refused naming the creature
     *  (attackRefusal). An attack cost is asked after this, as Forge's own payment (attackCostFor words it). */
    private String attack(final Pending p, final Input in, final JsonArray attacks) {
        final Combat combat = game.getCombat();
        takeOutMine(combat, combat.getAttackers());       // start from no attackers: the answer is the whole attack
        for (final JsonElement e : attacks) {
            final JsonArray pair = e.getAsJsonArray();
            final Card attacker = game.findById(pair.get(0).getAsInt());
            final int d = pair.get(1).getAsInt();
            if (attacker == null || d < 0 || d >= p.options().size()) {
                return "That attack names something that isn't there";
            }
            final GameEntity defender = (GameEntity) p.options().get(d);
            if (defender instanceof Player pl) {
                in.selectPlayer(pl, null);
            } else {
                in.selectCard((Card) defender, null, null);
            }
            if (!in.selectCard(attacker, null, null) || !combat.isAttacking(attacker)) {
                return attacker.getName() + " can't attack " + label(defender);
            }
        }
        if (!CombatUtil.validateAttackers(combat)) {
            return attackRefusal(combat);              // (refuse() logs it)
        }
        in.selectButtonOK();
        return null;
    }

    /** Your cards among `cards` (a copy is walked) taken out of the combat: an attack or a set of blocks starts again. */
    private void takeOutMine(final Combat combat, final Iterable<Card> cards) {
        final List<Card> all = new ArrayList<>();
        cards.forEach(all::add);
        for (final Card c : all) {
            if (c.getController().getId() == me.getId()) {
                combat.removeFromCombat(c);
            }
        }
    }

    /**
     * Why Forge's validateAttackers refused this attack, naming the creature (combat-requirements; it was one line
     * that named nothing): a creature of yours that could attack without breaking anything but doesn't, with what
     * makes it attack - else one attacking where it obeys fewer of its requirements than it could - else the old line
     * (a rule on the whole attack: "can't attack alone", a limit on attackers).
     */
    private String attackRefusal(final Combat combat) {
        for (final Card c : me.getCreaturesInPlay()) {
            // The decision's own must_attack rule first: on a goaded creature Forge's couldAttackButNotAttacking said
            // no (seen on the real-Forge goad test) while validateAttackers still refused the attack without it.
            if (!combat.isAttacking(c)) {
                final String why = CombatRules.mustAttack(c, combat);
                if (why != null) {
                    return c.getName() + " must attack: " + why;
                }
                if (CombatUtil.couldAttackButNotAttacking(combat, c)) {
                    return c.getName() + " must attack: " + CombatRules.requirementWhy(c);
                }
            }
        }
        for (final Card c : combat.getAttackers()) {
            if (c.getController().getId() == me.getId()) {
                final String why = CombatRules.cantAttack(c, combat.getDefenderByAttacker(c), combat);
                if (why != null) {
                    return c.getName() + " can't attack " + combat.getDefenderByAttacker(c).getName() + ": " + why;
                }
            }
        }
        return "That attack isn't allowed: a creature must attack, or one can't attack that way";
    }

    /** The whole set of blocks, through Forge's block input in rounds (combat-requirements: any order), then Forge's
     *  validateBlocks; a pair left over is refused with why(). */
    private String block(final Input in, final JsonArray blocks) {
        final Combat combat = game.getCombat();
        takeOutMine(combat, combat.getAllBlockers());     // start from no blocks
        final List<Card[]> left = new ArrayList<>();
        for (final JsonElement e : blocks) {
            final JsonArray pair = e.getAsJsonArray();
            final Card blocker = game.findById(pair.get(0).getAsInt());
            final Card attacker = game.findById(pair.get(1).getAsInt());
            if (blocker == null || attacker == null || !combat.isAttacking(attacker)) {
                return "That block names something that isn't there";
            }
            left.add(new Card[] {blocker, attacker});
        }
        // combat-requirements (design Decision 5): the pairs in rounds - in the order sent, then those Forge refused
        // again while a round adds something - so the order doesn't matter (Foriysian Brigade on Grizzly Bears is
        // refused while it hasn't blocked the Prized Unicorn yet). An answer accepted in order is the first round
        // alone: the same selections as before, so saved games replay as they were.
        int round = 0;
        boolean added = true;
        while (!left.isEmpty() && added) {
            round++;
            added = false;
            for (final java.util.Iterator<Card[]> it = left.iterator(); it.hasNext(); ) {
                final Card[] pair = it.next();
                in.selectCard(pair[1], null, null);    // which attacker the next blocker blocks
                if (in.selectCard(pair[0], null, null) && combat.isBlocking(pair[0], pair[1])) {
                    it.remove();
                    added = true;
                    if (round > 1) {
                        System.err.println("VisionSort combat: " + pair[0].getName() + " (" + pair[0].getId() + ") blocks "
                                + pair[1].getName() + " (" + pair[1].getId() + ") in round " + round);
                    }
                }
            }
        }
        if (!left.isEmpty()) {
            // refused: say why for the first pair that one pass in order refuses (apply() clears the combat)
            takeOutMine(combat, combat.getAllBlockers());
            for (final JsonElement e : blocks) {
                final JsonArray pair = e.getAsJsonArray();
                final Card blocker = game.findById(pair.get(0).getAsInt());
                final Card attacker = game.findById(pair.get(1).getAsInt());
                in.selectCard(attacker, null, null);
                if (!in.selectCard(blocker, null, null) || !combat.isBlocking(blocker, attacker)) {
                    return blocker.getName() + " can't block " + attacker.getName() + ": " + why(attacker, blocker, combat);
                }
            }
        }
        final String errors = CombatUtil.validateBlocks(combat, me);
        if (errors != null) {
            // combatfix (design Decision 18): the table's words, from Forge's state; Forge's own text beside it in
            // bridge.log, so a report shows both
            final String ours = CombatRules.blockRefusal(combat, me);
            final String said = ours != null ? ours : CombatRules.forgeWords(clean(errors));
            System.err.println("VisionSort combat: blocks refused: Forge: " + clean(errors) + " | table: " + said);
            return said;
        }
        in.selectButtonOK();
        return null;
    }

    /**
     * Why `blocker` can't block `attacker` on its own: the reason after "X can't block Y: " - in a refusal here, and
     * (0.15.0) in a blockers decision's "cant_block", where VisionSort's table says it before anything is sent
     * (report #8, 0.3.2: the table paired Umbral Collar Zealot with a flying Emeria Angel, refused only at confirm).
     * Forge says only whether, not why: the common reasons are named, then (combat-requirements) the card or keyword
     * that stops it (CombatRules.namedCantBlock: protection, Juggernaut's Walls), what the combat asks of the blocker
     * ("can't block more attackers", "must block Prized Unicorn"), and anything else is the plain one.
     */
    private String why(final Card attacker, final Card blocker, final Combat combat) {
        final String limit = CombatRules.setLimit(attacker, blocker, combat, me);
        if (limit != null) {
            return limit;                          // combatfix: Charging Rhino, Silent Arbiter
        }
        if (!CombatUtil.canBeBlocked(attacker, combat, me) || unblockable(attacker, blocker)) {
            // Phantom Warrior, Rogue's Passage (report #9); combatfix (sweep #8): landwalk says which
            final String walk = CombatRules.landwalk(attacker, blocker);
            return attacker.getName() + " can't be blocked" + (walk == null ? "" : ": it has " + walk);
        }
        if (attacker.hasKeyword(Keyword.FLYING) && !blocker.hasKeyword(Keyword.FLYING) && !blocker.hasKeyword(Keyword.REACH)) {
            return attacker.getName() + " has flying";
        }
        if (blocker.isTapped()) {
            return blocker.getName() + " is tapped";
        }
        // combat-requirements (design Decision 9): after the reasons above, unchanged, the card or keyword that stops
        // it, then what the combat asks of the blocker
        final String named = CombatRules.namedCantBlock(attacker, blocker);
        if (named != null) {
            return named;
        }
        if (combat != null && !CombatUtil.canBlockMoreCreatures(blocker, combat.getAttackersBlockedBy(blocker))) {
            return blocker.getName() + " can't block more attackers";
        }
        if (combat != null && CombatUtil.canBlock(attacker, blocker) && CombatUtil.mustBlockAnAttacker(blocker, combat, null)) {
            final java.util.StringJoiner lures = new java.util.StringJoiner(" or ");
            for (final Card a : combat.getAttackers()) {
                if (a != attacker && CombatRules.lureFor(a, blocker) && CombatUtil.canBlock(a, blocker)) {
                    lures.add(a.getName());
                }
            }
            if (lures.length() > 0) {
                return blocker.getName() + " must block " + lures;
            }
        }
        return "the rules don't allow it";
    }

    /**
     * Whether a "can't be blocked" ability stops this block: one of Forge's CantBlockBy abilities that applies to the
     * attacker and doesn't say which blockers it's about (Phantom Warrior's own, Rogue's Passage's effect). Forge's
     * own unblockable check (CombatUtil.canBeBlocked) asks with no blocker, which applyCantBlockByAbility always
     * answers false on Forge 2.0.16 - seen in the pre-flight: Phantom Warrior came out as the plain reason.
     */
    private static boolean unblockable(final Card attacker, final Card blocker) {
        return Statics.first(attacker.getGame(), (c, st) -> st.checkConditions(StaticAbilityMode.CantBlockBy)
                && !st.hasParam("ValidBlocker") && StaticAbilityCantAttackBlock.applyCantBlockByAbility(st, attacker, blocker)
                ? Boolean.TRUE : null, attacker, blocker) != null;
    }

    // --- building the decisions -------------------------------------------------------------------------------
    /**
     * Everything you can do now, then (bridge 0.12.0) your mana abilities, then what Forge says you can't do now -
     * in that order, so an answer's number means the same action it meant on an older bridge: a game saves your
     * answers by number, and putting the new ones in between made report #4's game part from its save at decision
     * 20 of 70.
     *
     * Mana abilities ("kind": "mana"): you may activate one whenever you have priority, to float mana or to
     * sacrifice something in response. Seen in report #4 (0.3.1): Mairsil, the Pretender had Crosis's Attendant's
     * "{1}, Sacrifice: Add {U}{B}{R}", and the table never offered it - mana abilities came up only when paying.
     * "tap_only": a plain "{T}: Add" (every land has one), which the table keeps out of the way.
     *
     * What Forge won't allow now ("playable": false, with "why"): listed, so the table can say why instead of
     * leaving it out - report #4's other half: Deathbringer Thoctar's "Remove a +1/+1 counter" through Mairsil,
     * which had none, just wasn't there. Not a plain "{T}: Add" Forge won't allow (a tapped land, a summoning-sick
     * mana creature: every one would be listed).
     *
     * Then (0.16.0, offer-every-play) a fourth pass: every other card you may see or may play, whoever owns it and
     * wherever it is (otherCards). Report #11 (0.3.4): Ragavan, Nimble Pilferer exiled the opponent's Rose, Cutthroat
     * Raider and let the tester cast it, and it was never offered - the three passes ask only your own zones, and each
     * zone they ask was added after a player lost a play (0.12.0, 0.14.0). The fourth pass takes Forge's own rule
     * instead of a zone list (ViewState.library's: canBeShownTo or mayPlay), so an opponent's exile or graveyard
     * (Hostage Taker, Mnemonic Betrayal, Havengul Lich), a revealed hand (Sen Triplets), a card deeper in a library and
     * an "any player may activate" ability come with it. It is appended, so every earlier action keeps its number, and
     * it only looks: inside the same GameIds mark, with every asked ability's activating player put back. Its entries
     * are re-asked when picked (Reask).
     */
    private void priority(final Input in, final int reuse) {
        final List<Object> sas = new ArrayList<>();
        final JsonArray actions = new JsonArray();
        final List<Map.Entry<Card, ZoneType>> cards = new ArrayList<>();
        for (final ZoneType z : ACTION_ZONES) {
            for (final Card c : me.getCardsIn(z)) {
                cards.add(Map.entry(c, z));
            }
        }
        final forge.game.card.CardCollectionView library = me.getCardsIn(ZoneType.Library);
        if (!library.isEmpty()) {
            cards.add(Map.entry(library.getFirst(), ZoneType.Library));   // "play from the top of your library"
        }
        final List<List<SpellAbility>> allowed = new ArrayList<>();
        for (final Map.Entry<Card, ZoneType> e : cards) {
            allowed.add(e.getKey().getAllPossibleAbilities(me, true));
        }
        // what 0.12.0 added (passes 1 and 2) only looks, but looking copies some abilities, and copies take numbers
        // from Forge's ability counters: they're put back after, so a game numbers its abilities as on 0.11.0 (GameIds)
        int[] ids = null;
        try {
            for (int pass = 0; pass < 3; pass++) {
                if (pass == 1) {
                    ids = GameIds.mark();
                }
                for (int i = 0; i < cards.size(); i++) {
                    final Card c = cards.get(i).getKey();
                    final ZoneType z = cards.get(i).getValue();
                    final List<SpellAbility> all = allowed.get(i);
                    final long spells = all.stream().filter(SpellAbility::isSpell).count();
                    if (pass < 2) {
                        for (final SpellAbility sa : all) {
                            if (sa.isManaAbility() == (pass == 1)) {
                                addAction(c, z, sa, spells, null, sas, actions);
                            }
                        }
                        continue;
                    }
                    final Set<String> listed = new HashSet<>();
                    for (final SpellAbility sa : all) {
                        listed.add(key(sa));
                    }
                    // Forge makes new copies of some abilities on each call (a commander's cast from the command
                    // zone): the same ability is told by its text and cost, not by the object
                    for (final SpellAbility sa : c.getAllPossibleAbilities(me, false)) {
                        if (listed.add(key(sa)) && !(sa.isManaAbility() && onlyTaps(sa))) {
                            addAction(c, z, sa, spells, whyNot(c, sa), sas, actions);
                        }
                    }
                }
            }
            final Set<Integer> asked = new HashSet<>();
            for (final Map.Entry<Card, ZoneType> e : cards) {
                asked.add(e.getKey().getId());
            }
            otherCards(asked, sas, actions);
        } finally {
            if (ids != null) {
                GameIds.restore(ids);
            }
        }
        final JsonObject f = new JsonObject();
        f.add("actions", actions);
        send("priority", priorityPrompt(), f, in, sas, null, reuse);
    }

    private static String key(final SpellAbility sa) {
        return sa.isSpell() + "|" + sa.isLandAbility() + "|" + sa + "|" + (sa.getPayCosts() == null ? "" : sa.getPayCosts());
    }

    private static boolean onlyTaps(final SpellAbility sa) {
        final forge.game.cost.Cost cost = sa.getPayCosts();
        return cost != null && cost.hasTapCost() && cost.getCostParts().size() == 1;
    }

    /** Why Forge won't let you activate or cast this now: the first cost part you can't pay, else its timing. */
    private String whyNot(final Card c, final SpellAbility sa) {
        final forge.game.cost.Cost cost = sa.getPayCosts();
        if (cost != null) {
            for (final forge.game.cost.CostPart part : cost.getCostParts()) {
                try {
                    if (!(part instanceof forge.game.cost.CostPartMana) && !part.canPay(sa, me, false)) {
                        return "you can't pay its cost: " + clean(part.toString().replace("CARDNAME", ViewState.nameOf(c, me)));
                    }
                } catch (RuntimeException e) {
                    // a cost part that can't be asked outside paying: say nothing about it
                }
            }
        }
        return "not now (its timing, or a rule that stops it)";
    }

    private void addAction(final Card c, final ZoneType z, final SpellAbility sa, final long spells, final String whyNot,
            final List<Object> sas, final JsonArray actions) {
        // (its own name is blank while it's face down: a foretold card was offered as "Cast  from exile" up to 0.17.0)
        addAction(c, z, me, ViewState.nameOf(c, me), sa, spells, whyNot, sa, sas, actions);
    }

    /**
     * One action. whose: the player whose zone the card is in (their name is in "where" when it isn't you); name: the
     * card as you may see it ("a face-down card" when Forge lets you play it unseen); option: what an answer picking it
     * plays (the ability, or a Reask).
     */
    private void addAction(final Card c, final ZoneType z, final Player whose, final String name, final SpellAbility sa,
            final long spells, final String whyNot, final Object option, final List<Object> sas, final JsonArray actions) {
        final JsonObject a = new JsonObject();
        final String where = where(c, z, whose);
        String label;
        String kind;
        if (sa.isLandAbility()) {
            label = "Play " + name + where;
            kind = "land";
        } else if (sa.isManaAbility()) {
            label = name + ": " + clean(sa.toString());
            kind = "mana";
            a.addProperty("tap_only", onlyTaps(sa));
        } else if (sa.isSpell()) {
            label = "Cast " + name + where + (spells > 1 ? " - " + clean(sa.toString()) : "");
            kind = z == ZoneType.Command && whose == me ? "commander" : "spell";
        } else {
            label = name + ": " + clean(sa.toString());
            kind = "ability";
        }
        a.addProperty("label", label);
        a.addProperty("kind", kind);
        a.addProperty("card", c.getId());
        a.addProperty("cost", sa.getPayCosts() == null ? "" : sa.getPayCosts().toSimpleString());
        // "yes" / "no" (proven: it can't be paid for now) / "unsure"; targets false: no legal target. See
        // Affordable - measured 2026-11-23 over 30 games: 68% of the actions offered were provably unpayable, and
        // not one of 1,734 tried was ever paid for; ~1 ms a priority.
        a.addProperty("pay", whyNot != null ? "no"
                : Affordable.of(sa, me).name().toLowerCase(java.util.Locale.ROOT));
        a.addProperty("targets", whyNot != null || Affordable.targetable(sa));
        if (whyNot != null) {
            a.addProperty("playable", false);
            a.addProperty("why", whyNot);
        }
        actions.add(a);
        sas.add(option);
    }

    /**
     * Where an action's card is, in its label. Your own cards say what they said before 0.16.0 ("from your graveyard",
     * "from exile", "from the top of your library": saves' logs and VisionSort's tests show them); another player's
     * say whose: "from Caesar, Legion's Emperor's exile". A card on a battlefield says nothing - it's on the board, a
     * click on it.
     */
    private String where(final Card c, final ZoneType z, final Player whose) {
        final boolean top = z == ZoneType.Library && !whose.getCardsIn(ZoneType.Library).isEmpty()
                && whose.getCardsIn(ZoneType.Library).getFirst() == c;
        if (whose == me) {
            return switch (z) {
                case Command -> " from the command zone";
                case Graveyard -> " from your graveyard";
                case Exile -> " from exile";
                case Library -> top ? " from the top of your library" : " from your library";
                default -> "";
            };
        }
        final String theirs = whose.getName() + "'s";
        return switch (z) {
            case Command -> " from " + theirs + " command zone";
            case Graveyard -> " from " + theirs + " graveyard";
            case Exile -> " from " + theirs + " exile";
            case Library -> top ? " from the top of " + theirs + " library" : " from " + theirs + " library";
            case Hand -> " from " + theirs + " hand";
            default -> "";
        };
    }

    /** A fourth-pass action: its card, as you may see it and where (for the log), and the ability's key - see reask. */
    private record Reask(Card card, String name, String where, String key) {}

    /**
     * The fourth pass (0.16.0): every card today's three passes didn't ask that Forge lets you see or play - players
     * in seat order from you, each one's OTHER_ZONES in Forge's own order. Its playable abilities are listed as pass 0
     * lists yours; "can't do now" ones only for a card Forge gave you a may-play permission on (Rose in exile while
     * Ragavan's effect lasts), or every ability of every opponent's permanent would fill "Show N you can't play".
     *
     * Hidden cards stay hidden: a card is asked only if Forge lets you see or play it, so an opponent's hand, a face-down
     * card you may not look at and an unrevealed library are never asked, and a card you may play unseen is "a
     * face-down card". VisionSort's practice "AI's hand shown" is its own flag, not Forge's visibility, so the list is
     * the same with it - and a replay gets the same list whatever was shown.
     *
     * Looking leaves the game as it was: this runs inside the caller's GameIds mark (copies' numbers are put back), and
     * asking sets each ability's activating player to you (getAllPossibleAbilities) - on another player's card a change
     * the game never had before, which the AI could read: every one is put back (activators / putBack). So is the
     * game's timestamp counter, which the state checksum includes: asking can work out a cost, and that takes
     * timestamps (as in Affordable) - seen 2026-12-05, a Default 1v1 recorded on 0.15.0 parted at answer 75 on the
     * first build, its state the same but for the counter (441 against 444, all three taken by this pass).
     *
     * Only a card you could play is asked at all, by Forge's own permissions: one with a may-play permission for you
     * (Card.mayPlay: Ragavan's, Hostage Taker's, Mnemonic Betrayal's, Havengul Lich's, a revealed hand's), or with an
     * ability whose activator restriction isn't only its controller ("Activator$ Player", "any player may
     * activate"). Asking every card you could see took 5.0 ms at the median, 13.8 ms at the 95th percentile and up to
     * 61 ms a priority over three four-seat Hardest games (1,073 priorities; the budget was 5 ms and 50 ms).
     */
    private void otherCards(final Set<Integer> asked, final List<Object> sas, final JsonArray actions) {
        final long timestamp = game.getTimestamp();
        try {
            askOthers(asked, sas, actions);
        } finally {
            game.dangerouslySetTimestamp(timestamp);
        }
    }

    /** An ability on it that someone other than its controller may activate (its restriction's Activator isn't "You"). */
    private static boolean othersMayActivate(final Card c) {
        for (final SpellAbility sa : c.getSpellAbilities()) {
            final String who = sa.getRestrictions() == null ? null : sa.getRestrictions().getActivator();
            if (who != null && !"You".equals(who)) {
                return true;
            }
        }
        return false;
    }

    private void askOthers(final Set<Integer> asked, final List<Object> sas, final JsonArray actions) {
        final List<String> said = new ArrayList<>();
        final int from = Math.max(0, seats.indexOf(me));
        for (int s = 0; s < seats.size(); s++) {
            final Player p = seats.get((from + s) % seats.size());
            for (final ZoneType z : OTHER_ZONES) {
                for (final Card c : p.getCardsIn(z)) {
                    if (!asked.add(c.getId())) {
                        continue;
                    }
                    final boolean mayPlay = ViewState.mayPlayThere(c, me);   // (a cost change alone isn't one)
                    if (!mayPlay && !othersMayActivate(c)) {
                        continue;                     // Forge's own permissions first: nothing here you could play
                    }
                    final boolean seen = c.getView().canBeShownTo(me.getView());
                    if (!mayPlay && !seen) {
                        continue;
                    }
                    final String name = seen ? ViewState.nameOf(c, me) : ViewState.FACE_DOWN;
                    final String place = (p == me ? "your " : p.getName() + "'s ") + zoneWord(z);
                    final Map<SpellAbility, Player> activators = activators(c);
                    try {
                        // one entry per key: a card two effects let you cast (Havengul Lich activated twice on it) has
                        // the same spell twice, and a pick is re-asked by key anyway
                        final Set<String> listed = new HashSet<>();
                        final List<SpellAbility> all = new ArrayList<>();
                        for (final SpellAbility sa : c.getAllPossibleAbilities(me, true)) {
                            if (listed.add(key(sa))) {
                                all.add(sa);
                            }
                        }
                        final long spells = all.stream().filter(SpellAbility::isSpell).count();
                        for (final SpellAbility sa : all) {
                            addAction(c, z, p, name, sa, spells, null, new Reask(c, name, place, key(sa)), sas, actions);
                            said.add(name + " (" + place + ") - " + verb(sa));
                        }
                        if (mayPlay) {
                            for (final SpellAbility sa : c.getAllPossibleAbilities(me, false)) {
                                if (listed.add(key(sa)) && !(sa.isManaAbility() && onlyTaps(sa))) {
                                    final String why = whyNot(c, sa);
                                    addAction(c, z, p, name, sa, spells, why, new Reask(c, name, place, key(sa)), sas, actions);
                                    said.add(name + " (" + place + ") - " + verb(sa) + ", can't now: " + why);
                                }
                            }
                        }
                    } finally {
                        putBack(activators);
                    }
                }
            }
        }
        if (!said.isEmpty()) {
            System.err.println("VisionSort priority: offered from other players' cards: " + String.join("; ", said));
        }
    }

    private static String zoneWord(final ZoneType z) {
        return z == ZoneType.Command ? "command zone" : z.name().toLowerCase(Locale.ROOT);
    }

    private static String verb(final SpellAbility sa) {
        return sa.isLandAbility() ? "play" : sa.isSpell() ? "cast" : "activate";
    }

    /** Every ability a card holds (all its states, their sub-abilities) with its activating player, to put back. */
    private static Map<SpellAbility, Player> activators(final Card c) {
        final Map<SpellAbility, Player> out = new IdentityHashMap<>();
        for (final SpellAbility sa : c.getAllSpellAbilities()) {
            walk(sa, out);
        }
        for (final CardStateName s : c.getStates()) {
            for (final SpellAbility sa : c.getState(s).getSpellAbilities()) {
                walk(sa, out);
            }
        }
        return out;
    }

    private static void walk(final SpellAbility sa, final Map<SpellAbility, Player> out) {
        if (sa == null || out.containsKey(sa)) {
            return;
        }
        out.put(sa, sa.getActivatingPlayer());
        walk(sa.getSubAbility(), out);
        for (final SpellAbility a : sa.getAdditionalAbilities().values()) {
            walk(a, out);
        }
        for (final List<AbilitySub> list : sa.getAdditionalAbilityLists().values()) {
            for (final AbilitySub a : list) {
                walk(a, out);
            }
        }
    }

    /** Each ability's activating player as it was - set directly: setActivatingPlayer passes one on to sub-abilities. */
    private static void putBack(final Map<SpellAbility, Player> activators) {
        try {
            for (final Map.Entry<SpellAbility, Player> e : activators.entrySet()) {
                ACTIVATING_PLAYER.set(e.getKey(), e.getValue());
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The ability a fourth-pass action stands for, asked again now. The one listed was made inside the GameIds mark,
     * so its number is handed out again after it, and SpellAbility.equals (by number) would take it for the next new
     * ability Forge makes; asked again outside the mark, it takes its numbers as any play does. Told apart by key (text
     * and cost), as pass 2 tells abilities apart. Only a new entry is ever re-asked, which no game before 0.16.0 picked,
     * so older games replay as they were. None matching: refused, and logged.
     */
    private SpellAbility reask(final Reask r) {
        for (final SpellAbility sa : r.card().getAllPossibleAbilities(me, true)) {
            if (key(sa).equals(r.key())) {
                return sa;
            }
        }
        System.err.println("VisionSort priority: " + r.name() + " (" + r.where() + ") no longer offers "
                + r.key() + " - refused");
        return null;
    }

    private String priorityPrompt() {
        if (!game.getStack().isEmpty()) {
            return clean(game.getStack().peekAbility().getStackDescription()) + ": respond, or pass to let it resolve";
        }
        final PhaseHandler ph = game.getPhaseHandler();
        final String phase = ph.getPhase() == null ? "" : ph.getPhase().nameForUi;
        if (ph.isPlayerTurn(me)) {
            return "Your turn (" + phase + "): play a card, or pass";
        }
        return ph.getPlayerTurn().getName() + "'s turn (" + phase + "): play an instant or an ability, or pass";
    }

    private void payMana(final InputPayMana in, final int reuse) {
        final ManaCostBeingPaid cost;
        final SpellAbility paidFor;
        try {
            cost = (ManaCostBeingPaid) MANA_COST.get(in);
            paidFor = (SpellAbility) PAID_FOR.get(in);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        final String costText = braces(cost.toString(false, me.getManaPool()));
        final JsonArray sources = new JsonArray();
        for (final ZoneType z : Affordable.MANA_ZONES) {
            for (final Card c : me.getCardsIn(z)) {
                if (InputPayMana.getAllManaAbilities(c, me).stream().anyMatch(SpellAbility::canPlay)) {
                    sources.add(c.getId());
                }
            }
        }
        final JsonArray pool = new JsonArray();
        for (int i = 0; i < ViewState.COLORS.length; i++) {
            if (me.getManaPool().getAmountOfColor(ViewState.COLOR_BYTES[i]) > 0) {
                pool.add(ViewState.COLORS[i]);
            }
        }
        final Card host = paidFor == null ? null : paidFor.getHostCard();
        if (tax == null && paidFor != null && host != null && ((paidFor.hasParam("UnlessCost") && host.getController() != me)
                || paidFor.isKeyword(forge.game.keyword.Keyword.CUMULATIVE_UPKEEP) || paidFor.isKeyword(forge.game.keyword.Keyword.ECHO))) {
            // a tax Forge asked some other way than payCostToPreventEffect: asked as before, unmarked (unless-they-pay)
            System.err.println("tax: a payment for " + host.getName() + " (" + host.getId() + ") came without a marked tax question");
        }
        final JsonObject f = new JsonObject();
        f.addProperty("cost", costText);
        if (host != null) {
            f.addProperty("card", host.getId());
        }
        f.add("sources", sources);
        f.add("pool", pool);
        f.addProperty("auto", enabled[0] && !buttons[0].isEmpty());
        f.addProperty("can_cancel", enabled[1]);
        final boolean lifeForMana = cost.containsPhyrexianMana()
                || (me.hasKeyword("PayLifeInsteadOf:B") && cost.hasAnyKind(forge.card.mana.ManaAtom.BLACK));
        // Forge adds up the life to pay (phyLifeToLose) and takes another 2 only if you can pay the total
        f.addProperty("can_pay_life", lifeForMana && in != noMoreLife
                && me.canPayLife(lifeToLose(in) + 2, false, paidFor));
        send("pay_mana", "Pay " + costText + (host == null ? "" : " for " + ViewState.nameOf(host, me)) + attackCostFor(paidFor, host),
                f, in, List.of(), null, reuse);
    }

    /**
     * " to attack Caesar: Ghostly Prison" when this payment is an attack cost (combat-requirements, design Decision 9):
     * Forge asks it after the attack is declared, through payCombatCost with a stand-in ability on the attacker (the
     * pre-flight) - so the person sees what they're paying for and why. "" for anything else.
     */
    private String attackCostFor(final SpellAbility paidFor, final Card host) {
        final Combat combat = game.getCombat();
        if (!(paidFor instanceof SpellAbility.EmptySa) || host == null || combat == null || !combat.isAttacking(host)
                || game.getPhaseHandler().getPhase() != PhaseType.COMBAT_DECLARE_ATTACKERS) {
            return "";
        }
        final GameEntity defender = combat.getDefenderByAttacker(host);
        final JsonObject cost = defender == null ? null : CombatRules.attackCost(host, defender);
        if (cost == null) {
            return "";
        }
        final java.util.StringJoiner from = new java.util.StringJoiner(" and ");
        cost.getAsJsonArray("from").forEach(x -> from.add(x.getAsString()));
        return " to attack " + defender.getName() + ": " + from;
    }

    private static int lifeToLose(final Input in) {
        try {
            return in instanceof InputPayMana ? PHY_LIFE.getInt(in) : 0;
        } catch (IllegalAccessException e) {
            return 0;
        }
    }

    private void mulligan(final Input in, final int reuse) {
        final JsonArray hand = new JsonArray();
        me.getCardsIn(ZoneType.Hand).forEach(c -> hand.add(c.getId()));
        final JsonObject f = new JsonObject();
        f.add("hand", hand);
        f.addProperty("mulligans", mulligans);
        f.addProperty("redraw", redraws && mulligans == 0);
        send("mulligan", mulligans == 0 ? "Keep this hand?" : "Keep this hand? (mulligans: " + mulligans + ")",
                f, in, List.of(), null, reuse);
    }

    /** London mulligan: which cards go to the bottom. Forge asks right after the new hand is drawn, before
     *  keep / mulligan. Its input lists no selectable cards (Selection has only what's chosen), so the
     *  hand is offered here. Seen: the general fallback showed it as a confirm with only "Auto". */
    private void bottom(final Input in, final int reuse) {
        final int n;
        try {
            n = TO_RETURN.getInt(in);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        final List<Object> hand = new ArrayList<>(me.getCardsIn(ZoneType.Hand));
        final JsonArray opts = new JsonArray();
        hand.forEach(c -> opts.add(option(c)));
        final JsonObject f = new JsonObject();
        f.add("options", opts);
        f.addProperty("min", n);
        f.addProperty("max", n);
        f.addProperty("ordered", false);
        f.addProperty("can_cancel", false);
        send("choose", "Put " + n + (n == 1 ? " card" : " cards") + " on the bottom of your library", f, in, hand, null, reuse);
    }

    /** Convoke, improvise, waterbend: which cards to tap to help pay, none being an answer too (TapsForCost). */
    private void tapsForCost(final TapsForCost taps, final Input in, final int reuse) {
        final List<Object> cards = new ArrayList<>(taps.cards);
        final JsonArray opts = new JsonArray();
        cards.forEach(c -> opts.add(option(c)));
        final JsonObject f = new JsonObject();
        f.add("options", opts);
        f.addProperty("min", 0);
        f.addProperty("max", taps.most());
        f.addProperty("ordered", false);
        f.addProperty("can_cancel", enabled[1]);
        final CardView about = taps.spell;
        if (about != null) {
            f.addProperty("card", about.getId());
            f.addProperty("card_name", about.getName());
        }
        send("choose", taps.keyword + (about == null ? "" : " for " + about.getName()) + ": tap any of these to help pay "
                + braces(taps.cost().toString(false, me.getManaPool())), f, in, cards, null, reuse);
    }

    /** Is a saved game from before 0.19.0 replaying its answer to this? It was asked as a confirm with only OK then, and
     *  goes on as it did. */
    private boolean answeredByOk() {
        return replaying && "confirm".equals(str(replay.peekFirst(), "kind"));
    }

    /** The cards you chose to tap, all of them or none. Recorded before Forge takes them: it may ask what one of two colors
     *  pays for, and a replay needs the answers in the order they were asked. */
    private String tap(final TapsForCost taps, final Pending p, final JsonObject a) {
        final String wrong = picksProblem(a, p.options().size(), 0, taps.most());
        if (wrong != null) {
            return wrong;
        }
        final List<Card> chosen = new ArrayList<>();
        a.getAsJsonArray("picks").forEach(e -> chosen.add((Card) p.options().get(e.getAsInt())));
        final List<Card> order = taps.fits(chosen);
        if (order == null) {
            return "Those can't all help to pay " + braces(taps.cost().toString(false, me.getManaPool())) + ": tap fewer, or others";
        }
        record(p, a);
        tapping = taps;
        try {
            for (int i = 0; i < order.size(); i++) {
                taps.before(order.subList(i + 1, order.size()));
                p.input().selectCard(order.get(i), null, null);
            }
        } finally {
            tapping = null;
        }
        if (!finished(p.input())) {
            p.input().selectButtonOK();
        }
        return null;
    }

    /** What a creature of several colors pays for, asked while your cards are taken (tap); null when Forge asks for
     *  something else. Asked only when it makes a difference. */
    Byte colorToPay(final Card c) {
        final TapsForCost taps = tapping;
        if (taps == null) {
            return null;
        }
        final Map<ManaCostShard, Byte> can = taps.choices(c);
        final List<ManaCostShard> symbols = new ArrayList<>(can.keySet());
        return can.get(symbols.size() == 1 ? symbols.get(0) : choose("What does " + ViewState.nameOf(c, me) + " pay for?", 1, 1,
                symbols, s -> s == ManaCostShard.GENERIC ? "{1}" : s.toString(), false, c.getView()).get(0));
    }

    /** The attackers decision: who can attack, the defenders, and (combat-requirements) must_attack / cant_attack /
     *  attack_cost from CombatRules, each only when it has something to say. */
    private void attackers(final Input in, final int reuse) {
        final Combat combat = game.getCombat();
        final JsonArray able = new JsonArray();
        for (final Card c : me.getCreaturesInPlay()) {
            if (CombatUtil.canAttack(c)) {
                able.add(c.getId());
            }
        }
        final List<Object> defenders = new ArrayList<>(combat.getDefenders());
        final JsonArray defs = new JsonArray();
        for (final Object d : defenders) {
            defs.add(option(d));
        }
        final JsonObject f = new JsonObject();
        f.add("attackers", able);
        f.add("defenders", defs);
        // combat-requirements (design Decisions 2, 3, 9): which must attack and why, where each may not attack and
        // why, and what attacking each defender costs - only when there's something to say, so a game without
        // them sends what 0.15.0 sent
        final JsonObject must = new JsonObject();
        final JsonObject cantAttack = new JsonObject();
        final JsonObject costs = new JsonObject();
        for (final JsonElement e : able) {
            final Card c = game.findById(e.getAsInt());
            final String why = CombatRules.mustAttack(c, combat);
            if (why != null) {
                must.addProperty(String.valueOf(c.getId()), why);
            }
            final JsonObject not = new JsonObject();
            final JsonObject cost = new JsonObject();
            for (int i = 0; i < defenders.size(); i++) {
                final GameEntity d = (GameEntity) defenders.get(i);
                final String no = CombatRules.cantAttack(c, d, combat);
                if (no != null) {
                    not.addProperty(String.valueOf(i), no);
                } else {
                    final JsonObject k = CombatRules.attackCost(c, d);
                    if (k != null) {
                        cost.add(String.valueOf(i), k);
                    }
                }
            }
            addIfAny(cantAttack, String.valueOf(c.getId()), not);
            addIfAny(costs, String.valueOf(c.getId()), cost);
        }
        addIfAny(f, "must_attack", must);
        addIfAny(f, "cant_attack", cantAttack);
        addIfAny(f, "attack_cost", costs);
        send("attackers", "Declare attackers (or none)", f, in, defenders, null, reuse);
    }

    /** f[name] = o, when o has something in it: a decision's optional fields are sent only then, so a game without
     *  them sends what an older bridge sent. */
    private static void addIfAny(final JsonObject f, final String name, final JsonObject o) {
        if (o.size() > 0) {
            f.add(name, o);
        }
    }

    /** The blockers decision: what attacks you, who can block, cant_block (0.15.0; with afterLures' try for a creature
     *  that blocks several, and combatfix's othersMeetLures), (combat-requirements) block_most / must_be_blocked /
     *  must_block, and (combatfix) min_blockers / cant_block_any. */
    private void blockers(final Input in, final int reuse) {
        final Combat combat = game.getCombat();
        final JsonArray attackers = new JsonArray();
        for (final Card a : combat.getAttackers()) {
            // with more players, only what attacks you (or your planeswalkers and battles) can be blocked by you
            final Player defending = combat.getDefenderPlayerByAttacker(a);
            if (defending == null || defending.getId() == me.getId()) {
                attackers.add(a.getId());
            }
        }
        final JsonArray able = new JsonArray();
        for (final Card c : me.getCreaturesInPlay()) {
            if (CombatUtil.canBlock(c, combat)) {
                able.add(c.getId());
            }
        }
        // 0.15.0: the blocks each of them can't make on its own, with why - Forge's own pairwise rule (flying, reach,
        // landwalk, protection, "can't be blocked"...), checked with none of your blocks made yet, as block() starts.
        // What depends on the whole set of blocks (menace, "blocks each combat if able") stays with the confirm.
        final JsonObject cant = new JsonObject();
        for (final JsonElement b : able) {
            final Card blocker = game.findById(b.getAsInt());
            final JsonObject not = new JsonObject();
            for (final JsonElement a : attackers) {
                final Card attacker = game.findById(a.getAsInt());
                if (!CombatUtil.canBlock(attacker, blocker, combat) && !afterLures(attacker, blocker, attackers, combat)
                        && !othersMeetLures(attacker, blocker, attackers, able, combat)) {
                    not.addProperty(String.valueOf(attacker.getId()), why(attacker, blocker, combat));
                }
            }
            addIfAny(cant, String.valueOf(blocker.getId()), not);
        }
        final JsonObject f = new JsonObject();
        f.add("attackers", attackers);
        f.add("blockers", able);
        f.add("cant_block", cant);
        // combat-requirements (design Decision 2): how many each may block, the lures, and what must block
        final JsonObject most = new JsonObject();
        final JsonObject mustBlock = new JsonObject();
        for (final JsonElement b : able) {
            final Card blocker = game.findById(b.getAsInt());
            final int n = CombatRules.blockMost(blocker);
            if (n != 1) {
                most.addProperty(String.valueOf(blocker.getId()), n);
            }
            final String why = CombatRules.mustBlock(blocker, combat);
            if (why != null) {
                mustBlock.addProperty(String.valueOf(blocker.getId()), why);
            }
        }
        final JsonObject lures = new JsonObject();
        for (final JsonElement a : attackers) {
            final String why = CombatRules.mustBeBlocked(game.findById(a.getAsInt()));
            if (why != null) {
                lures.addProperty(a.getAsString(), why);
            }
        }
        addIfAny(f, "block_most", most);
        addIfAny(f, "must_be_blocked", lures);
        addIfAny(f, "must_block", mustBlock);
        // combatfix (design Decision 17): how many must block an attacker if any do (menace), so the table marks it
        // and checks it before sending
        final JsonObject min = new JsonObject();
        for (final JsonElement a : attackers) {
            final JsonObject n = CombatRules.minBlockers(game.findById(a.getAsInt()), me);
            if (n != null) {
                min.add(a.getAsString(), n);
            }
        }
        addIfAny(f, "min_blockers", min);
        // combatfix (design Decision 20, sweep #12): why each of your creatures that can't block at all can't, so a
        // click on it says so instead of nothing
        final JsonObject cantAny = new JsonObject();
        for (final Card c : me.getCreaturesInPlay()) {
            if (!CombatUtil.canBlock(c, combat) && !attackers.isEmpty()) {
                cantAny.addProperty(String.valueOf(c.getId()), CombatRules.cantBlockAny(c));
            }
        }
        addIfAny(f, "cant_block_any", cantAny);
        send("blockers", "Declare blockers (or none)", f, in, List.of(), null, reuse);
    }

    /**
     * Design Decision 13 (combatfix, sweep #2): whether `blocker` may block `attacker` once OTHER able creatures of
     * yours meet the lures that a set number of blockers meet ("must be blocked if able": Canopy Stalker). Forge's
     * canBlock(attacker, blocker, combat) asks with none of your blocks made, so while such a lure stands unblocked it
     * refuses every other attacker to every creature - seen on real Forge (probe_lure.py): with Canopy Stalker and two
     * Grizzly Bears attacking, all seven Llanowar Elves were offered only the Stalker. Only a pair refused for a
     * requirement alone is tried; lures every able creature must block, and provoke, stay refused (another creature
     * blocking doesn't meet them). The same try-and-undo as afterLures, with the same check that the combat is back as
     * it was. A creature that's the only one able to block the lure stays refused: there is no other to try.
     */
    private boolean othersMeetLures(final Card attacker, final Card blocker, final JsonArray attackers, final JsonArray able,
            final Combat combat) {
        if (!CombatUtil.canBlock(blocker, combat) || !CombatUtil.canBeBlocked(attacker, combat, me)
                || !CombatUtil.canBlock(attacker, blocker)) {
            return false;                          // refused for more than a requirement
        }
        final String before = blockersOf(combat);
        final List<Card[]> tried = new ArrayList<>();
        final java.util.Set<Card> used = new java.util.HashSet<>(List.of(blocker));
        for (final JsonElement e : attackers) {
            final Card lure = game.findById(e.getAsInt());
            if (lure == attacker) {
                continue;
            }
            int need = CombatRules.othersNeeded(lure, blocker, combat);
            for (final JsonElement o : able) {
                if (need <= 0) {
                    break;
                }
                final Card other = game.findById(o.getAsInt());
                if (used.contains(other) || !CombatUtil.canBlock(lure, other, combat)) {
                    continue;
                }
                combat.addBlocker(lure, other);
                tried.add(new Card[] {other, lure});
                used.add(other);
                need--;
            }
        }
        if (tried.isEmpty()) {
            return false;
        }
        final boolean ok = askAndUndo(attacker, blocker, combat, tried.reversed(), before, "the others' lure try");
        if (ok) {
            final java.util.StringJoiner names = new java.util.StringJoiner(", ");
            tried.forEach(t -> names.add(t[0].getName() + " (" + t[0].getId() + ") on " + t[1].getName() + " (" + t[1].getId() + ")"));
            System.err.println("VisionSort combat: " + blocker.getName() + " (" + blocker.getId() + ") may block "
                    + attacker.getName() + " (" + attacker.getId() + ") once others block the lures: " + names);
        }
        return ok;
    }

    /**
     * F2 (docs/RULES-ENGINE-SPIKE.md; design Decision 4): whether `blocker`, which may block more than one attacker,
     * may block `attacker` once it blocks the attackers it must block. Forge's canBlock(attacker, blocker, combat)
     * asks with none of your blocks made, so with a lure attacking it refuses every other attacker to a creature
     * that could block both. The try adds those blocks to the combat, asks again and takes them out; the combat must
     * then hold exactly the blockers it held before (per attacker, in order) - anything else would part a saved game
     * from its replay. If it doesn't, it throws: deliver() then says the choice couldn't be shown and confirms the
     * blocks as they are, which would be the try's (never seen; a finding of the 0.3.4 sweep).
     * A creature that blocks one keeps Forge's answer, which is right for it.
     */
    private boolean afterLures(final Card attacker, final Card blocker, final JsonArray attackers, final Combat combat) {
        final int most = CombatRules.blockMost(blocker);
        if (most == 1) {
            return false;
        }
        int room = most == 0 ? Integer.MAX_VALUE : most - combat.getAttackersBlockedBy(blocker).size() - 1;
        final List<Card[]> tried = new ArrayList<>();
        final String before = blockersOf(combat);
        for (final JsonElement e : attackers) {
            final Card lure = game.findById(e.getAsInt());
            if (room <= 0 || lure == attacker) {
                continue;
            }
            if (CombatRules.lureFor(lure, blocker) && CombatUtil.canBlock(lure, blocker, combat)) {
                combat.addBlocker(lure, blocker);
                tried.add(new Card[] {blocker, lure});
                room--;
            }
        }
        if (tried.isEmpty()) {
            return false;
        }
        final boolean ok = askAndUndo(attacker, blocker, combat, tried, before, "the lure try");
        if (ok) {
            final java.util.StringJoiner names = new java.util.StringJoiner(", ");
            tried.forEach(t -> names.add(t[1].getName() + " (" + t[1].getId() + ")"));
            System.err.println("VisionSort combat: " + blocker.getName() + " (" + blocker.getId() + ") may block "
                    + attacker.getName() + " (" + attacker.getId() + ") once it blocks " + names);
        }
        return ok;
    }

    /**
     * The end of afterLures' and othersMeetLures' try: whether Forge lets `blocker` block `attacker` with the tried
     * blocks in the combat, then each tried {blocker, attacker} pair taken out in the order given, and the combat
     * checked against `before` - anything else would part a saved game from its replay, so it throws (`what` says
     * which try).
     */
    private static boolean askAndUndo(final Card attacker, final Card blocker, final Combat combat, final List<Card[]> tried,
            final String before, final String what) {
        final boolean ok = CombatUtil.canBlock(attacker, blocker, combat);
        for (final Card[] t : tried) {
            combat.removeBlockAssignment(t[1], t[0]);
        }
        if (!before.equals(blockersOf(combat))) {
            throw new IllegalStateException(what + " changed the combat: " + before + " -> " + blockersOf(combat));
        }
        return ok;
    }

    /** Every attacker's blockers, in order, as text: what afterLures checks it put back. */
    private static String blockersOf(final Combat combat) {
        final StringBuilder s = new StringBuilder();
        for (final Card a : combat.getAttackers()) {
            s.append(a.getId()).append(':');
            combat.getBlockers(a).forEach(b -> s.append(b.getId()).append(','));
            s.append(';');
        }
        return s.toString();
    }

    private void confirm(final Input in, final int reuse) {
        final List<Object> which = new ArrayList<>();
        final JsonArray options = new JsonArray();
        if (enabled[0] && !buttons[0].isEmpty()) {
            options.add(buttons[0]);
            which.add("ok");
        }
        if (enabled[1] && !buttons[1].isEmpty()) {
            options.add(buttons[1]);
            which.add("cancel");
        }
        final JsonObject f = new JsonObject();
        f.add("options", options);
        final CardView about = confirmCard(in);
        if (about != null) {
            f.addProperty("card", about.getId());        // e.g. scry 1: "put X on the top or bottom?" shows X
            f.addProperty("card_name", about.getName());   // the card is usually in your library: not in the state
        }
        send("confirm", clean(prompt), f, in, which, null, reuse);
    }

    /** The card a confirmation is about: InputConfirm keeps it (or the ability whose card it is). */
    private static CardView confirmCard(final Input in) {
        if (!(in instanceof InputConfirm)) {
            return null;
        }
        try {
            final CardView card = (CardView) CONFIRM_CARD.get(in);
            if (card != null) {
                return card;
            }
            final SpellAbility sa = (SpellAbility) CONFIRM_SA.get(in);
            return sa == null || sa.getHostCard() == null ? null : sa.getHostCard().getView();
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private void pick(final Input in, final Selection sel, final String kind, final int reuse) {
        final List<Object> options = new ArrayList<>();
        for (final CardView cv : sel.cards()) {
            final Card c = game.findById(cv.getId());
            if (c != null) {
                options.add(c);
            }
        }
        for (final TrackableObject t : sel.targets()) {
            if (t instanceof PlayerView pv) {
                options.add(game.getPlayer(pv));
            } else if (t instanceof StackItemView sv) {
                for (final SpellAbilityStackInstance si : game.getStack()) {
                    if (si.getId() == sv.getId()) {
                        options.add(si);
                    }
                }
            }
        }
        final JsonArray opts = new JsonArray();
        options.forEach(o -> opts.add(option(o)));
        final JsonObject f = new JsonObject();
        f.add("options", opts);
        f.addProperty("min", Math.min(sel.min(), options.size()));
        f.addProperty("max", Math.min(Math.max(sel.max(), sel.min()), options.size()));
        f.addProperty("ordered", false);
        f.addProperty("can_cancel", enabled[1]);
        send(kind, clean(prompt), f, in, options, null, reuse);
    }

    private static Selection selection(final Input in) {
        try {
            return in instanceof InputBase ? (Selection) GET_SELECTION.invoke(in) : null;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    // --- labels -----------------------------------------------------------------------------------------------
    private JsonObject option(final Object o) {
        final JsonObject opt = new JsonObject();
        opt.addProperty("label", label(o));
        if (o instanceof Player || o instanceof Card) {
            opt.add("ref", ViewState.ref(seats, o));
        } else if (o instanceof CardView cv) {
            final JsonObject r = new JsonObject();
            r.addProperty("card", cv.getId());
            opt.add("ref", r);
        } else if (o instanceof PlayerView pv) {
            opt.add("ref", ViewState.ref(seats, game.getPlayer(pv)));
        }
        return opt;
    }

    private String label(final Object o) {
        if (o instanceof Player p) {
            return p.getId() == me.getId() ? p.getName() + " (you)" : p.getName();
        }
        if (o instanceof Card c) {
            final String zone = c.getZone() == null ? "" : switch (c.getZone().getZoneType()) {
                case Battlefield, Hand, Stack -> "";
                default -> ", " + ViewState.zone(c.getZone().getZoneType());
            };
            final String whose = c.getController() != null && c.getController().getId() != me.getId()
                    ? " (" + c.getController().getName() + zone + ")" : zone.isEmpty() ? "" : " (" + zone.substring(2) + ")";
            return ViewState.nameOf(c, me) + whose;
        }
        if (o instanceof SpellAbilityStackInstance si) {
            return clean(si.getStackDescription());
        }
        if (o instanceof CardView cv) {
            final Card c = cv.isFaceDown() ? game.findById(cv.getId()) : null;      // (a face-down view's name is blank)
            return c == null ? cv.getName() : ViewState.nameOf(c, me);
        }
        if (o instanceof PlayerView pv) {
            return pv.getName();
        }
        if (o instanceof SpellAbilityView sv) {
            return clean(sv.getDescription());
        }
        return clean(String.valueOf(o));
    }

    private static final java.util.regex.Pattern CARD_ID = java.util.regex.Pattern.compile("\\s*\\(\\d+\\)");

    /** Forge's card numbers out of a text: "Brigade (52)" is "Brigade". */
    static String withoutIds(final String s) {
        return CARD_ID.matcher(s).replaceAll("");
    }

    static String clean(final String s) {
        return s == null ? "" : s.replace("(Targeting ERROR)", "").replaceAll("\\s*\\n+\\s*", " ").trim();
    }

    static String braces(final String cost) {
        final String c = cost.trim();
        if (c.contains("{")) {
            return c;
        }
        final StringBuilder sb = new StringBuilder();
        for (final String part : c.split("\\s+")) {
            if (!part.isEmpty()) {
                sb.append('{').append(part).append('}');
            }
        }
        return sb.length() == 0 ? "{0}" : sb.toString();
    }

    // --- the dialog decisions -----------------------------------------------------------------------------------
    private static String picksProblem(final JsonObject a, final int count, final int min, final int max) {
        if (!a.has("picks")) {
            return "Pick from the options";
        }
        final JsonArray picks = a.getAsJsonArray("picks");
        final Set<Integer> seen = new java.util.HashSet<>();
        for (final JsonElement e : picks) {
            final int i = e.getAsInt();
            if (i < 0 || i >= count || !seen.add(i)) {
                return "Pick different options from the list";
            }
        }
        if (picks.size() < min || picks.size() > max) {
            return min == max ? "Pick " + min : "Pick " + min + " to " + max;
        }
        return null;
    }

    private <T> List<T> choose(final String text, final int min, final int max, final List<T> choices,
            final Function<T, String> display, final boolean ordered) {
        return choose(text, min, max, choices, display, ordered, null);
    }

    /**
     * "Name a card" (Pithing Needle, Meddling Mage, Cranial Extraction...): Forge offers every card face it
     * knows that fits (~30,000), sorted - as a list of choices, far too long to send or to pick from. It's
     * a "name_card" decision instead, answered {"name": "..."}: the name is checked against Forge's own list
     * (any case; a split card by either face or "A // B"), so a name the card doesn't allow is refused.
     */
    private <T> T nameCard(final String text, final List<T> choices) {
        final Map<String, T> byName = new HashMap<>();
        for (final T c : choices) {
            final String n = ((CardFaceView) c).getName();
            byName.putIfAbsent(n.toLowerCase(Locale.ROOT), c);
        }
        for (final T c : choices) {                     // the name on a printing, too: Mathise, Surge Channeler is Forge's
            final String n = ((CardFaceView) c).displayName();       // Simon, Wild Magic Sorcerer. Its own names come first
            if (n != null) {
                byName.putIfAbsent(n.toLowerCase(Locale.ROOT), c);
            }
        }
        final JsonObject f = new JsonObject();
        f.addProperty("allowed", choices.size());       // how many names it would take (one is asked)
        final JsonObject a = ask("name_card", text, f, x -> {
            if (!x.has("name") || x.get("name").getAsString().isBlank()) {
                return "Name a card";
            }
            final String n = x.get("name").getAsString().trim();
            return byName.containsKey(n.toLowerCase(Locale.ROOT)) ? null : n + " can't be named here";
        });
        if (a == null) {
            return choices.get(0);                      // the game ended: Forge's default
        }
        return byName.get(a.get("name").getAsString().trim().toLowerCase(Locale.ROOT));
    }

    private <T> List<T> choose(final String text, final int min, final int max, final List<T> choices,
            final Function<T, String> display, final boolean ordered, final CardView card) {
        if (choices.isEmpty()) {
            return new ArrayList<>();
        }
        final JsonArray opts = new JsonArray();
        for (final T c : choices) {
            final JsonObject o = option(c);
            if (display != null) {
                o.addProperty("label", clean(display.apply(c)));
            }
            opts.add(o);
        }
        final JsonObject f = new JsonObject();
        f.add("options", opts);
        f.addProperty("min", min);
        f.addProperty("max", max);
        f.addProperty("ordered", ordered);
        if (card != null) {
            f.addProperty("card", card.getId());           // what the choice is for (order's reference card)
            f.addProperty("card_name", card.getName());
        }
        final JsonObject a = ask("choose", text, f, x -> picksProblem(x, choices.size(), min, max));
        final List<T> out = new ArrayList<>();
        if (a == null) {                                // the game ended: Forge's default, the first ones
            for (int i = 0; i < min; i++) {
                out.add(choices.get(i));
            }
            return out;
        }
        a.getAsJsonArray("picks").forEach(e -> out.add(choices.get(e.getAsInt())));
        return out;
    }

    private int buttonsDialog(final String text, final List<String> labels) {
        return buttonsDialog(text, labels, null);
    }

    /** card: the card the question is about, when Forge names one (the table shows it with the buttons). */
    private int buttonsDialog(final String text, final List<String> labels, final CardView card) {
        final JsonArray opts = new JsonArray();
        labels.forEach(opts::add);
        final JsonObject f = new JsonObject();
        f.add("options", opts);
        if (card != null) {
            f.addProperty("card", card.getId());
            f.addProperty("card_name", card.getName());
        }
        final JsonObject a = ask("confirm", text, f, x -> picksProblem(x, labels.size(), 1, 1));
        return a == null ? 0 : a.getAsJsonArray("picks").get(0).getAsInt();
    }

    /** Lethal damage for a blocker now (Forge's own count: toughness less damage marked and already assigned this
     *  step), and 1 from a deathtouch source (702.2c) unless it already has lethal. */
    private static int lethal(final Card blocker, final boolean deathtouch) {
        if (blocker == null) {
            return 0;
        }
        if (blocker.isPlaneswalker() && !blocker.isCreature()) {
            // combatfix (design Decision 12, sweep #6): trample over planeswalkers puts the planeswalker at the end of
            // the blockers; its lethal amount is its loyalty less what's already assigned to it this step (702.19c).
            // Forge's getLethalDamage is toughness-based: 0 for a planeswalker. Deathtouch doesn't shorten it (702.2c
            // is about creatures).
            return Math.max(0, blocker.getCurrentLoyalty() - blocker.getTotalAssignedDamage());
        }
        final int need = Math.max(0, blocker.getLethalDamage());
        return deathtouch && need > 0 ? 1 : need;
    }

    /** Forge's keyword for Butcher Orgg's "divided as you choose" (Combat.assignAttackersDamage reads the same). */
    static final String DIVIDE = "You may assign CARDNAME's combat damage divided as you choose among "
            + "defending player and/or any number of creatures they control.";

    /** The attacker whose controller just said yes to dividing its damage as it chooses (HumanController), or -1. */
    private volatile int dividing = -1;

    /** HumanController: the answer to Forge's "divide <card>'s damage as you choose?" (combatfix, design Decision 11). */
    void dividing(final Card c, final boolean yes) {
        if (c != null && c.hasKeyword(DIVIDE)) {
            dividing = yes ? c.getId() : -1;
        }
    }

    private Map<CardView, Integer> damage(final CardView attacker, final List<CardView> blockers, final int amount,
            final GameEntityView defender) {
        final Card source = game.findById(attacker.getId());
        // combatfix (design Decision 11, sweep #1): trample from the attacker's keyword, as Forge's own dialog decides
        // it (VAssignCombatDamage: defender != null && trample). Forge passes the defender for every attacker it asks
        // about, and asks whenever two or more creatures block: reading "a defender was passed" as trample let a
        // non-trampler's damage go to the player - seen on real Forge (probe.py double: Prized Unicorn, 3 to the
        // player). Trample over planeswalkers is the same keyword. Damage divided as its controller chooses (Butcher
        // Orgg, said yes to) may go to the player too, with no lethal-first rule.
        final boolean trample = defender != null && source != null && source.hasKeyword(Keyword.TRAMPLE);
        final boolean divide = defender != null && source != null && dividing == source.getId();
        dividing = -1;
        final JsonObject f = new JsonObject();
        f.addProperty("card", attacker.getId());
        final JsonArray ids = new JsonArray();
        blockers.forEach(b -> ids.add(b.getId()));
        f.add("blockers", ids);
        f.addProperty("amount", amount);
        f.addProperty("trample", trample);
        if (divide) {
            f.addProperty("divide", true);
        }
        if (defender != null) {
            final GameEntity who = defender instanceof PlayerView pv ? game.getPlayer(pv) : game.findById(defender.getId());
            if (who != null) {
                f.add("defender", ViewState.ref(seats, who));
            }
        }
        System.err.println("VisionSort combat: damage from " + nameOf(attacker) + " (" + attacker.getId() + "): trample "
                + trample + ", divide " + divide + ", defender " + (defender == null ? "none" : defender.getName()));
        // each blocker's lethal damage, in the blockers' order: what it must get before any goes past it (rule
        // 702.19b - the user, 2026-11-26: fixed in 0.3.2; a person could trample over without killing a blocker)
        final boolean deathtouch = source != null && source.hasKeyword(Keyword.DEATHTOUCH);
        final Map<Integer, Integer> lethal = new HashMap<>();
        final JsonObject lethals = new JsonObject();                       // {"<blocker id>": n}
        for (final CardView v : blockers) {
            final int n = lethal(game.findById(v.getId()), deathtouch);
            lethal.put(v.getId(), n);
            lethals.addProperty(String.valueOf(v.getId()), n);
        }
        f.add("lethal", lethals);
        final JsonObject a = ask("damage", "Divide " + nameOf(attacker) + "'s " + amount + " damage", f, x -> {
            if (x.has("auto")) {
                return null;
            }
            if (!x.has("assign")) {
                return "Assign the damage, or let Forge do it";
            }
            final int past = x.has("to_defender") ? x.get("to_defender").getAsInt() : 0;
            int sum = past;
            if (sum < 0) {
                return "Damage can't be negative";
            }
            if (sum > 0 && !trample && !divide) {
                return "Only an attacker with trample assigns damage past its blockers";
            }
            final Map<Integer, Integer> given = new HashMap<>();
            for (final JsonElement e : x.getAsJsonArray("assign")) {
                final int id = e.getAsJsonArray().get(0).getAsInt();
                final int n = e.getAsJsonArray().get(1).getAsInt();
                if (!lethal.containsKey(id) || given.containsKey(id)) {
                    return "Assign damage to each blocker once";
                }
                if (n < 0) {
                    return "Damage can't be negative";
                }
                given.put(id, n);
                sum += n;
            }
            if (sum != amount) {
                return "Assign all " + amount + " damage";
            }
            if (past > 0 && trample && !divide) {
                for (final CardView v : blockers) {
                    if (given.getOrDefault(v.getId(), 0) < lethal.get(v.getId())) {
                        return nameOf(v) + " needs " + lethal.get(v.getId()) + " (lethal damage) before any can go past it";
                    }
                }
            }
            return null;
        });
        final Map<CardView, Integer> out = new HashMap<>();
        if (a == null || a.has("auto")) {
            // (as since 0.7: never less than lethal() asks, so "auto" always passes the check above, and a saved
            // game's auto answers replay as they were)
            int left = amount;
            for (int i = 0; i < blockers.size(); i++) {
                final Card b = game.findById(blockers.get(i).getId());
                final int kill = b == null ? 0 : b.isPlaneswalker() && !b.isCreature() ? lethal(b, false)
                        : deathtouch ? 1 : Math.max(0, b.getNetToughness() - b.getDamage());
                final int n = (i == blockers.size() - 1 && !trample) ? left : Math.min(left, kill);
                out.put(blockers.get(i), n);
                left -= n;
            }
            if (left > 0) {
                out.put(null, left);                     // trample: the rest to the player
            }
            return out;
        }
        for (final JsonElement e : a.getAsJsonArray("assign")) {
            final int id = e.getAsJsonArray().get(0).getAsInt();
            blockers.stream().filter(b -> b.getId() == id).findFirst()
                    .ifPresent(b -> out.put(b, e.getAsJsonArray().get(1).getAsInt()));
        }
        if (a.has("to_defender") && a.get("to_defender").getAsInt() > 0) {
            out.put(null, a.get("to_defender").getAsInt());
        }
        return out;
    }

    /** A card's name as the state names it (ViewState): the view's can be blank (seen: "Divide 's 2 damage"). */
    private String nameOf(final CardView v) {
        final Card c = game.findById(v.getId());
        final String n = c == null ? v.getName() : ViewState.nameOf(c, me);
        return n == null || n.isBlank() ? "the attacker" : n;
    }

    /** A number in a range (X, how many): Forge's GUI offers it as a list of numbers plus "Other". */
    private Integer number(final String text, final int min, final int max) {
        if (max <= min) {
            return min;
        }
        final int hi = max == Integer.MAX_VALUE ? min + NUMBER_SPAN : max;   // "any number": a range a person can use
        final JsonObject f = new JsonObject();
        f.addProperty("min", min);
        f.addProperty("max", hi);
        f.addProperty("can_cancel", true);
        final JsonObject a = ask("number", text, f, x -> {
            if (x.has("cancel")) {
                return null;
            }
            if (!x.has("number")) {
                return "Pick a number";
            }
            final int n = x.get("number").getAsInt();
            return n < min || n > hi ? "Pick a number from " + min + " to " + hi : null;
        });
        return a == null || a.has("cancel") ? null : a.get("number").getAsInt();
    }

    /** Dividing an amount among targets (damage, counters, shields): the "divide" decision. "auto": as even as it
     *  goes, the first targets getting what's left over. */
    private Map<Object, Integer> divide(final CardView source, final Map<Object, Integer> target, final int amount,
            final boolean atLeastOne, final String label) {
        final List<Object> keys = new ArrayList<>(target.keySet());
        final int floor = atLeastOne ? 1 : 0;
        final JsonArray opts = new JsonArray();
        keys.forEach(k -> opts.add(option(k)));
        final JsonObject f = new JsonObject();
        if (source != null) {
            f.addProperty("card", source.getId());
        }
        f.add("options", opts);
        f.addProperty("amount", amount);
        f.addProperty("at_least_one", atLeastOne);
        final String what = label == null || label.isBlank() ? "" : " " + label;
        final JsonObject a = keys.size() <= 1 ? null : ask("divide",
                "Divide " + amount + what + (source == null ? "" : " from " + source.getName()), f, x -> {
                    if (x.has("auto")) {
                        return null;
                    }
                    if (!x.has("divide")) {
                        return "Divide the amount";
                    }
                    int sum = 0;
                    final Set<Integer> seen = new java.util.HashSet<>();
                    for (final JsonElement e : x.getAsJsonArray("divide")) {
                        final int i = e.getAsJsonArray().get(0).getAsInt();
                        final int n = e.getAsJsonArray().get(1).getAsInt();
                        if (i < 0 || i >= keys.size() || !seen.add(i) || n < floor) {
                            return atLeastOne ? "Give each target at least 1" : "Divide it among the targets";
                        }
                        sum += n;
                    }
                    if (atLeastOne && seen.size() < keys.size()) {
                        return "Give each target at least 1";
                    }
                    return sum == amount ? null : "Divide all " + amount;
                });
        final Map<Object, Integer> out = new java.util.LinkedHashMap<>();
        if (a == null || a.has("auto")) {
            int left = amount;
            for (int i = 0; i < keys.size(); i++) {
                final int even = amount / keys.size() + (i < amount % keys.size() ? 1 : 0);
                final int n = Math.min(left, Math.max(floor, even));
                out.put(keys.get(i), n);
                left -= n;
            }
            return out;
        }
        keys.forEach(k -> out.put(k, 0));
        for (final JsonElement e : a.getAsJsonArray("divide")) {
            out.put(keys.get(e.getAsJsonArray().get(0).getAsInt()), e.getAsJsonArray().get(1).getAsInt());
        }
        return out;
    }

    /** Forge's GUI interface, as the play protocol. */
    private final class Gui extends AbstractGuiGame {
        @Override
        protected void updateCurrentPlayer(final PlayerView player) {
        }

        @Override
        public void openView(final TrackableCollection<PlayerView> myPlayers) {
        }

        @Override
        public void showCombat() {
        }

        @Override
        public void showPromptMessage(final PlayerView playerView, final String message, final CardView card) {
            prompt = message == null ? "" : message;
            if (awaitingAsync && !applying && shown != null && top() == shown && !finished(shown)) {
                awaitingAsync = false;                  // a payment made on a game thread, with more to pay: ask again
                final Input in = shown;
                SwingUtilities.invokeLater(() -> deliver(in, 0));
            } else if (!applying) {
                final Input shows = top();
                SwingUtilities.invokeLater(() -> inputChanged(shows));      // after the input has set its buttons too
            }
        }

        /** Not Forge's "Waiting for Konstari...", with its dead buttons: the next question was sent as that (seen once in a
         *  whole run on a busy PC, a question with nothing to pick). */
        @Override
        public void awaitNextInput() {
        }

        @Override
        public void updateButtons(final PlayerView owner, final String label1, final String label2,
                final boolean enable1, final boolean enable2, final boolean focus1) {
            buttons[0] = label1 == null ? "" : label1;
            buttons[1] = label2 == null ? "" : label2;
            enabled[0] = enable1;
            enabled[1] = enable2;
        }

        @Override
        public void flashIncorrectAction() {
            if (applying && complaint == null) {
                complaint = "Forge won't take that";
            }
        }

        @Override
        public void alertUser() {
        }

        @Override
        public void finishGame() {
        }

        @Override
        public void setPanelSelection(final CardView hostCard) {
        }

        @Override
        public void setCard(final CardView card) {
        }

        @Override
        public void setPlayerAvatar(final LobbyPlayer player, final IHasIcon ihi) {
        }

        @Override
        public boolean isUiSetToSkipPhase(final PlayerView playerTurn, final PhaseType phase) {
            final Player turn = game.getPlayer(playerTurn);
            final boolean mine = turn != null && turn.getId() == me.getId();
            return !stopsYou(s -> (mine ? s.mine() : s.theirs()).contains(phase));
        }

        @Override
        public void message(final String message, final String title) {
            if (applying) {
                complaint = clean(message);
            } else {
                owner.note(clean(message));
            }
        }

        @Override
        public void showErrorDialog(final String message, final String title) {
            message(message, title);
        }

        @Override
        public boolean showConfirmDialog(final String message, final String title, final String yesButtonText,
                final String noButtonText, final boolean defaultYes) {
            return buttonsDialog(message, List.of(yesButtonText, noButtonText)) == 0;
        }

        @Override
        public int showOptionDialog(final String message, final String title, final FSkinProp icon,
                final List<String> options, final int defaultOption) {
            return buttonsDialog(message, options);
        }

        @Override
        public String showInputDialog(final String message, final String title, final FSkinProp icon,
                final String initialInput, final List<String> inputOptions, final boolean isNumeric) {
            if (inputOptions == null || inputOptions.isEmpty()) {
                return initialInput;                    // free text: not part of the protocol; Forge's default
            }
            return inputOptions.get(buttonsDialog(message, inputOptions));
        }

        @Override
        public boolean confirm(final CardView c, final String question, final boolean defaultIsYes,
                final List<String> options) {
            return buttonsDialog(question, options == null || options.size() < 2 ? List.of("Yes", "No") : options, c) == 0;
        }

        @Override
        public <T> List<T> getChoices(final String message, final int min, final int max, final List<T> choices,
                final List<T> selected, final FSerializableFunction<T, String> display) {
            if (min < 0 || max < 0) {                    // Forge showing a list, not asking: a note in the log
                final List<String> names = new ArrayList<>();
                for (final T c : choices) {
                    final String n = display == null ? label(c) : display.apply(c);
                    if (!n.startsWith("===")) {
                        names.add(n);
                    }
                }
                owner.note(clean(message) + ": " + String.join(", ", names));
                return new ArrayList<>();
            }
            if (min >= choices.size()) {
                return new ArrayList<>(choices);         // nothing to choose: all of them
            }
            if (max == 1 && choices.size() > NAME_LIST_MAX && choices.get(0) instanceof CardFaceView) {
                return List.of(nameCard(message, choices));   // "name a card": every card Forge knows
            }
            return choose(message, min, Math.max(min, Math.min(max, choices.size())), choices,
                    display == null ? null : display::apply, false);
        }

        @Override
        public <T> OrderResult<T> order(final String title, final String top, final int remainingObjectsMin,
                final int remainingObjectsMax, final List<T> sourceChoices, final List<T> destChoices,
                final CardView referenceCard, final boolean sideboardingMode, final boolean showRememberCheckbox) {
            // Forge's dual list: cards move from the source to the result, and remainingObjectsMin / Max bound
            // how many stay behind (-1: no bound). 0 / 0 means all of them, in order; anything else is a choice of
            // which to move, in order (many() comes here: scry's "cards to put on the bottom"). Treating every
            // call as "order them all" moved every scried card to the bottom.
            final List<T> result = new ArrayList<>(destChoices == null ? List.of() : destChoices);
            final int n = sourceChoices.size();
            final int minMove = remainingObjectsMax < 0 ? 0 : Math.max(0, n - remainingObjectsMax);
            final int maxMove = remainingObjectsMin < 0 ? n : Math.max(0, n - remainingObjectsMin);
            if (maxMove == 0) {
                return new OrderResult<>(result, false);
            }
            if (minMove == n && n == 1) {
                result.addAll(sourceChoices);
                return new OrderResult<>(result, false);
            }
            final String text = minMove == n && top != null ? title + " (the first is " + top + ")" : title;
            result.addAll(choose(text, minMove, maxMove, sourceChoices, null, true, referenceCard));
            return new OrderResult<>(result, false);
        }

        @Override
        public List<PaperCard> sideboard(final CardPool sideboard, final CardPool main, final String message) {
            return null;
        }

        @Override
        public GameEntityView chooseSingleEntityForEffect(final String title,
                final List<? extends GameEntityView> optionList, final DelayedReveal delayedReveal,
                final boolean isOptional) {
            final List<GameEntityView> picked = choose(title, isOptional ? 0 : 1, 1,
                    new ArrayList<GameEntityView>(optionList), null, false);
            return picked.isEmpty() ? null : picked.get(0);
        }

        @Override
        public List<GameEntityView> chooseEntitiesForEffect(final String title,
                final List<? extends GameEntityView> optionList, final int min, final int max,
                final DelayedReveal delayedReveal) {
            return choose(title, min, Math.max(min, Math.min(max, optionList.size())),
                    new ArrayList<GameEntityView>(optionList), null, false);
        }

        @Override
        public List<CardView> manipulateCardList(final String title, final Iterable<CardView> cards,
                final Iterable<CardView> manipulable, final boolean toTop, final boolean toBottom,
                final boolean toAnywhere) {
            final List<CardView> out = new ArrayList<>();
            cards.forEach(out::add);
            return out;                                  // keep the order (Forge's default)
        }

        @Override
        public Integer getInteger(final String message, final int min, final int max, final boolean sortDesc) {
            return number(message, min, max);
        }

        @Override
        public Integer getInteger(final String message, final int min, final int max, final int cutoff) {
            return number(message, min, max);
        }

        @Override
        public SpellAbilityView getAbilityToPlay(final CardView hostCard, final List<SpellAbilityView> abilities,
                final ITriggerEvent triggerEvent) {
            if (abilities.size() == 1) {
                return abilities.get(0);
            }
            final List<SpellAbilityView> picked = choose(hostCard.getName() + ": which ability?", 0, 1, abilities,
                    null, false);
            return picked.isEmpty() ? null : picked.get(0);
        }

        @Override
        public Map<CardView, Integer> assignCombatDamage(final CardView attacker, final List<CardView> blockers,
                final int damage, final GameEntityView defender, final boolean overrideOrder, final boolean maySkip) {
            return damage(attacker, blockers, damage, defender);
        }

        @Override
        public Map<Object, Integer> assignGenericAmount(final CardView effectSource, final Map<Object, Integer> target,
                final int amount, final boolean atLeastOne, final String amountLabel) {
            return divide(effectSource, target, amount, atLeastOne, amountLabel);
        }
    }
}
