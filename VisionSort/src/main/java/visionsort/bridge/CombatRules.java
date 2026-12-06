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
import forge.game.zone.ZoneType;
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
        if (!CombatUtil.canAttack(c)) {
            return null;
        }
        final AttackRequirement req = combat.getAttackConstraints().getRequirements().get(c);
        if (req == null || !req.hasRequirement()) {
            return null;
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
        return must ? requirementWhy(c) : null;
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
        final StringJoiner why = new StringJoiner("; ");
        if (c.isGoaded()) {
            why.add("goaded by " + names(c.getGoaded()));
        }
        for (final Card host : c.getGame().getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
            for (final StaticAbility st : host.getStaticAbilities()) {
                if (!st.checkConditions(StaticAbilityMode.MustAttack) || !st.matchesValidParam("ValidCreature", c)) {
                    continue;
                }
                if (st.hasParam("MustAttack")) {
                    final StringJoiner who = new StringJoiner(" or ");
                    forge.game.ability.AbilityUtils.getDefinedEntities(host, st.getParam("MustAttack"), st)
                            .forEach(e -> who.add(e.getName()));
                    why.add(host.getName() + ": attack " + who);
                } else {
                    why.add(host.equals(c) ? "it attacks each combat if able" : host.getName() + ": attacks each combat if able");
                }
            }
        }
        return why.length() == 0 ? "the rules require it" : why.toString();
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
        for (final Card host : c.getGame().getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
            for (final StaticAbility st : host.getStaticAbilities()) {
                if (!st.checkConditions(StaticAbilityMode.CantAttack)
                        || !StaticAbilityCantAttackBlock.applyCantAttackAbility(st, c, d)) {
                    continue;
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
            }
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
        final Game game = c.getGame();
        final Cost cost = CombatUtil.getAttackCost(game, c, d);
        if (cost == null) {
            return null;
        }
        final JsonArray from = new JsonArray();
        for (final Card host : game.getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
            for (final StaticAbility st : host.getStaticAbilities()) {
                if (st.getAttackCost(c, d, List.of()) != null && !from.contains(new com.google.gson.JsonPrimitive(host.getName()))) {
                    from.add(host.getName());
                }
            }
        }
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

    /** Why `attacker` must be blocked, or null: its lure keywords, as CombatUtil.mustBlockAnAttacker reads them. */
    static String mustBeBlocked(final Card attacker) {
        if (attacker.hasStartOfKeyword("All creatures able to block CARDNAME do so.")) {
            return "Must be blocked by every creature able to";
        }
        if (attacker.hasStartOfKeyword("CARDNAME must be blocked by exactly one creature if able.")) {
            return "Must be blocked by exactly one creature if able";
        }
        if (attacker.hasStartOfKeyword("CARDNAME must be blocked by two or more creatures if able.")) {
            return "Must be blocked by two or more creatures if able";
        }
        if (attacker.hasStartOfKeyword("CARDNAME must be blocked if able.")) {
            return "Must be blocked if able";
        }
        for (final var k : attacker.getKeywords()) {
            final String kw = k.getOriginal();
            if (kw.startsWith("MustBeBlockedByAll")) {
                return "Must be blocked by every creature able to";
            }
            if (kw.startsWith("MustBeBlockedBy ")) {
                return "Must be blocked if able";
            }
        }
        return null;
    }

    /** Why `blocker` must block, or null: "blocks each combat if able" (Watchdog), "Must block <attacker> if able". */
    static String mustBlock(final Card blocker, final Combat combat) {
        final StringJoiner why = new StringJoiner("; ");
        final StringJoiner which = new StringJoiner(" and ");
        for (final Card a : blocker.getMustBlockCards()) {
            if (combat.isAttacking(a)) {
                which.add(a.getName());
            }
        }
        if (which.length() > 0) {
            why.add("Must block " + which + " if able");
        }
        if (StaticAbilityMustBlock.blocksEachCombatIfAble(blocker)) {
            for (final Card host : blocker.getGame().getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
                for (final StaticAbility st : host.getStaticAbilities()) {
                    if (st.checkConditions(StaticAbilityMode.MustBlock) && StaticAbilityMustBlock.applyBlocksEachCombatIfAble(st, blocker)) {
                        why.add(host.equals(blocker) ? "blocks each combat if able" : host.getName() + ": blocks each combat if able");
                    }
                }
            }
        }
        return why.length() == 0 ? null : why.toString();
    }

    /**
     * A named reason `blocker` can't block `attacker` (design Decision 9), or null: protection or another keyword of
     * the attacker's ("Black Knight has protection from white", "... has shadow"), then a card's CantBlockBy ability
     * ("Juggernaut can't be blocked by Walls"; another card's: "<card>: <its words>").
     */
    static String namedCantBlock(final Card attacker, final Card blocker) {
        final List<Card> sources = new ArrayList<>(List.of(attacker, blocker));
        sources.addAll(attacker.getGame().getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES));
        for (final Card host : sources) {
            for (final StaticAbility st : host.getStaticAbilities()) {
                if (!st.checkConditions(StaticAbilityMode.CantBlockBy)
                        || !StaticAbilityCantAttackBlock.applyCantBlockByAbility(st, attacker, blocker)) {
                    continue;
                }
                if (st.getKeyword() != null) {
                    final String kw = st.getKeyword().getOriginal();
                    final String words = kw.startsWith("Protection from ") ? kw : st.getKeyword().getKeyword().toString();
                    return attacker.getName() + " has " + words.toLowerCase(java.util.Locale.ROOT);
                }
                final String desc = st.getParam("Description");
                if (desc == null || desc.isBlank()) {
                    return host.getName() + " doesn't allow it";
                }
                final String said = desc.replace("CARDNAME", host.getName()).replaceAll("\\.$", "");
                return host.equals(attacker) ? said : host.getName() + ": " + said;
            }
        }
        return null;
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
