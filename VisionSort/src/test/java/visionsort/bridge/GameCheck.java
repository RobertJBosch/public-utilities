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
import java.io.ByteArrayOutputStream;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import com.google.common.eventbus.AllowConcurrentEvents;
import com.google.common.eventbus.Subscribe;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import forge.GuiDesktop;
import forge.game.Game;
import forge.game.event.GameEvent;
import forge.gui.GuiBase;
import forge.model.FModel;

/**
 * Plays real games over the protocol, in this process, and checks how they end and what they show: conceding at a table
 * the others play on at, a hand a card reveals, a Test game begun right after a game was left, the log of a land that
 * gained a keyword, and games Forge won't stop. README.md, "Building", says how to run it.
 *
 * Arguments: a folder for its decks, then the checks to run (none: all but "limit", which ends the process with 3 - that's
 * what it checks; "concede:blocks" is the one that says so). It exits with 1 when something was wrong.
 */
final class GameCheck {
    private static final BlockingQueue<JsonObject> MESSAGES = new LinkedBlockingQueue<>();
    private static final long HUNG_S = 60;
    private static final long SILENT_S = 20;            // these AIs answer in well under a second
    private static final String[] FAST = {"Zurgo Bellstriker", "40 Valley Dasher", "59 Mountain"};
    private static Path decks;
    private static PipedWriter requests;
    private static Protocol protocol;
    private static Thread serving;
    private static int ids;
    private static int wrong;
    private static String only = "";

    private GameCheck() {}

    public static void main(final String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        final PrintStream say = System.out;
        System.setOut(System.err);
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, null);
        decks = Files.createDirectories(Path.of(args[0]));
        requests = new PipedWriter();
        final BufferedReader in = new BufferedReader(new PipedReader(requests, 1 << 16));
        protocol = new Protocol(in, new PrintStream(new ByteArrayOutputStream()) {
            @Override
            public void println(final String line) {
                final JsonObject m = JsonParser.parseString(line).getAsJsonObject();
                if (m.has("restart_required")) {
                    say.println("   (the bridge said: " + m + ")");
                }
                MESSAGES.add(m);
            }
        });
        serving = new Thread(() -> {
            try {
                protocol.serve();
            } catch (Exception e) {
                e.printStackTrace();
            }
        }, "requests");
        serving.setDaemon(true);
        serving.start();

        final List<String> which = args.length > 1 ? List.of(args).subList(1, args.length)
                : List.of("concede", "hand", "log", "stops", "left", "stuck");
        for (final String check : which) {
            only = check.contains(":") ? check.substring(check.indexOf(':') + 1) : "";
            switch (check.replaceFirst(":.*", "")) {
                case "concede" -> concede(say);
                case "hand" -> hand(say);
                case "log" -> log(say);
                case "stops" -> stops(say);
                case "left" -> left(say);
                case "stuck" -> stuck(say);
                case "limit" -> limit(say);
                default -> throw new IllegalArgumentException("No check called " + check);
            }
        }
        say.println(wrong == 0 ? "GameCheck: all right" : "GameCheck: " + wrong + " WRONG");
        System.exit(wrong == 0 ? 0 : 1);
    }

    // --- conceding with three others in the game -----------------------------------------------------------------------
    private static void concede(final PrintStream say) throws Exception {
        final String[] mine = {"Zurgo Bellstriker", "20 Valley Dasher", "20 Lightning Bolt", "59 Mountain"};
        conceding(say, "with priority", FAST, d -> kind(d, "priority") && turn(d) >= 2, false);
        conceding(say, "at your mulligan", FAST, d -> kind(d, "mulligan"), false);
        conceding(say, "when a creature of yours has to attack", FAST, d -> kind(d, "attackers") && filled(d, "must_attack"), false);
        conceding(say, "as you choose blocks", new String[] {"Zurgo Bellstriker", "40 Raging Goblin", "59 Mountain"}, d -> kind(d, "blockers"), false);
        conceding(say, "while paying for a spell", FAST, d -> kind(d, "pay_mana"), false);
        conceding(say, "while choosing targets", mine, d -> kind(d, "targets"), false);
        conceding(say, "in a dialog (scry)", new String[] {"Zurgo Bellstriker", "40 Magma Jet", "59 Mountain"},
                d -> kind(d, "choose"), false);
        conceding(say, "while an AI is thinking", FAST, null, false);
        conceding(say, "and the game is played to its end", FAST, d -> kind(d, "priority") && turn(d) >= 2, true);
    }

    /** when: the decision to concede at; null: at an AI's first "thinking" from turn 2 on. */
    private static void conceding(final PrintStream say, final String how, final String[] deck,
            final Predicate<JsonObject> when, final boolean toTheEnd) throws Exception {
        if (!how.contains(only)) {
            return;
        }
        final String game = playHuman(deck, FAST, FAST, FAST);
        final String what = "conceding " + how + ": the others play on";
        int at = 0;
        while (true) {
            final JsonObject m = next(HUNG_S);
            if (m == null || type(m, "ended") || type(m, "failed")) {
                check(say, what + " (never got there: " + brief(m) + ")", false);
                end(game);
                return;
            }
            at = m.has("state") ? turn(m) : at;
            if (type(m, "decision") && when != null && when.test(m) || type(m, "thinking") && when == null && at >= 2) {
                break;
            }
            if (type(m, "decision")) {
                answer(game, m);
            }
        }
        final JsonObject c = new JsonObject();
        c.addProperty("cmd", "concede");
        c.addProperty("game", game);
        send(c);
        boolean out = false;
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(toTheEnd ? 600 : HUNG_S);
        String then = "nothing more came";
        while (System.nanoTime() < until) {
            final JsonObject m = next(SILENT_S);
            if (m == null) {
                then += ", then nothing for " + SILENT_S + " s";
                break;
            }
            if (type(m, "failed") || type(m, "decision") && out) {
                then = brief(m);
                break;
            }
            if (type(m, "ended")) {
                final String reason = m.get("reason").getAsString();
                check(say, what + " (" + reason + ")", reason.endsWith("won (you were out: you conceded)"));
                return;
            }
            if (m.has("state")) {
                out |= m.getAsJsonObject("state").getAsJsonArray("players").get(0).getAsJsonObject().get("lost").getAsBoolean();
                then = "turn " + turn(m) + " after turn " + at + (out ? ", you're out" : ", you're still in");
                if (out && !toTheEnd && turn(m) >= at + 2) {
                    check(say, what + " (" + then + ")", true);
                    end(game);
                    return;
                }
            }
        }
        check(say, what + " (" + then + ")", false);
        end(game);
    }

    // --- what the table shows ------------------------------------------------------------------------------------------
    private static void hand(final PrintStream say) throws Exception {
        final String game = playHuman(new String[] {"Talrand, Sky Summoner", "40 Telepathy", "59 Island"}, FAST);
        boolean hidden = false;
        while (true) {
            final JsonObject m = next(HUNG_S);
            if (m == null || type(m, "ended") || type(m, "failed") || m.has("state") && turn(m) > 12) {
                check(say, "Telepathy shows the opponent's hand (never got there: " + brief(m) + ")", false);
                break;
            }
            if (!type(m, "decision")) {
                continue;
            }
            int seen = 0;
            int unseen = 0;
            boolean telepathy = false;
            for (final JsonElement e : m.getAsJsonObject("state").getAsJsonArray("cards")) {
                final JsonObject c = e.getAsJsonObject();
                final String zone = c.get("zone").getAsString();
                telepathy |= zone.equals("battlefield") && "Telepathy".equals(string(c, "name"));
                if (zone.equals("hand") && c.get("owner").getAsInt() == 1) {
                    seen += c.has("name") ? 1 : 0;
                    unseen += c.has("name") ? 0 : 1;
                }
                if (zone.equals("library") && c.has("name")) {
                    check(say, "no library card is named: " + c, false);
                }
            }
            if (!telepathy && seen > 0) {
                check(say, "the opponent's hand is hidden without Telepathy", false);
            }
            hidden |= !telepathy && unseen > 0;
            if (telepathy && seen + unseen > 0) {
                check(say, "Telepathy shows the opponent's hand, hidden before it (" + seen + " seen, " + unseen + " hidden)",
                        hidden && unseen == 0);
                break;
            }
            answer(game, m);
        }
        end(game);
    }

    private static void log(final PrintStream say) throws Exception {
        final String game = playHuman(new String[] {"Azusa, Lost but Seeking", "40 Heroic Intervention", "59 Forest"}, FAST);
        String line = "never cast";
        while (line.equals("never cast")) {
            final JsonObject m = next(HUNG_S);
            if (m == null || type(m, "ended") || type(m, "failed") || m.has("state") && turn(m) > 14) {
                break;
            }
            for (final JsonElement e : m.has("log") ? m.getAsJsonArray("log") : new JsonArray()) {
                if (e.getAsString().startsWith("Heroic Intervention ") && e.getAsString().contains("Forest")) {
                    line = e.getAsString();
                }
            }
            if (type(m, "decision")) {
                answer(game, m);
            }
        }
        check(say, "a land that gains keywords is only said to gain them (" + line + ")",
                line.matches("Heroic Intervention gave .*Forest.* hexproof and indestructible\\."));
        end(game);
    }

    // --- a change of stops, replayed -----------------------------------------------------------------------------------
    private static final int ANSWERS = 30;

    /** Each way a change can be made, then the game replayed from what VisionSort keeps: the answers and the changes in the
     *  order they were sent, which doesn't say more about when a change was made. */
    private static void stops(final PrintStream say) throws Exception {
        final JsonObject usual = stops("main1,blockers,main2", "blockers,end", true, false);
        changing(say, "no change (what the others are compared with)", 7, usual, m -> false, null, ANSWERS);
        changing(say, "a stop turned off at the decision it led to", 7, usual,
                m -> type(m, "decision") && at(m, 1, "end"), stops("main1,blockers,main2", "blockers", true, false), ANSWERS);
        changing(say, "a stop turned on for a step already past", 7, usual,
                m -> type(m, "decision") && at(m, 0, "main1") && turn(m) > 2, stops("upkeep,draw,main1,main2", "end", true, false), ANSWERS);
        changing(say, "your own spells, turned off with one on the stack", 7, stops("main1,main2", "end", true, true),
                m -> type(m, "decision") && stack(m, 0), stops("main1,main2", "end", true, false), ANSWERS);
        changing(say, "the AI's spells, turned off with one on the stack", 7, usual,
                m -> type(m, "decision") && stack(m, 1), stops("main1,blockers,main2", "blockers,end", false, false), ANSWERS);
        for (int seed = 7; seed < 12; seed++) {
            changing(say, "every stop turned on while the AI plays (seed " + seed + ")", seed, usual,
                    GameCheck::partway, stops("upkeep,draw,main1,main2,end", "upkeep,draw,main1,main2,end", true, true), ANSWERS);
            changing(say, "stops turned off while the AI plays (seed " + seed + ")", seed,
                    stops("upkeep,draw,main1,main2,end", "upkeep,draw,main1,main2,end", true, true),
                    GameCheck::partway, stops("main1", "", false, false), ANSWERS);
        }
        changing(say, "a stop turned off at the decision the game was left at", 7, usual,
                m -> type(m, "decision") && at(m, 1, "end"), stops("main1,blockers,main2", "blockers", true, false), 0);
    }

    /** when: the message to make the change at, from the sixth answer on; answers: how many are given in all (0: none after
     *  the change). */
    private static void changing(final PrintStream say, final String how, final int seed, final JsonObject from,
            final Predicate<JsonObject> when, final JsonObject to, final int answers) throws Exception {
        if (!how.contains(only)) {
            return;
        }
        final String[] mine = {"Zurgo Bellstriker", "20 Raging Goblin", "20 Lightning Bolt", "59 Mountain"};
        final String[] other = {"Zurgo Bellstriker", "40 Raging Goblin", "59 Mountain"};
        final JsonObject r = request("play_human", mine, other);
        r.addProperty("seed", seed);
        r.add("stops", from);
        r.getAsJsonArray("players").get(0).getAsJsonObject().addProperty("human", true);
        String game = started(r);
        final JsonArray kept = new JsonArray();
        int given = 0;
        boolean changed = to == null;
        JsonObject open;
        while (true) {
            final JsonObject m = next(HUNG_S);
            if (m == null || type(m, "ended") || type(m, "failed")) {
                check(say, "replayed after " + how + " (the game stopped first: " + brief(m) + ")", false);
                return;
            }
            if (!changed && given > 5 && when.test(m)) {
                changed = true;
                final JsonObject c = to.deepCopy();
                c.addProperty("kind", "stops");
                kept.add(c);
                final JsonObject s = to.deepCopy();
                s.addProperty("cmd", "stops");
                s.addProperty("game", game);
                send(s);
            }
            if (type(m, "decision")) {
                open = m.getAsJsonObject("decision");
                if (changed && given >= answers) {
                    break;
                }
                final JsonObject a = answer(game, m);
                a.addProperty("kind", string(open, "kind"));
                a.addProperty("checksum", string(open, "checksum"));
                List.of("cmd", "game", "decision").forEach(a::remove);
                kept.add(a);
                given++;
            }
        }
        end(game);
        r.addProperty("id", ++ids);
        r.add("replay", kept);
        game = started(r);
        JsonObject m;
        do {
            m = next(HUNG_S);
        } while (m != null && !type(m, "resumed") && !type(m, "failed"));
        final String got = m == null || !type(m, "resumed") ? brief(m) : m.get("at").getAsInt() + " of " + given + " answers";
        final boolean exact = type(m, "resumed") && m.get("exact").getAsBoolean() && m.get("at").getAsInt() == given;
        while (exact && m != null && !type(m, "decision")) {
            m = next(HUNG_S);
        }
        check(say, "replayed after " + how + " (" + got + ")",
                exact && string(m.getAsJsonObject("decision"), "checksum").equals(string(open, "checksum")));
        end(game);
    }

    /** The AI is playing, and past its upkeep and draw: steps the change is about are behind it, others ahead. */
    private static boolean partway(final JsonObject m) {
        return type(m, "update") && m.has("state") && m.getAsJsonObject("state").get("active").getAsInt() == 1
                && List.of("main1", "attackers", "damage", "main2").contains(string(m.getAsJsonObject("state"), "phase"));
    }

    private static JsonObject stops(final String mine, final String theirs, final boolean aiSpells, final boolean ownSpells) {
        final JsonObject s = new JsonObject();
        for (final String[] of : new String[][] {{"mine", mine}, {"theirs", theirs}}) {
            final JsonArray phases = new JsonArray();
            for (final String p : of[1].isEmpty() ? new String[0] : of[1].split(",")) {
                phases.add(p);
            }
            s.add(of[0], phases);
        }
        s.addProperty("ai_spells", aiSpells);
        s.addProperty("own_spells", ownSpells);
        return s;
    }

    /** Your priority with an empty stack, in this phase of this seat's turn. */
    private static boolean at(final JsonObject m, final int seat, final String phase) {
        final JsonObject s = m.getAsJsonObject("state");
        return kind(m, "priority") && s.get("active").getAsInt() == seat && phase.equals(string(s, "phase"))
                && !stack(m, 0) && !stack(m, 1);
    }

    /** Your priority with something of this seat's on the stack. */
    private static boolean stack(final JsonObject m, final int seat) {
        return kind(m, "priority") && m.getAsJsonObject("state").getAsJsonArray("cards").asList().stream()
                .map(JsonElement::getAsJsonObject)
                .anyMatch(c -> "stack".equals(string(c, "zone")) && c.get("owner").getAsInt() == seat);
    }

    // --- games that are slow to stop, or never do ----------------------------------------------------------------------
    /** Holds up a game's thread at its next event, as an AI thinking (or stuck) would: interrupts don't stop it. */
    private static final class Holding {
        private final long until;
        private volatile Thread held;

        Holding(final long seconds) {
            until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        }

        @Subscribe
        @AllowConcurrentEvents                       // (or the thread that ends the game waits here for its turn)
        public void on(final GameEvent e) {
            if (held == null) {
                held = Thread.currentThread();       // the game's; ending the game fires an event on another
            }
            while (held == Thread.currentThread() && System.nanoTime() < until) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException again) {
                    // (that's what it's for)
                }
            }
        }
    }

    private static String held(final long seconds, final int timeoutS) throws Exception {
        final JsonObject r = request("watch", FAST, FAST);
        r.addProperty("timeout_s", timeoutS);
        final String game = started(r);
        final Field human = Protocol.class.getDeclaredField("human");
        human.setAccessible(true);
        final Field of = HumanGame.class.getDeclaredField("game");
        of.setAccessible(true);
        final Holding h = new Holding(seconds);
        ((Game) of.get(human.get(protocol))).subscribeToEvents(h);
        while (h.held == null) {
            Thread.sleep(20);
        }
        return game;
    }

    private static JsonObject testGame() throws Exception {
        final JsonObject r = request("play", FAST, FAST);
        r.addProperty("timeout_s", 300);
        send(r);
        JsonObject m;
        do {
            m = next(320);
        } while (m != null && (!m.has("id") || m.get("id").getAsInt() != r.get("id").getAsInt()));
        return m;
    }

    private static void left(final PrintStream say) throws Exception {
        end(held(4, 900));
        final JsonObject m = testGame();
        check(say, "a Test game right after leaving a game that's still thinking is played (" + brief(m) + ")", type(m, "result"));
    }

    private static void stuck(final PrintStream say) throws Exception {
        end(held(3600, 900));
        final JsonObject m = testGame();
        serving.join(5_000);
        check(say, "a Test game after leaving a stuck one asks for a restart (" + brief(m) + ")",
                m != null && m.has("restart_required") && !serving.isAlive());
    }

    /** The process ends with 3 when it's right, after saying "restart_required". */
    private static void limit(final PrintStream say) throws Exception {
        held(3600, 10);
        final JsonObject m = next(HUNG_S);
        Thread.sleep(3_000);
        check(say, "a watched game stuck at its time limit ends the process (" + brief(m) + ")", false);
    }

    // --- a game over the protocol --------------------------------------------------------------------------------------
    private static JsonObject request(final String cmd, final String[]... seats) throws Exception {
        final JsonObject r = new JsonObject();
        r.addProperty("cmd", cmd);
        r.addProperty("id", ++ids);
        r.addProperty("seed", 7);
        r.addProperty("first", "Seat 0");
        final JsonArray players = new JsonArray();
        for (int i = 0; i < seats.length; i++) {
            final Path file = decks.resolve("seat" + i + ".dck");
            final List<String> lines = new ArrayList<>(List.of("[metadata]", "Name=Seat " + i, "[Commander]", "1 " + seats[i][0], "[Main]"));
            lines.addAll(List.of(seats[i]).subList(1, seats[i].length));
            Files.write(file, lines);
            final JsonObject p = new JsonObject();
            p.addProperty("name", "Seat " + i);
            p.addProperty("deck", file.toString());
            p.addProperty("profile", "Default");
            players.add(p);
        }
        r.add("players", players);
        return r;
    }

    private static String playHuman(final String[]... seats) throws Exception {
        final JsonObject r = request("play_human", seats);
        r.getAsJsonArray("players").get(0).getAsJsonObject().addProperty("human", true);
        return started(r);
    }

    private static String started(final JsonObject r) throws Exception {
        send(r);
        while (true) {
            final JsonObject m = next(120);
            if (m == null || type(m, "error")) {
                throw new IllegalStateException("The game didn't start: " + m);
            }
            if (type(m, "started")) {
                return m.get("game").getAsString();
            }
        }
    }

    private static void end(final String game) throws Exception {
        final JsonObject r = new JsonObject();
        r.addProperty("cmd", "end");
        r.addProperty("game", game);
        send(r);
    }

    private static void send(final JsonObject r) throws Exception {
        requests.write(r + "\n");
        requests.flush();
    }

    private static JsonObject next(final long seconds) throws InterruptedException {
        return MESSAGES.poll(seconds, TimeUnit.SECONDS);
    }

    /** A land, then whatever can be cast; no attack and no block; the first option of anything else. */
    private static JsonObject answer(final String game, final JsonObject m) throws Exception {
        final JsonObject d = m.getAsJsonObject("decision");
        final JsonObject a = new JsonObject();
        a.addProperty("cmd", "answer");
        a.addProperty("game", game);
        a.addProperty("decision", d.get("id").getAsInt());
        final JsonArray picks = new JsonArray();
        switch (d.get("kind").getAsString()) {
            case "mulligan" -> a.addProperty("keep", true);
            case "priority" -> {
                int play = -1;
                final JsonArray actions = d.getAsJsonArray("actions");
                for (int i = 0; i < actions.size(); i++) {
                    final JsonObject o = actions.get(i).getAsJsonObject();
                    final String kind = string(o, "kind");
                    if (!o.has("why") && (kind.equals("land") || kind.equals("spell") && play < 0
                            && string(o, "pay").equals("yes") && o.get("targets").getAsBoolean())) {
                        play = i;
                        if (kind.equals("land")) {
                            break;
                        }
                    }
                }
                if (play < 0 || m.getAsJsonObject("state").getAsJsonArray("cards").asList().stream()
                        .anyMatch(c -> "stack".equals(string(c.getAsJsonObject(), "zone")))) {
                    a.addProperty("pass", true);
                } else {
                    a.addProperty("play", play);
                }
            }
            case "pay_mana" -> a.addProperty(d.has("auto") && d.get("auto").getAsBoolean() ? "auto" : "cancel", true);
            case "attackers" -> {
                final JsonArray attacks = new JsonArray();
                if (filled(m, "must_attack")) {
                    d.getAsJsonObject("must_attack").keySet().forEach(c -> {
                        final JsonArray pair = new JsonArray();
                        pair.add(Integer.parseInt(c));
                        pair.add(0);
                        attacks.add(pair);
                    });
                }
                a.add("attacks", attacks);
            }
            case "blockers" -> a.add("blocks", new JsonArray());
            case "damage", "divide" -> a.addProperty("auto", true);
            case "number" -> a.add("number", d.get("min"));
            default -> {
                for (int i = 0; i < (d.has("min") ? d.get("min").getAsInt() : 1); i++) {
                    picks.add(i);
                }
                a.add("picks", picks);
            }
        }
        send(a);
        return a;
    }

    private static boolean type(final JsonObject m, final String type) {
        return m != null && type.equals(string(m, "type"));
    }

    private static boolean kind(final JsonObject m, final String kind) {
        return kind.equals(string(m.getAsJsonObject("decision"), "kind"));
    }

    private static boolean filled(final JsonObject m, final String field) {
        final JsonObject d = m.getAsJsonObject("decision");
        return d.has(field) && d.get(field).isJsonObject() && d.getAsJsonObject(field).size() > 0;
    }

    private static int turn(final JsonObject m) {
        return m.getAsJsonObject("state").get("turn").getAsInt();
    }

    private static String string(final JsonObject o, final String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static String brief(final JsonObject m) {
        final String s = String.valueOf(m);
        return s.length() > 220 ? s.substring(0, 220) + "..." : s;
    }

    private static void check(final PrintStream say, final String what, final boolean right) {
        say.println((right ? "ok: " : "WRONG: ") + what);
        wrong += right ? 0 : 1;
    }
}
