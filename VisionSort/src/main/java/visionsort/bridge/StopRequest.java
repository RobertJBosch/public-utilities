/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.util.Set;

import com.google.common.eventbus.Subscribe;
import com.google.gson.JsonObject;

import forge.game.Game;
import forge.game.event.GameEvent;
import forge.game.event.GameEventTurnBegan;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;

/**
 * A Test game's Stop (the "stop" command), for one running play game. Owned by its PlayCommand.
 *
 * The serve thread asks ({@link #ask}), noting the turn and whose it is at that moment - as Forge last announced
 * them (its turn-began event, one value from the game thread): read off the game's phase handler from the serve
 * thread, the number and the owner could come from either side of a turn change (seen in the real-Forge tier: a
 * stop said "at once" on the other seat's turn). Each seat's
 * DecisionHook then checks at every real top-level decision, on the game thread ({@link #check}):
 *  - the turn is past the one asked on: the game ends here ("after_turn": that turn finished, and the
 *    next one's untap, upkeep and draw happened, but nobody has acted in it);
 *  - the turn belongs to a seat in "now_on" (the deck under test): the game ends here ("at_once").
 * Ending is replay's stop at a step: GameRecorder.StopAtStep, an Error, so Forge's catch (Exception)
 * blocks let it through; if Forge swallowed it somewhere and plays on, the next decision throws again.
 *
 * Why at a decision and not on Forge's turn-began event: Forge's event bus catches what a listener
 * throws, so a listener can't unwind the game, and ending the game inside Forge's turn change would
 * clear the controllers half-way through it.
 *
 * A turn still going after the grace ("grace_s") is ended from outside by PlayCommand's wait, the time
 * limit's way ({@link #graceRanOut}). Pre-flight on Forge 2.0.16 (27 stops): "at once" came 0-930 ms
 * after the stop (a look-ahead decision being thought about finishes first); the slowest turn seen was
 * 26.4 s, Hardest at a 4-seat table.
 *
 * Checking costs nothing until a stop is asked, so a game that isn't stopped plays exactly as before.
 */
final class StopRequest {
    private volatile Set<String> nowOn;   // null until a stop is asked
    private volatile long askedNs;
    private volatile long graceNs;
    private volatile int askedTurn = -1;
    private volatile String askedOwner = "";
    private volatile Turn current;        // the turn under way, as Forge announced it (null: before the first)
    private volatile String how;          // at_once / after_turn / grace, once the game is stopped
    private volatile long stoppedNs;

    private record Turn(int number, String owner) {}

    /** The game, once created and before it starts: its turns are followed from here on. */
    void attach(final Game g) {
        g.subscribeToEvents(this);
    }

    @Subscribe
    public void onEvent(final GameEvent event) {
        if (event instanceof GameEventTurnBegan t) {
            current = new Turn(t.turnNumber(), t.turnOwner() == null ? "" : t.turnOwner().getName());
        }
    }

    /** From the serve thread. The turn and its owner are read once, without the game thread's lock. */
    void ask(final Set<String> seats, final int graceS) {
        if (nowOn != null) {
            return;   // asked once: the first stop's turn stands
        }
        askedNs = System.nanoTime();
        graceNs = graceS * 1_000_000_000L;
        final Turn t = current;
        if (t != null) {
            askedTurn = t.number();
            askedOwner = t.owner();
        }
        nowOn = seats;
        System.err.println("VisionSort stop: asked on turn " + askedTurn + " (" + describeOwner() + "), now on "
                + seats + ", grace " + graceS + " s");
    }

    boolean asked() {
        return nowOn != null;
    }

    boolean stopped() {
        return how != null;
    }

    /** On the game thread, at each real top-level decision (DecisionHook): may end the game here. */
    void check(final Game g) {
        final Set<String> seats = nowOn;
        if (seats == null) {
            return;
        }
        if (how != null) {
            throw new GameRecorder.StopAtStep();   // Forge caught it somewhere and played on: again
        }
        final PhaseHandler ph = g.getPhaseHandler();
        final Player p = ph.getPlayerTurn();
        if (askedTurn > 0 && ph.getTurn() > askedTurn) {
            fire("after_turn");
        } else if (askedTurn <= 0 || seats.contains(p == null ? "" : p.getName())) {
            fire("at_once");   // before the first turn, there's no turn to finish
        }
    }

    /** From PlayCommand's wait: true once, when a stopped game's turn has outlived the grace. */
    boolean graceRanOut() {
        if (nowOn == null || how != null || System.nanoTime() - askedNs <= graceNs) {
            return false;
        }
        how = "grace";
        stoppedNs = System.nanoTime();
        System.err.println("VisionSort stop: grace ran out on turn " + askedTurn + " (" + describeOwner() + "), "
                + (stoppedNs - askedNs) / 1_000_000 + " ms after the stop - ending the game from outside");
        return true;
    }

    private void fire(final String h) {
        stoppedNs = System.nanoTime();
        how = h;
        System.err.println("VisionSort stop: ended " + h + " - asked on turn " + askedTurn + " (" + describeOwner()
                + "), " + (stoppedNs - askedNs) / 1_000_000 + " ms after the stop");
        throw new GameRecorder.StopAtStep();
    }

    private String describeOwner() {
        return askedOwner.isEmpty() ? "before the first turn" : askedOwner + "'s turn";
    }

    /** The reply's "stop": the turn it was asked on, whose it was, how the game ended and how long after. */
    JsonObject toJson() {
        final JsonObject o = new JsonObject();
        o.addProperty("turn_owner", askedOwner);
        o.addProperty("turn", askedTurn);
        o.addProperty("how", how);
        o.addProperty("ms_after_stop", (stoppedNs - askedNs) / 1_000_000);
        return o;
    }
}
