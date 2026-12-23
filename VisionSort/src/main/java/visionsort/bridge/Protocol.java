/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.util.HashSet;
import java.util.Set;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * JSON lines in both directions. Every request has a "cmd" and may have an "id"; every reply echoes
 * the id, so VisionSort can match them up.
 *
 *   {"cmd":"ping"}                    -> {"type":"pong"}
 *   {"cmd":"resolve","names":[...]}   -> {"type":"resolved", "names":{name: Forge's name or null}}
 *                                        (see ResolveCommand)
 *   {"cmd":"profiles"}                -> {"type":"profiles", "settings":[...], "profiles":{...}}
 *                                        (every Forge AI setting with its explanation, and the
 *                                        values of Forge's profiles - see Skills.catalogue())
 *   {"cmd":"play", ...}               -> {"type":"result", ...}   (see {@link PlayCommand})
 *                                        with "turns": true, {"type":"turn", "game":<its id>, ...} as each
 *                                        turn begins (0.13.1)
 *   {"cmd":"stop", "game":<the play's id>, "now_on":["<seat>"], "grace_s":60}
 *                                     -> no reply of its own: the play's result says "stopped"
 *                                        (see StopRequest)
 *   {"cmd":"play_human", ...}         -> {"type":"started", ...}, then the game's messages until
 *                                        "ended" (see {@link HumanGame}); one such game at a time
 *   {"cmd":"watch", ...}              -> an AI game streamed like play_human, for the table (see HumanGame)
 *   {"cmd":"answer" | "concede" | "stops" | "end", "game":...}   to the running play_human game
 *   {"cmd":"quit"}                    -> the process ends
 *
 * A play game runs on a worker thread, and requests are read while it plays: "stop" for that game,
 * "ping" and "quit" (the process ends, and the game with it). Anything else is refused with "A game
 * is running": Forge plays one game at a time. A stop for a game that isn't running is the normal
 * race of Stop pressed as a game ends (its result is already on its way): logged and ignored.
 *
 * On start-up, before any request: {"type":"ready","contract":1,"forge":"2.0.16","bridge":"0.21.0","startup_ms":...,
 * "repeatable":true} - "contract" is CONTRACT, which VisionSort compares with its own; "bridge" is this jar's own version (its manifest; missing when run from classes), so a
 * save names the bridge that played it even when the jar isn't the one VisionSort pins.
 * A request that fails gets {"type":"error","message":...}; the bridge keeps serving. A reply with
 * "restart_required" (a game thread that wouldn't stop, or the JVM out of memory) is the last one:
 * the process exits after it, and VisionSort starts a new bridge.
 */
final class Protocol {
    /**
     * What VisionSort and this bridge say to each other, as a number: VisionSort runs a bridge only when it's its own
     * (0.20.0). It goes up when a VisionSort built for the current number would play wrong with this bridge - README.md,
     * "The contract" - and never for a fix or a new field. The pom's bridge.contract, for the manifest, is the same.
     */
    static final int CONTRACT = 1;

    private final BufferedReader in;
    private final PrintStream out;
    // serializeNulls: a decision that chose nothing (a pass, a declined option) must say "chosen": null,
    // not leave the field out - otherwise passes look like decisions that never finished
    private final Gson gson = new com.google.gson.GsonBuilder().serializeNulls().create();
    private volatile HumanGame human;      // the game against you, while it runs
    private volatile RunningPlay playing;  // the AI game (play), while it runs
    /** A stop's grace when the request doesn't give one: VisionSort's battle.stop_turn_grace_s. */
    private static final int DEFAULT_STOP_GRACE_S = 60;
    /** How long a game you've left gets to stop before the next one starts. */
    private static final long LEFT_GAME_STOP_MS = 15_000;

    Protocol(final BufferedReader in, final PrintStream out) {
        this.in = in;
        this.out = out;
    }

    void ready(final String forgeVersion, final long startupMs, final boolean repeatable) {
        final JsonObject m = message("ready", null);
        m.addProperty("contract", CONTRACT);
        m.addProperty("forge", forgeVersion);
        final String bridge = Protocol.class.getPackage().getImplementationVersion();
        if (bridge != null) {
            m.addProperty("bridge", bridge);
        }
        m.addProperty("startup_ms", startupMs);
        m.addProperty("repeatable", repeatable);   // see Main.repeatable()
        m.addProperty("work_clock", WorkClock.installed());   // the look-ahead counts work, not time
        send(m);
    }

    /** Answer requests until "quit" or the end of stdin (VisionSort closed the pipe). */
    void serve() throws IOException {
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            JsonObject req = null;
            try {
                req = JsonParser.parseString(line).getAsJsonObject();
                final String cmd = req.has("cmd") ? req.get("cmd").getAsString() : "";
                final RunningPlay running = playing;
                if (running != null && !Set.of("stop", "ping", "quit").contains(cmd)) {
                    send(error(req, "A game is running: Forge plays one game at a time"));
                    continue;
                }
                switch (cmd) {
                    case "ping" -> send(message("pong", req));
                    case "resolve" -> send(ResolveCommand.run(req, message("resolved", req)));
                    case "profiles" -> {
                        final JsonObject m = message("profiles", req);
                        Skills.catalogue().entrySet().forEach(x -> m.add(x.getKey(), x.getValue()));
                        send(m);
                    }
                    case "watch" -> {
                        if (!leftGameStopped(req)) {
                            return;
                        }
                        if (human != null && !human.over()) {
                            send(error(req, "A game is already running: end it first"));
                        } else {
                            human = HumanGame.create(req, this::send, true);
                            send(human.started(message("started", req)));
                            human.start();
                        }
                    }
                    case "play_human" -> {
                        if (!leftGameStopped(req)) {             // a walk back: the game just left is stopping
                            return;
                        }
                        if (human != null && !human.over()) {
                            send(error(req, "A game against you is already running: end it first"));
                        } else {
                            human = HumanGame.create(req, this::send);
                            send(human.started(message("started", req)));
                            human.start();
                        }
                    }
                    case "answer", "concede", "stops", "end" -> {
                        final HumanGame g = human;
                        if (g == null || g.over()) {
                            if (!cmd.equals("end")) {
                                send(error(req, "No game against you is running"));
                            }
                        } else if (req.has("game") && !req.get("game").getAsString().equals(g.id())) {
                            send(error(req, "That game is over"));
                        } else {
                            g.command(cmd, req);
                        }
                    }
                    case "play" -> {
                        if (!leftGameStopped(req)) {             // a Test run right after leaving a game
                            return;
                        }
                        if (human != null && !human.over()) {
                            send(error(req, "A game against you is running: Forge plays one game at a time"));
                            continue;
                        }
                        final RunningPlay play = new RunningPlay(idOf(req, "id"), new PlayCommand(req, this::send));
                        playing = play;
                        final JsonObject r = req;
                        final Thread worker = new Thread(() -> play(play, r), "VisionSort play");
                        worker.start();
                    }
                    case "stop" -> {
                        final String game = idOf(req, "game");
                        if (running != null && running.id().equals(game)) {
                            final Set<String> nowOn = new HashSet<>();
                            if (req.has("now_on")) {
                                req.getAsJsonArray("now_on").forEach(x -> nowOn.add(x.getAsString()));
                            }
                            final int graceS = req.has("grace_s") ? req.get("grace_s").getAsInt() : DEFAULT_STOP_GRACE_S;
                            System.err.println("VisionSort stop: for game " + game);
                            running.command().stop(nowOn, graceS);
                        } else {
                            System.err.println("VisionSort stop: for game " + game + ", which isn't running - ignored");
                        }
                    }
                    case "quit" -> {
                        if (human != null) {
                            human.end();
                        }
                        return;
                    }
                    default -> send(error(req, "Unknown command: " + cmd));
                }
            } catch (VirtualMachineError e) {
                // out of memory and the like: the process can't be trusted for another game
                e.printStackTrace();
                final JsonObject m = error(req, e.getClass().getSimpleName() + ": " + e.getMessage());
                m.addProperty("restart_required", true);
                send(m);
                return;
            } catch (Throwable e) {   // any other failure (assertion, linkage, a card script) fails this request only
                e.printStackTrace();
                send(error(req, e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        }
    }

    /** A play game and the id its request came with (what a stop names). */
    private record RunningPlay(String id, PlayCommand command) {}

    /** On the worker thread: the game, then its result. */
    private void play(final RunningPlay play, final JsonObject req) {
        JsonObject result;
        try {
            result = play.command().run(message("result", req));
        } catch (VirtualMachineError e) {
            // out of memory and the like: the process can't be trusted for another game
            e.printStackTrace();
            result = error(req, e.getClass().getSimpleName() + ": " + e.getMessage());
            result.addProperty("restart_required", true);
        } catch (Throwable e) {   // any other failure fails this game only
            e.printStackTrace();
            result = error(req, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        if (result.has("restart_required")) {
            send(result);
            System.exit(0);   // a game thread wouldn't stop: end the process, VisionSort starts a new one
        }
        playing = null;   // before the result: the next request can come the moment it's sent
        send(result);
    }

    private static String idOf(final JsonObject req, final String key) {
        return req.has(key) ? req.get(key).toString() : "";
    }

    private JsonObject message(final String type, final JsonObject req) {
        final JsonObject m = new JsonObject();
        m.addProperty("type", type);
        if (req != null && req.has("id")) {
            m.add("id", req.get("id"));
        }
        return m;
    }

    /** A game that was left (a walk back, or one stopped at its time limit) stops before the next starts, whichever
     * kind that is: a Test run begun while a look-ahead AI was still thinking in the game just left had every game
     * refused until it had thought it through. One that won't stop is stuck in Forge: the process is replaced
     * (restart_required), rather than refusing every game after it. */
    private boolean leftGameStopped(final JsonObject req) throws InterruptedException {
        final HumanGame g = human;
        if (g != null && !g.over() && g.abandoned() && !g.awaitStop(LEFT_GAME_STOP_MS)) {
            final JsonObject e = error(req, "The game that was left wouldn't stop: Forge has to restart");
            e.addProperty("restart_required", true);
            send(e);
            return false;
        }
        return true;
    }

    private JsonObject error(final JsonObject req, final String text) {
        final JsonObject m = message("error", req);
        m.addProperty("message", text);
        return m;
    }

    synchronized void send(final JsonObject m) {
        out.println(gson.toJson(m));
        out.flush();
    }
}
