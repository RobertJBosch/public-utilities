/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import forge.game.Direction;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.combat.AttackRequirement;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.cost.Cost;
import forge.game.keyword.Keyword;
import forge.game.player.Player;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityCantAttackBlock;
import forge.game.staticability.StaticAbilityMode;
import forge.game.staticability.StaticAbilityMustBlock;
import org.apache.commons.lang3.tuple.Pair;

/**
 * Combat's requirements and restrictions as the table shows them (bridge, combat-requirements): what a creature must
 * do, where it may not attack and why, what attacking costs, how many attackers a creature may block, and which
 * attackers must be blocked - each from Forge's own rules objects, worded here in the words the table shows, so the
 * app holds no rules of its own (design Decision 2).
 *
 * Everything here only reads the game: no timestamp, no event, no change to the combat - a decision carries these
 * fields and the game's checksum must be the one it would be without them (saves replay checksum for checksum).
 *
 * What Forge 2.0.16 answers (the pre-flight, design.md "Forge 2.0.16 facts"): goad's "a player other than the goader"
 * is already inside CombatUtil.canAttack(creature, defender); a creature's requirements per defender are its
 * AttackRequirement in the combat's AttackConstraints; attack costs are CombatUtil.getAttackCost, an X in them paid
 * as 0; lures are the attacker's keywords CombatUtil.mustBlockAnAttacker reads; Left is the next player in Forge's
 * player order.
 */
final class CombatRules {
    private CombatRules() {}

    // --- attacks -----------------------------------------------------------------------------------------------

    /**
     * Why `c` must attack this combat, or null: it has a requirement (goad, "attacks each combat if able", a card
     * that names a defender) and a defender it may attack where that requirement counts and attacking costs nothing
     * (rule 508.1d: a requirement that would mean paying a cost doesn't apply). The combat gives the requirements
     * (the real one in the declare-attackers step; before it, a fresh one for the same player).
     */
    static String mustAttack(final Card c, final Combat combat) {
        final List<Reason> why = mustAttackFor(c, combat, c.getController());
        return why.isEmpty() ? null : joined(why);
    }

    /** The same, reason by reason in the words `viewer` may read (CombatReasons): none when it needn't attack. */
    static List<Reason> mustAttackFor(final Card c, final Combat combat, final Player viewer) {
        if (!CombatUtil.canAttack(c)) {
            return List.of();
        }
        final AttackRequirement req = combat.getAttackConstraints().getRequirements().get(c);
        if (req == null || !req.hasRequirement()) {
            return List.of();
        }
        final Map<GameEntity, Integer> counts = counts(req);
        final Game game = c.getGame();
        boolean must = false;
        for (final GameEntity d : combat.getDefenders()) {
            if (counts.getOrDefault(d, 0) > 0 && CombatUtil.canAttack(c, d) && CombatUtil.getAttackCost(game, c, d) == null) {
                must = true;
                break;
            }
        }
        return must ? requirements(c, viewer) : List.of();
    }

    /** One reason a creature must attack or block: CombatReasons' code, the card it's from (null: none kept) and the words. */
    record Reason(String code, Card host, String words) {}

    private static String joined(final List<Reason> why) {
        final StringJoiner all = new StringJoiner("; ");
        why.forEach(r -> all.add(r.words()));
        return all.toString();
    }

    /** What a card behind a reason is called: an effect's by the card that made it, and none its viewer can't see. */
    private static String named(final Card host, final Player viewer) {
        return ViewState.nameOf(PlayReasons.source(host), viewer);
    }

    /** The defenders' requirement counts for one creature (AttackRequirement.getSortedRequirements). */
    private static Map<GameEntity, Integer> counts(final AttackRequirement req) {
        final Map<GameEntity, Integer> out = new LinkedHashMap<>();
        for (final Pair<GameEntity, Integer> p : req.getSortedRequirements()) {
            out.put(p.getLeft(), p.getRight());
        }
        return out;
    }

    /** What makes `c` attack, in words: "goaded by Caesar", "it attacks each combat if able", "<card>: attack <who>". */
    static String requirementWhy(final Card c) {
        return joined(requirements(c, c.getController()));
    }

    private static List<Reason> requirements(final Card c, final Player viewer) {
        final List<Reason> why = new ArrayList<>();
        if (c.isGoaded()) {
            why.add(new Reason("goad", null, "goaded by " + names(c.getGoaded())));
        }
        Statics.each(c.getGame(), (host, st) -> {
            if (!st.checkConditions(StaticAbilityMode.MustAttack) || !st.matchesValidParam("ValidCreature", c)) {
                return;
            }
            if (st.hasParam("MustAttack")) {
                final StringJoiner who = new StringJoiner(" or ");
                forge.game.ability.AbilityUtils.getDefinedEntities(host, st.getParam("MustAttack"), st)
                        .stream().filter(e -> !c.getController().equals(e)).forEach(e -> who.add(e.getName()));
                if (who.length() > 0) {                  // (an AI's Kardur, of two players: only its own controller)
                    why.add(new Reason("must", host, named(host, viewer) + ": attack " + who));
                }
            } else {
                why.add(new Reason("must", host, host.equals(c) ? "it attacks each combat if able"
                        : named(host, viewer) + ": attacks each combat if able"));
            }
        });
        if (why.isEmpty()) {
            why.add(new Reason("must", null, "the rules require it"));
        }
        return why;
    }

    /**
     * Why `c` (able to attack something) may not attack `d`, or null if it may: Forge's canAttack(c, d) - goad, a
     * card's restriction, a chosen direction - and then, among the defenders it may attack for free, one that obeys
     * fewer of its requirements than another (design Decision 3: per creature).
     */
    static String cantAttack(final Card c, final GameEntity d, final Combat combat) {
        if (!CombatUtil.canAttack(c, d)) {
            return restriction(c, d);
        }
        final AttackRequirement req = combat.getAttackConstraints().getRequirements().get(c);
        if (req == null || !req.hasRequirement() || CombatUtil.getAttackCost(c.getGame(), c, d) != null) {
            return null;
        }
        final Map<GameEntity, Integer> counts = counts(req);
        int best = 0;
        final List<GameEntity> top = new ArrayList<>();
        for (final GameEntity o : combat.getDefenders()) {
            if (!CombatUtil.canAttack(c, o) || CombatUtil.getAttackCost(c.getGame(), c, o) != null) {
                continue;
            }
            final int n = counts.getOrDefault(o, 0);
            if (n > best) {
                best = n;
                top.clear();
            }
            if (n == best) {
                top.add(o);
            }
        }
        if (counts.getOrDefault(d, 0) >= best) {
            return null;
        }
        final StringJoiner who = new StringJoiner(" or ");
        top.forEach(o -> who.add(o.getName()));
        return "Must attack " + who + ": " + requirementWhy(c);
    }

    /** Why canAttack(c, d) is false, naming what stops it: goad, the card with the restriction, a direction. */
    static String restriction(final Card c, final GameEntity d) {
        if (c.isGoaded() && (!(d instanceof Player p) || c.isGoadedBy(p))) {
            return "Goaded by " + names(c.getGoaded()) + ": attack another player";
        }
        final String named = Statics.first(c.getGame(), (host, st) -> {
            if (!st.checkConditions(StaticAbilityMode.CantAttack)
                    || !StaticAbilityCantAttackBlock.applyCantAttackAbility(st, c, d)) {
                return null;
            }
            if (st.hasParam("DefenderNotNearestToYouInChosenDirection") && host.getChosenDirection() != null) {
                final Player only = nearest(c.getController(), host.getChosenDirection());
                return host.getName() + ": attack only " + only.getName() + " (" + direction(host) + ")";
            }
            if (st.isKeyword(Keyword.DEFENDER)) {
                return c.getName() + " has defender";
            }
            if (host.equals(c)) {
                return c.getName() + " can't attack " + d.getName();
            }
            return host.getName() + ": " + ("Creature".equals(st.getParam("ValidCard")) ? "creatures can't attack "
                    : "can't attack ") + d.getName();
        });
        if (named != null) {
            return named;
        }
        if (c.hasKeyword("CARDNAME can't attack.") || c.hasKeyword("CARDNAME can't attack or block.")) {
            return c.getName() + " can't attack";
        }
        return "the rules don't allow it";
    }

    /** The nearest opponent of `p` in direction `dir` (as Forge's DefenderNotNearestToYouInChosenDirection finds it). */
    static Player nearest(final Player p, final Direction dir) {
        Player next = p;
        do {
            next = p.getGame().getNextPlayerAfter(next, dir);
        } while (next != null && next != p && !next.isOpponentOf(p));
        return next;
    }

    /** {"cost": "{2}", "from": ["Ghostly Prison"]} for attacking `d` with `c`, or null when it's free. */
    static JsonObject attackCost(final Card c, final GameEntity d) {
        return attackCost(c, d, c.getController());
    }

    static JsonObject attackCost(final Card c, final GameEntity d, final Player viewer) {
        final Game game = c.getGame();
        final Cost cost = CombatUtil.getAttackCost(game, c, d);
        if (cost == null) {
            return null;
        }
        final JsonArray from = new JsonArray();
        Statics.each(game, (host, st) -> {
            if (st.getAttackCost(c, d, List.of()) != null) {
                final var name = new com.google.gson.JsonPrimitive(named(host, viewer));
                if (!from.contains(name)) {
                    from.add(name);
                }
            }
        });
        final JsonObject o = new JsonObject();
        o.addProperty("cost", costText(cost));
        o.add("from", from);
        return o;
    }

    /** A cost as the table shows it: Forge's text without the X shards it pays as 0 (Sphere of Safety). */
    static String costText(final Cost cost) {
        final String text = cost.toSimpleString().replace("{X}", "").trim();
        return text.isEmpty() || text.equals(",") ? "{0}" : text;
    }

    // --- blocks ------------------------------------------------------------------------------------------------

    /** How many attackers `c` may block: 0 for any number, n >= 2, or 1 (not listed). */
    static int blockMost(final Card c) {
        if (c.canBlockAny()) {
            return 0;
        }
        return 1 + Math.max(0, c.canBlockAdditional());
    }

    // The lure family as Forge grants it: hidden keywords (Lure's own, Canopy Stalker's...) and two keyword forms of
    // a card's own ("MustBeBlockedByAll", "MustBeBlockedBy <kind>"). ViewState marks the hidden ones on a card.
    static final String LURE_ALL = "All creatures able to block CARDNAME do so.";
    static final String LURE_IF_ABLE = "CARDNAME must be blocked if able.";
    static final String LURE_ONE = "CARDNAME must be blocked by exactly one creature if able.";
    static final String LURE_TWO = "CARDNAME must be blocked by two or more creatures if able.";
    private static final String BY_ALL = "MustBeBlockedByAll";
    private static final String BY_KIND = "MustBeBlockedBy ";

    /** Why `attacker` must be blocked, or null: its lure keywords, as CombatUtil.mustBlockAnAttacker reads them. */
    static String mustBeBlocked(final Card attacker) {
        if (attacker.hasStartOfKeyword(LURE_ALL)) {
            return "Must be blocked by every creature able to";
        }
        if (attacker.hasStartOfKeyword(LURE_ONE)) {
            return "Must be blocked by exactly one creature if able";
        }
        if (attacker.hasStartOfKeyword(LURE_TWO)) {
            return "Must be blocked by two or more creatures if able";
        }
        if (attacker.hasStartOfKeyword(LURE_IF_ABLE)) {
            return "Must be blocked if able";
        }
        final String kw = keyword(attacker, BY_ALL, BY_KIND);
        return kw == null ? null : kw.startsWith(BY_ALL) ? "Must be blocked by every creature able to" : "Must be blocked if able";
    }

    /** The first of the card's keywords, in its order, that starts with one of `starts`, or null. */
    private static String keyword(final Card c, final String... starts) {
        for (final var k : c.getKeywords()) {
            final String kw = k.getOriginal();
            for (final String s : starts) {
                if (kw.startsWith(s)) {
                    return kw;
                }
            }
        }
        return null;
    }

    /** Whether `blocker` is required to block `attacker` if it can: the attacker is a lure, or a card makes this
     *  blocker block it (provoke). Each caller asks Forge's canBlock its own way. */
    static boolean lureFor(final Card attacker, final Card blocker) {
        return mustBeBlocked(attacker) != null || blocker.getMustBlockCards().contains(attacker);
    }

    /** Why `blocker` must block, or null: "blocks each combat if able" (Watchdog), "Must block <attacker> if able". */
    static String mustBlock(final Card blocker, final Combat combat) {
        final StringJoiner why = new StringJoiner("; ");
        final StringJoiner which = new StringJoiner(" and ");
        for (final Card a : blocker.getMustBlockCards()) {
            if (combat.isAttacking(a)) {
                which.add(ViewState.nameOf(a, blocker.getController()));
            }
        }
        if (which.length() > 0) {
            why.add("Must block " + which + " if able");
        }
        blocksEachCombat(blocker, blocker.getController()).forEach(r -> why.add(r.words()));
        return why.length() == 0 ? null : why.toString();
    }

    /** The cards that have `blocker` block each combat if able (Watchdog itself, Grand Melee), one by one. */
    static List<Reason> blocksEachCombat(final Card blocker, final Player viewer) {
        final List<Reason> why = new ArrayList<>();
        Statics.each(blocker.getGame(), (host, st) -> {
            if (st.checkConditions(StaticAbilityMode.MustBlock) && StaticAbilityMustBlock.applyBlocksEachCombatIfAble(st, blocker)) {
                why.add(new Reason("must_block", host, host.equals(blocker) ? "blocks each combat if able"
                        : named(host, viewer) + ": blocks each combat if able"));
            }
        });
        return why;
    }

    /**
     * A named reason `blocker` can't block `attacker` (design Decision 9), or null: protection or another keyword of
     * the attacker's ("Black Knight has protection from white", "... has shadow"), then a card's CantBlockBy ability
     * ("Juggernaut can't be blocked by Walls"; another card's: "<card>: <its words>").
     */
    static String namedCantBlock(final Card attacker, final Card blocker) {
        return Statics.first(attacker.getGame(), (host, st) -> {
            if (!st.checkConditions(StaticAbilityMode.CantBlockBy)
                    || !StaticAbilityCantAttackBlock.applyCantBlockByAbility(st, attacker, blocker)) {
                return null;
            }
            if (st.getKeyword() != null) {
                // a typed protection by its title: "Protection:Creature" is "Protection from creature" (VisionSort
                // says it in the plural), not the bare keyword "Protection"; "Protection from white" as written
                // (its title isn't: the real-Forge tier's Black Knight)
                final String kw = st.getKeyword().getOriginal();
                final String words = kw.startsWith("Protection from ") ? kw
                        : st.getKeyword().getKeyword() == Keyword.PROTECTION ? st.getKeyword().getTitle()
                        : st.getKeyword().getKeyword().toString();
                return attacker.getName() + " has " + words.toLowerCase(java.util.Locale.ROOT);
            }
            final String desc = st.getParam("Description");
            if (desc == null || desc.isBlank()) {
                return host.getName() + " doesn't allow it";
            }
            // combatfix (sweep #8): words about their own card ("CARDNAME can block only creatures with flying")
            // name it already - seen: "Battlefield Percher: Battlefield Percher can block only creatures with
            // flying". Another card's words still lead with that card.
            final String said = desc.replace("CARDNAME", host.getName()).replaceAll("\\.$", "");
            return host.equals(attacker) || desc.contains("CARDNAME") ? said : host.getName() + ": " + said;
        }, attacker, blocker);
    }

    /**
     * The landwalk that stops `blocker` from blocking `attacker` ("swampwalk"), or null (combatfix, sweep #8: Bog
     * Raiders came out as a bare "can't be blocked"). Forge makes each landwalk a CantBlockBy ability of the keyword's.
     */
    static String landwalk(final Card attacker, final Card blocker) {
        for (final StaticAbility st : attacker.getStaticAbilities()) {
            if (st.getKeyword() instanceof forge.game.keyword.Landwalk walk && st.checkConditions(StaticAbilityMode.CantBlockBy)
                    && StaticAbilityCantAttackBlock.applyCantBlockByAbility(st, attacker, blocker)) {
                return walk.getTitle().toLowerCase(java.util.Locale.ROOT);
            }
        }
        return null;
    }

    // --- whole blocks (combatfix) ------------------------------------------------------------------------------

    /**
     * How many creatures must block `attacker` if any do, with why, or null for one (design Decision 17):
     * {"n": 2, "why": "menace"}, or the words of the ability that sets it ("Phyrexian Colossus can't be blocked except
     * by three or more creatures"). Forge's own number (getMinNumBlockersForAttacker), so the table holds no rule.
     */
    static JsonObject minBlockers(final Card attacker, final Player defender) {
        final int n = CombatUtil.getMinNumBlockersForAttacker(attacker, defender);
        if (n < 2) {
            return null;
        }
        final JsonObject o = new JsonObject();
        o.addProperty("n", n);
        final String said = minMaxWhy(attacker, "Min");
        o.addProperty("why", said != null ? said : attacker.hasKeyword(Keyword.MENACE) ? "menace"
                : attacker.getName() + " can't be blocked except by " + n + " or more creatures");
        return o;
    }

    /** The words of a MinMaxBlocker ability with `param` ("Min" / "Max") that applies to `attacker`, or null. */
    private static String minMaxWhy(final Card attacker, final String param) {
        return Statics.first(attacker.getGame(), (host, st) -> st.checkConditions(StaticAbilityMode.MinMaxBlocker)
                && st.hasParam(param) && st.matchesValidParam("ValidCard", attacker) ? said(host, st) : null);
    }

    /** An ability's description in the table's words: its own card named in it, another card's in front of it. */
    private static String said(final Card host, final StaticAbility st) {
        final String desc = st.getParam("Description");
        if (desc == null || desc.isBlank()) {
            return host.getName() + " doesn't allow it";
        }
        // "This creature can't be blocked except by three or more creatures" (Phyrexian Colossus): about its own card
        final String own = desc.replaceFirst("^This creature\\b", "CARDNAME");
        final String s = own.replace("CARDNAME", host.getName()).replaceAll("\\s*\\(.*\\)\\s*$", "").replaceAll("\\.$", "");
        if (own.contains("CARDNAME")) {
            return s;
        }
        final boolean lower = s.length() > 1 && Character.isUpperCase(s.charAt(0)) && Character.isLowerCase(s.charAt(1));
        return host.getName() + ": " + (lower ? Character.toLowerCase(s.charAt(0)) + s.substring(1) : s);
    }

    /**
     * Why `c` (yours) can't block at all this combat (design Decision 20), Forge's canBlock(c, combat) being false:
     * tapped, a "can't block" ability (its card named: "Pacifism: enchanted creature can't attack or block"), or the
     * plain "can't block this combat" (phased out, a limit on blockers, "can't block alone" with no one else...).
     */
    static String cantBlockAny(final Card c) {
        if (c.isTapped() && !StaticAbilityCantAttackBlock.canBlockTapped(c)) {
            return c.getName() + " is tapped";
        }
        if (c.hasKeyword("CARDNAME can't block.") || c.hasKeyword("CARDNAME can't attack or block.")) {
            return c.getName() + " can't block";
        }
        final String named = Statics.first(c.getGame(), (host, st) -> st.checkConditions(StaticAbilityMode.CantBlock)
                && StaticAbilityCantAttackBlock.applyCantBlockAbility(st, c) ? said(host, st) : null, c);
        return named != null ? named : c.getName() + " can't block this combat";
    }

    /**
     * The number of other creatures that meet `lure`'s requirement as Forge's lure clause reads it, given the
     * creatures already blocking it, or 0 when another creature can't meet it this way (design Decision 13): every
     * able creature must block it, or a creature must block it itself (provoke) - only the creature blocking counts.
     */
    static int othersNeeded(final Card lure, final Card blocker, final Combat combat) {
        if (lure.hasStartOfKeyword(LURE_ALL) || blocker.getMustBlockCards().contains(lure)) {
            return 0;
        }
        final int has = combat.getBlockers(lure).size();
        if (keyword(lure, BY_ALL) != null) {
            return 0;
        }
        if (lure.hasStartOfKeyword(LURE_TWO)) {
            return Math.max(0, 2 - has);
        }
        if (lure.hasStartOfKeyword(LURE_ONE) || lure.hasStartOfKeyword(LURE_IF_ABLE)) {
            return has == 0 ? 1 : 0;
        }
        return keyword(lure, BY_KIND) != null ? 1 : 0;     // a creature of the kind it names (the try asks Forge which)
    }

    /**
     * The table's words for why Forge's validateBlocks refuses `defending`'s blocks (design Decision 18), or null
     * when it doesn't: the same checks in Forge's order, read from Forge's state - never from its text. Anything not
     * recognised is the caller's fallback (Forge's text, cleaned).
     */
    static String blockRefusal(final Combat combat, final Player defending) {
        final List<Card> army = defending.getCreaturesInPlay();
        final List<Card> blockers = new ArrayList<>();
        for (final Card b : combat.getAllBlockers()) {
            if (b.getController().equals(defending)) {
                blockers.add(b);
            }
        }
        final List<Card> free = CombatUtil.findFreeBlockers(army, combat);
        for (final Card blocker : army) {
            if (!blocker.getMustBlockCards().isEmpty()) {
                final var blockedSoFar = combat.getAttackersBlockedBy(blocker);
                for (final Card lure : blocker.getMustBlockCards()) {
                    if (CombatUtil.getBlockCost(blocker.getGame(), blocker, lure) != null) {
                        continue;
                    }
                    final int more = CombatUtil.getMinNumBlockersForAttacker(lure, defending) - 1;
                    int could = 0;
                    for (int i = 0; i < more; i++) {
                        for (final Card f : new ArrayList<>(free)) {
                            if (f != blocker && CombatUtil.canBlock(lure, f)) {
                                free.remove(f);
                                could++;
                            }
                        }
                    }
                    if (could >= more && !blockedSoFar.contains(lure)
                            && (CombatUtil.canBlockMoreCreatures(blocker, blockedSoFar) || free.contains(blocker))
                            && combat.isAttacking(lure) && CombatUtil.canBlock(lure, blocker)) {
                        return blocker.getName() + " must block " + lure.getName();
                    }
                }
            }
            if (CombatUtil.mustBlockAnAttacker(blocker, combat, free)) {
                final List<Card> lures = new ArrayList<>();
                for (final Card a : combat.getAttackers()) {
                    if (lureFor(a, blocker) && CombatUtil.canBlock(a, blocker) && !combat.isBlocking(blocker, a)) {
                        lures.add(a);
                    }
                }
                if (lures.size() == 1) {
                    return blocker.getName() + " must block " + lures.get(0).getName() + ": " + lureWhy(lures.get(0), blocker);
                }
                final StringJoiner which = new StringJoiner(" or ");
                lures.forEach(l -> which.add(l.getName() + " (" + lureWhy(l, blocker) + ")"));
                return lures.isEmpty() ? blocker.getName() + " must block an attacker" : blocker.getName() + " must block " + which;
            }
            if (!blockers.contains(blocker) && StaticAbilityMustBlock.blocksEachCombatIfAble(blocker)) {
                for (final Card a : combat.getAttackers()) {
                    if (CombatUtil.getBlockCost(blocker.getGame(), blocker, a) != null || !CombatUtil.canBlock(a, blocker, combat)) {
                        continue;
                    }
                    boolean must = true;
                    if (CombatUtil.getMinNumBlockersForAttacker(a, defending) > 1) {
                        final List<Card> possible = new ArrayList<>(free);
                        possible.addAll(combat.getBlockers(a));
                        must = CombatUtil.canBeBlocked(a, possible, combat);
                    }
                    if (must) {
                        return blocker.getName() + " must block: it blocks each combat if able";
                    }
                }
            }
        }
        for (final Card blocker : blockers) {
            final boolean alone = blocker.hasKeyword("CARDNAME can't attack or block alone.") || blocker.hasKeyword("CARDNAME can't block alone.");
            if (blockers.size() < 2 && alone) {
                return blocker.getName() + " can't block alone";
            } else if (blockers.size() < 3 && blocker.hasKeyword("CARDNAME can't block unless at least two other creatures block.")) {
                return blocker.getName() + " can block only if two other creatures block too";
            } else if (blocker.hasKeyword("CARDNAME can't block unless a creature with greater power also blocks.")
                    && blockers.stream().noneMatch(b -> b.getNetPower() > blocker.getNetPower())) {
                return blocker.getName() + " can block only if a creature with greater power blocks too";
            }
        }
        final int most = forge.game.staticability.StaticAbilityBlockRestrict.blockRestrictNum(defending);
        if (blockers.size() > most) {
            return onlyBlock(most, defending);
        }
        for (final Card a : combat.getAttackers()) {
            final int n = combat.getBlockers(a).size();
            if (n > 0 && !CombatUtil.canAttackerBeBlockedWithAmount(a, n, combat)) {
                final var mm = StaticAbilityCantAttackBlock.getMinMaxBlocker(a, combat.getDefenderPlayerByAttacker(a));
                final boolean tooFew = n < mm.getLeft();
                final String said = minMaxWhy(a, tooFew ? "Min" : "Max");
                if (said != null) {
                    return said;
                }
                if (tooFew && a.hasKeyword(Keyword.MENACE)) {
                    return menace(a, mm.getLeft());
                }
                return tooFew ? a.getName() + " can't be blocked except by " + count(mm.getLeft()) + " or more creatures"
                        : a.getName() + " can't be blocked by more than " + count(mm.getRight()) + (mm.getRight() == 1 ? " creature" : " creatures");
            }
        }
        return null;
    }

    /**
     * Why a pair can't be added to the blocks made so far for a limit on the whole set, or null: the attacker has as
     * many blockers as it may ("Charging Rhino can't be blocked by more than one creature"), or as many of yours block
     * as may this combat ("Only one creature can block this combat: Silent Arbiter"). Forge refuses such a pair while
     * block() adds the pairs; before this it came out as "Charging Rhino can't be blocked" and "the rules don't allow it"
     * (the combatfix harness, boards C2 and C3).
     */
    static String setLimit(final Card attacker, final Card blocker, final Combat combat, final Player defending) {
        if (combat == null) {
            return null;
        }
        final var mm = StaticAbilityCantAttackBlock.getMinMaxBlocker(attacker, defending);
        if (!combat.isBlocking(blocker, attacker) && combat.getBlockers(attacker).size() >= mm.getRight()) {
            final String said = minMaxWhy(attacker, "Max");
            return said != null ? said : attacker.getName() + " can't be blocked by more than " + count(mm.getRight())
                    + (mm.getRight() == 1 ? " creature" : " creatures");
        }
        int mine = 0;
        for (final Card b : combat.getAllBlockers()) {
            if (b.getController().equals(defending)) {
                mine++;
            }
        }
        final int most = forge.game.staticability.StaticAbilityBlockRestrict.blockRestrictNum(defending);
        if (!combat.isBlocking(blocker) && mine >= most) {
            return onlyBlock(most, defending);
        }
        return null;
    }

    /** "Only one creature can block this combat: Silent Arbiter". */
    private static String onlyBlock(final int most, final Player defending) {
        final StringJoiner from = new StringJoiner(" and ");
        Statics.each(defending.getGame(), (host, st) -> {
            if (st.checkConditions(StaticAbilityMode.BlockRestrict) && st.matchesValidParam("ValidDefender", defending)) {
                from.add(host.getName());
            }
        });
        return (most == 1 ? "Only one creature can" : "Only " + count(most) + " creatures can") + " block this combat"
                + (from.length() > 0 ? ": " + from : "");
    }

    /** "Boggart Brute has menace: block it with two or more creatures, or none" - the table's own check says the same. */
    static String menace(final Card attacker, final int n) {
        return attacker.getName() + " has menace: block it with " + count(n) + " or more creatures, or none";
    }

    /** Why a lure must be blocked, after "<blocker> must block <lure>: ". */
    private static String lureWhy(final Card lure, final Card blocker) {
        if (blocker.getMustBlockCards().contains(lure)) {
            return "a card requires it";
        }
        final String why = mustBeBlocked(lure);
        if (why == null) {
            return "the rules require it";
        }
        return why.equals("Must be blocked by every creature able to") ? "every creature able to block it must"
                : "it m" + why.substring(1);
    }

    /** Small counts in words, as the table says them. */
    static String count(final int n) {
        final String[] words = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten"};
        return n >= 0 && n < words.length ? words[n] : String.valueOf(n);
    }

    /**
     * Forge's refusal text when blockRefusal doesn't recognise it: the card numbers out ("Brigade (52)") and the count's
     * plural fixed ("1 creatures").
     */
    static String forgeWords(final String forge) {
        return HumanSeat.withoutIds(forge).replaceAll("\\b1 creatures\\b", "1 creature").replaceAll("\\.$", "").trim();
    }

    // --- the state ---------------------------------------------------------------------------------------------

    /** "left" / "right" for a card with a chosen direction (Pramikon, Mystic Barrier), else null. */
    static String direction(final Card c) {
        final Direction d = c.getChosenDirection();
        return d == null ? null : d == Direction.Left ? "left" : "right";
    }

    static String names(final Iterable<Player> players) {
        final StringJoiner s = new StringJoiner(" and ");
        players.forEach(p -> s.add(p.getName()));
        return s.toString();
    }
}
