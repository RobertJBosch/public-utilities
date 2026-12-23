/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.google.common.collect.Multiset;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import forge.card.CardStateName;
import forge.card.CardTypeView;
import forge.ai.ComputerUtilMana;
import forge.card.MagicColor;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.card.CounterEnumType;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.keyword.Keyword;
import forge.game.mana.ManaPool;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetChoices;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.item.IPaperCard;

/**
 * The game as one player may see it, for VisionSort's play table (the "state" of the play
 * protocol: visionsort/battle/play.py in VisionSort documents every field).
 *
 * Unlike StateSnapshot (the checksum model, which sees everything), this hides what the viewer
 * may not see: the other players' hands (unless the practice option shows them), libraries (counts,
 * plus - 0.14.0 - the cards the viewer may see or play there: Courser of Kruphix's revealed top card,
 * Future Sight's) and face-down cards the rules don't let the viewer look at. Who may see which card a card is
 * is decided in one place, sees (and nameOf, its name for that viewer): anything else that names a card to a player
 * asks them, so a name can't be in one message and hidden in another. Cards are identified by Forge's card id,
 * which stays with a card as it moves between zones; seats are positions in the game's registered players.
 *
 * 0.16.0: a card on the battlefield or the stack that differs from its printed card says how - its current rules
 * text and the printed values it differs by (asItIsNow) - and the keywords say more (SHOWN_KEYWORDS, SHOWN_HIDDEN).
 * An unchanged card's object is as before but for its keywords' wording.
 *
 * 0.17.0: "day" - "day" / "night" once the game has day and night, null before (ExtraLog - DayNightLog in 0.17.0 -
 * writes the log's lines for its changes); "initiative" - the seat that has it, as "monarch"; each player's "blessing"
 * (the city's blessing) and "speed" (0-4).
 *
 * 0.18.0: what a permanent keeps (keeps) - "exiled_cards", "encoded", "haunted_by", "paired_with",
 * "merged_with", "chosen" - and why a card is in exile ("exile_status"). Facts only: whether a permanent's text refers
 * back to them, and so whether the table shows them, is VisionSort's to say.
 *
 * Everything here only reads the game (0.14.0's available mana included: Forge's AI asks the same of
 * every player as it plays; canMake sets each mana ability's activating player, as that estimate itself does), so
 * what a seat is shown never changes the game, its checksums or its replays.
 */
final class ViewState {
    private static final ZoneType[] ZONES = {ZoneType.Hand, ZoneType.Battlefield, ZoneType.Graveyard,
            ZoneType.Exile, ZoneType.Command};
    /** The mana colors the protocol names, and Forge's bytes for them (a pool, can_make, the payment's pool). */
    static final String[] COLORS = {"W", "U", "B", "R", "G", "C"};
    static final byte[] COLOR_BYTES = {MagicColor.WHITE, MagicColor.BLUE, MagicColor.BLACK,
            MagicColor.RED, MagicColor.GREEN, MagicColor.COLORLESS};
    /**
     * The keywords the table marks on a card (Forge has ~200; these change how you play against it), each by its
     * title ("Protection from creature", "Swampwalk", "Ward {2}"). 0.16.0: protection, landwalk, prowess and the evasion
     * and damage keywords joined the first sixteen (cards-as-they-are-now's pre-flight).
     */
    private static final Keyword[] SHOWN_KEYWORDS = {Keyword.FLYING, Keyword.REACH, Keyword.TRAMPLE,
            Keyword.VIGILANCE, Keyword.HASTE, Keyword.DEATHTOUCH, Keyword.LIFELINK, Keyword.FIRST_STRIKE,
            Keyword.DOUBLE_STRIKE, Keyword.MENACE, Keyword.HEXPROOF, Keyword.INDESTRUCTIBLE, Keyword.DEFENDER,
            Keyword.FLASH, Keyword.WARD, Keyword.SHROUD, Keyword.PROTECTION, Keyword.LANDWALK, Keyword.PROWESS,
            Keyword.INFECT, Keyword.WITHER, Keyword.INTIMIDATE, Keyword.FEAR, Keyword.SKULK, Keyword.SHADOW,
            Keyword.HORSEMANSHIP};
    /**
     * The lure family: Forge grants these as hidden keywords (Lure's "All creatures able to block CARDNAME do so."),
     * which aren't in a card's keyword list or its ability text - the names the table shows them by.
     */
    private static final String[][] SHOWN_HIDDEN = {
            {CombatRules.LURE_ALL, "Lure"},
            {CombatRules.LURE_IF_ABLE, "Must be blocked"},
            {CombatRules.LURE_ONE, "Must be blocked"},
            {CombatRules.LURE_TWO, "Must be blocked"}};
    /** The cards whose current text couldn't be read, by game: each is logged once, not on every state. */
    private static final java.util.Set<String> UNREADABLE = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** What a card is called to a player who may not see which card it is. */
    static final String FACE_DOWN = "a face-down card";

    private ViewState() {}

    /**
     * Whether the viewer may see which card this is: the one test behind the state's "hidden". showHands is the
     * practice option that shows the other players' hands (VisionSort's own flag, not a permission of Forge's).
     */
    static boolean sees(final Card c, final Player viewer, final boolean showHands) {
        final Zone in = c.getZone();              // (not isInZone: that's where it was last known to be)
        if (in != null && in.is(ZoneType.Hand) && c.getOwner().getId() != viewer.getId() && !showHands
                && !shownInHand(c, viewer)) {
            return false;
        }
        if (in != null && in.is(ZoneType.Library) && !c.getView().canBeShownTo(viewer.getView()) && !mayPlayThere(c, viewer)) {
            return false;
        }
        return seesFace(c, viewer);
    }

    /**
     * Whether something shows the viewer this card in another player's hand (Telepathy, Revelation, a hand looked at
     * while an effect asks about it): Forge's own rule, as for libraries. Only while Forge's view has the card in the
     * hand too: it can lag (seesFace), and where a card was a moment ago anyone may have seen it.
     */
    private static boolean shownInHand(final Card c, final Player viewer) {
        return c.getView().getZone() == ZoneType.Hand && c.getView().canBeShownTo(viewer.getView());
    }

    /**
     * Whether something lets the player play this card from where it is: a may-play permission that grants the zone
     * (Bolas's Citadel's top card, Ragavan's exiled card). Not one that only changes the cost: Demon of Fate's Design
     * puts its life-for-mana option on every enchantment you own in your hand, graveyard, exile, library and command
     * zone, marked as granting no zone (MayPlayDontGrantZonePermissions), and Forge's own check
     * (SpellAbilityRestriction) lets such an option count only in your own hand. Report #20 (0.17.0): with the Demon
     * out, the state showed ~30 enchantments of an 85-card library, none of them castable.
     */
    static boolean mayPlayThere(final Card c, final Player p) {
        return c.mayPlay(p).stream().anyMatch(forge.game.card.CardPlayOption::grantsZonePermissions);
    }

    /**
     * Forge's own rule for a face-down card, whoever owns it: a player something lets look at it (Gonti's caster,
     * Bane Alley Broker's controller, whoever foretold it), or its controller on the battlefield and the stack (a
     * morph). Not its owner in exile: Necropotence's card is one you may not look at (CR 406.3), and up to 0.17.0 the
     * state named it, and hid the opponent's card you exiled with Gonti.
     *
     * Forge's view can lag the card while state-based actions are checked (its tracker holds changes back); while the
     * two disagree the card is hidden - never a name too many.
     */
    static boolean seesFace(final Card c, final Player viewer) {
        return !c.isFaceDown() || c.getView().isFaceDown() && c.getView().canFaceDownBeShownTo(viewer.getView());
    }

    /**
     * A card's name for the viewer, when only its being face down could hide it (the caller knows it's in no hidden
     * zone, or that Forge shows it): a face-down card's own name if they may look at it, else FACE_DOWN. Card.getName
     * is blank for a face-down card.
     */
    static String nameOf(final Card c, final Player viewer) {
        return !c.isFaceDown() ? c.getName()
                : seesFace(c, viewer) ? c.getState(CardStateName.Original).getName() : FACE_DOWN;
    }

    static JsonObject of(final Game game, final Player viewer, final boolean showHands, final int step) {
        final List<Player> seats = game.getRegisteredPlayers();
        final JsonObject s = new JsonObject();
        s.addProperty("step", step);
        s.addProperty("turn", game.getPhaseHandler().getTurn());
        s.addProperty("phase", phase(game.getPhaseHandler().getPhase()));
        s.add("active", seat(seats, game.getPhaseHandler().getPlayerTurn()));
        s.add("priority", seat(seats, game.getPhaseHandler().getPriorityPlayer()));
        s.add("monarch", seat(seats, game.getMonarch()));
        s.add("initiative", seat(seats, game.getHasInitiative()));   // 0.17.0: who has it, as the monarch is said
        // 0.17.0: day / night, null until the game has it. Through isDay() / isNight(): Forge's own Boolean is true
        // at night, and StateSnapshot's label for it is the other way round (kept for its checksums)
        s.addProperty("day", game.isDay() ? "day" : game.isNight() ? "night" : null);

        final JsonArray players = new JsonArray();
        final JsonArray cards = new JsonArray();
        final JsonObject zones = new JsonObject();
        for (final Player p : seats) {
            players.add(player(seats, p, viewer));
            final JsonObject own = new JsonObject();
            for (final ZoneType z : ZONES) {
                final JsonArray ids = new JsonArray();
                for (final Card c : p.getCardsIn(z)) {
                    ids.add(c.getId());
                    cards.add(card(seats, c, zone(z), viewer, showHands));
                }
                own.add(zone(z), ids);
            }
            own.add("library", library(seats, p, viewer, showHands, cards));
            zones.add(String.valueOf(seats.indexOf(p)), own);
        }
        final JsonArray stack = new JsonArray();
        for (final SpellAbilityStackInstance si : game.getStack()) {       // top first
            final JsonObject item = new JsonObject();
            item.addProperty("id", si.getId());
            final Card source = si.getSourceCard();
            item.add("card", source == null ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(source.getId()));
            item.add("controller", seat(seats, si.getActivatingPlayer()));
            item.addProperty("text", si.getStackDescription());
            item.add("targets", targets(seats, si.getSpellAbility()));
            stack.add(item);
            if (source != null && source.isInZone(ZoneType.Stack)) {
                cards.add(card(seats, source, "stack", viewer, showHands));
            }
        }
        mustAttack(game, viewer, cards);
        s.add("players", players);
        s.add("cards", cards);
        s.add("zones", zones);
        s.add("stack", stack);
        s.add("combat", combat(seats, game.getCombat()));
        return s;
    }

    static int seatOf(final List<Player> seats, final Player p) {
        for (int i = 0; i < seats.size(); i++) {
            if (seats.get(i).getId() == p.getId()) {
                return i;
            }
        }
        return -1;
    }

    private static com.google.gson.JsonElement seat(final List<Player> seats, final Player p) {
        return p == null ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(seatOf(seats, p));
    }

    static JsonObject ref(final List<Player> seats, final Object entity) {
        final JsonObject r = new JsonObject();
        if (entity instanceof Player p) {
            r.addProperty("player", seatOf(seats, p));
        } else if (entity instanceof Card c) {
            r.addProperty("card", c.getId());
        }
        return r;
    }

    private static JsonObject player(final List<Player> seats, final Player p, final Player viewer) {
        final JsonObject o = new JsonObject();
        o.addProperty("seat", seatOf(seats, p));
        o.addProperty("name", p.getName());
        o.addProperty("human", p.getId() == viewer.getId());
        o.addProperty("life", p.getLife());
        o.addProperty("poison", p.getPoisonCounters());
        o.addProperty("library", p.getCardsIn(ZoneType.Library).size());
        o.addProperty("hand", p.getCardsIn(ZoneType.Hand).size());
        final ManaPool pool = p.getManaPool();
        final JsonObject mana = new JsonObject();
        for (int i = 0; i < COLORS.length; i++) {
            final int n = pool.getAmountOfColor(COLOR_BYTES[i]);
            if (n > 0) {
                mana.addProperty(COLORS[i], n);
            }
        }
        o.add("mana", mana);
        final JsonObject cmd = new JsonObject();
        for (final Map.Entry<Card, Integer> e : p.getCommanderDamage()) {
            if (e.getValue() > 0) {
                cmd.addProperty(String.valueOf(e.getKey().getId()), e.getValue());
            }
        }
        o.add("commander_damage", cmd);
        o.addProperty("lost", p.hasLost());
        o.addProperty("lands_played", p.getLandsPlayedThisTurn());
        final JsonObject counters = new JsonObject();       // poison has its own field
        p.getCounters().entrySet().stream()
                .filter(x -> x.getCount() > 0 && !x.getElement().is(CounterEnumType.POISON))
                .sorted(java.util.Comparator.comparing(x -> x.getElement().getName()))
                .forEach(x -> counters.addProperty(x.getElement().getName(), x.getCount()));
        o.add("counters", counters);
        o.add("can_make", canMake(p));
        // 0.17.0: the city's blessing (once had, never lost) and speed (0 = none yet, then 1-4), for the seat panels
        o.addProperty("blessing", p.hasBlessing());
        o.addProperty("speed", p.getSpeed());
        return o;
    }

    /**
     * The library cards the viewer may see, top first, each added to cards with its "from_top" (0: the top): a
     * card Forge lets the viewer look at (Courser of Kruphix, Future Sight and their kind reveal the top card to
     * every player; Bolas's Citadel and Vizier of the Menagerie let you look at yours) or play from there. The whole
     * library is walked: both checks are lookups in the card's own permissions, so even a 99-card library costs
     * next to nothing, and no effect that allows a card deeper down is missed.
     */
    private static JsonArray library(final List<Player> seats, final Player p, final Player viewer,
            final boolean showHands, final JsonArray cards) {
        final JsonArray ids = new JsonArray();
        int fromTop = 0;
        for (final Card c : p.getCardsIn(ZoneType.Library)) {             // the top is first, as Forge draws
            if (sees(c, viewer, showHands)) {
                ids.add(c.getId());
                final JsonObject o = card(seats, c, "library", viewer, showHands);
                o.addProperty("from_top", fromTop);
                cards.add(o);
            }
            fromTop++;
        }
        return ids;
    }

    /**
     * The most mana a player could make now, beside their floating mana: {"total": n, "colors": "GU"}. The total
     * is Forge's own estimate, the one its AI plays by (ComputerUtilMana.getAvailableManaEstimate: each source's
     * best ability that can be activated now, so a tapped land or a summoning-sick creature doesn't count, net of
     * what an ability costs), less the floating mana it also counts. The colors are what those abilities can make,
     * in WUBRGC order ("any color" is all five): the most, not a plan - one source may make one color or another.
     */
    static JsonObject canMake(final Player p) {
        final int total = ComputerUtilMana.getAvailableManaEstimate(p, true) - p.getManaPool().totalMana();
        final boolean[] makes = new boolean[COLORS.length];
        for (final ZoneType z : new ZoneType[] {ZoneType.Battlefield, ZoneType.Command}) {
            for (final Card c : p.getCardsIn(z)) {
                for (final SpellAbility ma : c.getManaAbilities()) {
                    ma.setActivatingPlayer(p);                    // as the estimate does: whose ability it is now
                    if (!ma.canPlay()) {
                        continue;
                    }
                    for (int i = 0; i < COLORS.length; i++) {
                        makes[i] |= ma.canProduce(COLORS[i]);
                    }
                }
            }
        }
        final StringBuilder colors = new StringBuilder();
        for (int i = 0; i < COLORS.length; i++) {
            if (makes[i] && total > 0) {
                colors.append(COLORS[i]);
            }
        }
        final JsonObject o = new JsonObject();
        o.addProperty("total", Math.max(0, total));
        o.addProperty("colors", colors.toString());
        return o;
    }

    static JsonObject card(final List<Player> seats, final Card c, final String zone, final Player viewer,
            final boolean showHands) {
        final JsonObject o = new JsonObject();
        o.addProperty("id", c.getId());
        o.addProperty("owner", seatOf(seats, c.getOwner()));
        o.addProperty("zone", zone);
        if (!sees(c, viewer, showHands)) {
            o.addProperty("hidden", true);
            if (c.isFaceDown()) {
                o.addProperty("face_down", true);
                o.addProperty("tapped", c.isTapped());
                o.add("controller", seat(seats, c.getController()));
            }
            keeps(seats, c, zone, viewer, o);
            if (zone.equals("exile") && !c.getCounters().isEmpty()) {
                o.add("counters", counters(c));             // anyone may count them, whatever the card is
            }
            return o;
        }
        o.addProperty("name", nameOf(c, viewer));
        final IPaperCard paper = c.getPaperCard();
        o.addProperty("set", paper == null || paper.getEdition() == null ? "" : paper.getEdition());
        o.addProperty("number", paper == null || paper.getCollectorNumber() == null ? "" : paper.getCollectorNumber());
        o.add("controller", seat(seats, c.getController()));
        o.addProperty("tapped", c.isTapped());
        // a face-down card you may look at in exile is shown as the card it is: Forge's face-down state is the 2/2
        // creature it would be on the battlefield (a Swamp under your Mosswort Bridge would read "Creature")
        final forge.game.card.CardState face = c.isFaceDown() && !zone.equals("battlefield") && !zone.equals("stack")
                ? c.getState(CardStateName.Original) : c.getCurrentState();
        final boolean itself = face == c.getCurrentState();
        final forge.card.mana.ManaCost cost = itself ? c.getManaCost() : face.getManaCost();
        final String text = itself ? c.getOracleText() : face.getOracleText();
        o.add("types", types(itself ? c.getType() : face.getType()));
        o.addProperty("cost", cost == null || cost.isNoCost() ? "" : cost.toString());
        o.addProperty("text", text == null ? "" : text);
        if (itself ? c.isCreature() : face.getType().isCreature()) {
            o.addProperty("power", itself ? c.getNetPower() : face.getBasePower());
            o.addProperty("toughness", itself ? c.getNetToughness() : face.getBaseToughness());
            o.addProperty("sick", c.isSick());
        }
        o.addProperty("damage", c.getDamage());
        o.addProperty("token", c.isToken());
        o.addProperty("face_down", c.isFaceDown());
        o.addProperty("commander", c.isCommander());
        o.add("counters", counters(c));
        final GameEntity attached = c.getEntityAttachedTo();
        if (attached instanceof Card a) {
            o.addProperty("attached_to", a.getId());
        } else {
            o.add("attached_to", JsonNull.INSTANCE);
        }
        final JsonArray keywords = keywords(c);
        o.add("keywords", keywords);
        // combat-requirements: who goaded it (any player's creature, the table marks it), and a chosen direction
        // (Pramikon, Sky Rampart; Mystic Barrier) - only when there is one, as older states didn't say
        if (c.isGoaded()) {
            final JsonArray by = new JsonArray();
            c.getGoaded().forEach(p -> by.add(seatOf(seats, p)));
            o.add("goaded_by", by);
        }
        final String direction = CombatRules.direction(c);
        if (direction != null) {
            o.addProperty("direction", direction);
        }
        if (!c.isFaceDown() && (zone.equals("battlefield") || zone.equals("stack"))) {
            asItIsNow(c, o, keywords);
        }
        keeps(seats, c, zone, viewer, o);
        return o;
    }

    private static JsonObject counters(final Card c) {
        final JsonObject counters = new JsonObject();
        final Multiset<CounterType> all = c.getCounters();
        all.entrySet().stream().sorted(java.util.Comparator.comparing(x -> x.getElement().getName()))
                .forEach(x -> counters.addProperty(x.getElement().getName(), x.getCount()));
        return counters;
    }

    /**
     * What a permanent keeps, each field only when there's something in it:
     *
     *   exiled_cards  ids of the cards it exiled that are still in exile (face-up permanents). From Forge's
     *                 getExiledCards, which nearly every effect and cost that exiles a card fills - Bojuka Bog's
     *                 too. Not getImprintedCards: scripts use that as scratch space (Eureka, Warp World), and five
     *                 Imprint cards never fill it (Summoner's Egg).
     *   encoded, haunted_by   ids, in exile; paired_with   one id
     *   merged_with   the names of the other cards it's mutated with, top first: they're in no zone the state has
     *   chosen        {"type": [..], "colors": [..], "name": [..], "player": seat, "number": "3", "cards": [ids],
     *                 "even_odd": "odd", "mode": "Khans"} (face-up permanents)
     *
     * and "exile_status" on a card in exile: "foretold", "plotted" or "adventure". Only ids of other cards are sent, so
     * a card the viewer may not see is still only an id, whose own object says "hidden".
     *
     * Choices come from the card's view, never the card: Forge leaves a secret one (Emissary of Grudges) out of the
     * view until it's revealed. It doesn't for chosen cards, so those of a card that chooses in secret (Speedbrood
     * Stalker, while its opponent picks what to sacrifice) aren't sent at all.
     */
    private static void keeps(final List<Player> seats, final Card c, final String zone, final Player viewer,
            final JsonObject o) {
        if (zone.equals("exile")) {
            final String status = c.isForetold() ? "foretold" : c.isPlotted() ? "plotted" : c.isOnAdventure() ? "adventure" : null;
            if (status != null) {
                o.addProperty("exile_status", status);
            }
            return;
        }
        if (!zone.equals("battlefield")) {
            return;
        }
        addIds(o, "encoded", inExile(c.getEncodedCards()));
        addIds(o, "haunted_by", inExile(c.getHauntedBy()));
        if (c.getPairedWith() != null) {
            o.addProperty("paired_with", c.getPairedWith().getId());
        }
        if (c.hasMergedCard()) {
            final JsonArray names = new JsonArray();
            for (final Card m : c.getMergedCards().subList(1, c.getMergedCards().size())) {     // the first is the top one
                final forge.game.card.CardState own = m.getOriginalState(m.getCurrentStateName());
                names.add(own == null || own.getName() == null || own.getName().isBlank() ? FACE_DOWN : own.getName());
            }
            if (!names.isEmpty()) {
                o.add("merged_with", names);
            }
        }
        if (c.isFaceDown()) {
            return;
        }
        addIds(o, "exiled_cards", inExile(c.getExiledCards()));
        final JsonObject chosen = chosen(seats, c);
        if (chosen.size() > 0) {
            o.add("chosen", chosen);
        }
    }

    private static JsonObject chosen(final List<Player> seats, final Card c) {
        final CardView v = c.getView();
        final JsonObject o = new JsonObject();
        addWords(o, "type", java.util.Arrays.asList(v.getChosenType(), v.getChosenType2()));    // (2: Illusionary Terrain)
        addWords(o, "colors", v.getChosenColors());
        addWords(o, "name", v.getNamedCard());
        if (v.getChosenPlayer() != null) {
            for (final Player p : seats) {
                if (p.getId() == v.getChosenPlayer().getId()) {
                    o.addProperty("player", seatOf(seats, p));
                }
            }
        }
        if (v.getChosenNumber() != null && !v.getChosenNumber().isBlank()) {
            o.addProperty("number", v.getChosenNumber());
        }
        if (c.getOracleText() == null || !c.getOracleText().toLowerCase(Locale.ROOT).contains("secretly choose")) {
            addIds(o, "cards", asTheyWere(c.getChosenCards()));
        }
        if (v.getChosenEvenOdd() != null) {
            o.addProperty("even_odd", v.getChosenEvenOdd().name().toLowerCase(Locale.ROOT));
        }
        if (v.getChosenMode() != null && !v.getChosenMode().isBlank()) {
            o.addProperty("mode", v.getChosenMode());
        }
        return o;
    }

    /** The cards that haven't changed zones since they were noted: one that left and came back is a new object. */
    private static List<Card> asTheyWere(final Iterable<Card> cards) {
        final List<Card> out = new java.util.ArrayList<>();
        for (final Card c : cards) {
            final Card now = c.getGame().getCardState(c, null);
            if (now != null && now.equalsWithGameTimestamp(c)) {
                out.add(now);
            }
        }
        return out;
    }

    private static List<Card> inExile(final Iterable<Card> cards) {
        final List<Card> out = asTheyWere(cards);
        out.removeIf(c -> c.getZone() == null || !c.getZone().is(ZoneType.Exile));
        return out;
    }

    private static void addIds(final JsonObject o, final String field, final List<Card> cards) {
        if (!cards.isEmpty()) {
            final JsonArray ids = new JsonArray();
            cards.forEach(c -> ids.add(c.getId()));
            o.add(field, ids);
        }
    }

    private static void addWords(final JsonObject o, final String field, final List<String> words) {
        final JsonArray a = new JsonArray();
        if (words != null) {
            words.stream().filter(w -> w != null && !w.isBlank()).forEach(a::add);
        }
        if (!a.isEmpty()) {
            o.add(field, a);
        }
    }

    /**
     * 0.16.0: how the card differs from its printed card (cards-as-they-are-now), added only when it does, so an
     * unchanged card's object is as before.
     *
     *   printed   {"name", "types", "power", "toughness", "keywords"}: the printed values that differ from the current
     *             ones (name, types, power, toughness, keywords beside them), only those. The baseline is Forge's
     *             current state's own values, before effects - for a copy that's the copied card (Clone's current state
     *             is the Serra Angel it copies), so a copy differs by its name alone ("Clone") and then by what effects
     *             do to it. Power and toughness only when the printed card is a creature with numbers (not
     *             Tarmogoyf's * / 1+*). Counters count: they change the numbers on the card.
     *   text_now  the card's current rules text as Forge's own card panel words it (Card.getAbilityText, plus its hidden
     *             keywords such as a Lure's, which Forge shows under "Non ability features"), one ability a line;
     *             "" for none. Only when its abilities changed: a trait change (Humility, Kenrith's Transformation,
     *             Ovinize), keywords other than its own (Levitation, Gravity Sphere), or a hidden keyword.
     *
     * Reading only: nothing here changes the game, its checksums or its replays. A card whose text can't be read
     * (an exception in Forge's text code) logs one line to stderr (bridge.log) per game and card, and sends no text_now.
     */
    private static void asItIsNow(final Card c, final JsonObject o, final JsonArray keywords) {
        final forge.game.card.CardState base = c.getCurrentState();
        final CardStateName stateName = c.getCurrentStateName();
        final forge.game.card.CardState own = stateName == null ? null : c.getOriginalState(stateName);
        final JsonObject printed = new JsonObject();
        if (own != null && own.getName() != null && !own.getName().equals(c.getName())) {
            printed.addProperty("name", own.getName());
        }
        final JsonArray baseTypes = types(base.getType());
        if (!sameSet(baseTypes, types(c.getType()))) {
            printed.add("types", baseTypes);
        }
        if (c.isCreature() && base.getType().isCreature()) {
            if (printedNumber(base.getBasePowerString()) && base.getBasePower() != c.getNetPower()) {
                printed.addProperty("power", base.getBasePower());
            }
            if (printedNumber(base.getBaseToughnessString()) && base.getBaseToughness() != c.getNetToughness()) {
                printed.addProperty("toughness", base.getBaseToughness());
            }
        }
        final JsonArray baseKeywords = shownKeywords(base.getIntrinsicKeywords(), java.util.Collections.emptyList());
        if (!baseKeywords.equals(keywords)) {
            printed.add("keywords", baseKeywords);
        }
        if (abilitiesChanged(c, base)) {
            try {
                o.addProperty("text_now", textNow(c));
            } catch (final RuntimeException e) {
                if (UNREADABLE.add(c.getGame().getId() + ":" + c.getId())) {
                    System.err.println("VisionSort view: no current text for " + c.getName() + " (card " + c.getId()
                            + ") in game " + c.getGame().getId() + ", turn " + c.getGame().getPhaseHandler().getTurn()
                            + ": " + e);
                }
            }
        }
        if (printed.size() > 0) {
            o.add("printed", printed);
        }
    }

    /** A printed power or toughness that's a number: null (Forge's "same as the int") or digits, not "*" or "1+*". */
    private static boolean printedNumber(final String s) {
        return s == null || s.matches("-?\\d+");
    }

    private static boolean sameSet(final JsonArray a, final JsonArray b) {
        return a.size() == b.size() && a.asList().containsAll(b.asList()) && b.asList().containsAll(a.asList());
    }

    private static boolean abilitiesChanged(final Card c, final forge.game.card.CardState base) {
        if (!c.getChangedCardTraits().isEmpty() || c.getHiddenExtrinsicKeywords().iterator().hasNext()) {
            return true;
        }
        final List<String> now = new java.util.ArrayList<>();
        c.getUnhiddenKeywords().forEach(k -> now.add(k.getOriginal()));
        final List<String> printed = new java.util.ArrayList<>();
        base.getIntrinsicKeywords().forEach(k -> printed.add(k.getOriginal()));
        return !now.equals(printed);
    }

    /** Forge's ability text for the card now, and its hidden keywords: tags gone, one ability a line, no blank lines. */
    static String textNow(final Card c) {
        final StringBuilder all = new StringBuilder(c.getAbilityText());
        for (final String hidden : c.getHiddenExtrinsicKeywords()) {
            all.append("\n").append(hidden.replace("CARDNAME", c.getName()));
        }
        final StringBuilder out = new StringBuilder();
        for (final String line : all.toString().replaceAll("<[^>]*>", "").split("\\r?\\n")) {
            final String t = line.trim();
            if (!t.isEmpty()) {
                out.append(out.length() > 0 ? "\n" : "").append(t);
            }
        }
        return out.toString();
    }

    /** The shown keywords by title, in SHOWN_KEYWORDS' order, then the lure family's: each once. */
    /** The keywords a permanent is shown with (Changes compares them). */
    static JsonArray keywords(final Card c) {
        return shownKeywords(c.getUnhiddenKeywords(), c.getHiddenExtrinsicKeywords());
    }

    private static JsonArray shownKeywords(final Iterable<forge.game.keyword.KeywordInterface> all,
            final Iterable<String> hidden) {
        final java.util.LinkedHashSet<String> titles = new java.util.LinkedHashSet<>();
        for (final Keyword k : SHOWN_KEYWORDS) {
            for (final forge.game.keyword.KeywordInterface ki : all) {
                if (ki.getKeyword() == k) {
                    titles.add(ki.getTitle());
                }
            }
        }
        for (final String h : hidden) {
            for (final String[] lure : SHOWN_HIDDEN) {
                if (lure[0].equals(h)) {
                    titles.add(lure[1]);
                }
            }
        }
        final JsonArray a = new JsonArray();
        titles.forEach(a::add);
        return a;
    }

    /**
     * combat-requirements (design Decision 6's End turn): on the viewer's own turn, before attackers are declared,
     * "must_attack" on each of their creatures that must attack - the same answer the attackers decision's
     * must_attack will give, from the state now (a fresh combat for its requirements, as Forge's own
     * couldAttackButNotAttacking makes one). Only reads the game.
     */
    private static void mustAttack(final Game game, final Player viewer, final JsonArray cards) {
        final PhaseType phase = game.getPhaseHandler().getPhase();
        if (game.isGameOver() || viewer.hasLost() || game.getPhaseHandler().getPlayerTurn() != viewer || phase == null
                || !phase.isBefore(PhaseType.COMBAT_DECLARE_ATTACKERS)) {
            return;
        }
        final Combat combat = game.getCombat() != null && game.getCombat().getAttackingPlayer() == viewer
                ? game.getCombat() : new Combat(viewer);
        for (final Card c : viewer.getCreaturesInPlay()) {
            final String why = CombatRules.mustAttack(c, combat);
            if (why == null) {
                continue;
            }
            for (final com.google.gson.JsonElement e : cards) {
                final JsonObject o = e.getAsJsonObject();
                if (o.has("id") && o.get("id").getAsInt() == c.getId() && "battlefield".equals(o.get("zone").getAsString())) {
                    o.addProperty("must_attack", why);
                }
            }
        }
    }

    private static JsonArray types(final CardTypeView type) {
        final JsonArray a = new JsonArray();
        type.getSupertypes().forEach(t -> a.add(t.toString()));
        type.getCoreTypes().forEach(t -> a.add(t.toString()));
        type.getSubtypes().forEach(a::add);
        return a;
    }

    private static JsonArray targets(final List<Player> seats, final SpellAbility sa) {
        final JsonArray a = new JsonArray();
        for (SpellAbility part = sa; part != null; part = part.getSubAbility()) {
            final TargetChoices t = part.getTargets();
            if (t == null) {
                continue;
            }
            t.getTargetCards().forEach(c -> a.add(ref(seats, c)));
            t.getTargetPlayers().forEach(p -> a.add(ref(seats, p)));
        }
        return a;
    }

    private static JsonArray combat(final List<Player> seats, final Combat combat) {
        final JsonArray a = new JsonArray();
        if (combat == null) {
            return a;
        }
        for (final Card attacker : combat.getAttackers()) {
            final JsonObject at = new JsonObject();
            at.addProperty("attacker", attacker.getId());
            at.add("defender", ref(seats, combat.getDefenderByAttacker(attacker)));
            final JsonArray blockers = new JsonArray();
            combat.getBlockers(attacker).forEach(b -> blockers.add(b.getId()));
            at.add("blockers", blockers);
            // combatfix (design Decision 15, sweep #3): blocked stays blocked when its blockers leave (removed, died
            // in first-strike damage) - it deals no damage, or with trample all of it to the defender (702.19d).
            // Sent only when true; not part of the checksum (StateSnapshot).
            if (combat.isBlocked(attacker)) {
                at.addProperty("blocked", true);
            }
            a.add(at);
        }
        return a;
    }

    static String zone(final ZoneType z) {
        return z.name().toLowerCase(Locale.ROOT);
    }

    /** Forge's phases with the protocol's names (play.PHASES). */
    static String phase(final PhaseType p) {
        if (p == null) {
            return "untap";
        }
        return switch (p) {
            case UNTAP -> "untap";
            case UPKEEP -> "upkeep";
            case DRAW -> "draw";
            case MAIN1 -> "main1";
            case COMBAT_BEGIN -> "combat_begin";
            case COMBAT_DECLARE_ATTACKERS -> "attackers";
            case COMBAT_DECLARE_BLOCKERS -> "blockers";
            case COMBAT_FIRST_STRIKE_DAMAGE -> "first_strike_damage";
            case COMBAT_DAMAGE -> "damage";
            case COMBAT_END -> "combat_end";
            case MAIN2 -> "main2";
            case END_OF_TURN -> "end";
            case CLEANUP -> "cleanup";
            default -> p.name().toLowerCase(Locale.ROOT);
        };
    }

    /** The protocol's phase name back to Forge's (for stops). */
    static PhaseType phaseType(final String name) {
        for (final PhaseType p : PhaseType.values()) {
            if (phase(p).equals(name)) {
                return p;
            }
        }
        return null;
    }
}
