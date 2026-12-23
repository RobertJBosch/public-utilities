/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import forge.game.Game;
import forge.game.GameEntity;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.combat.Combat;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordInterface;
import forge.game.player.Player;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityCantAttackBlock;
import forge.game.staticability.StaticAbilityContinuous;
import forge.game.staticability.StaticAbilityMode;

/**
 * What was unusual about each creature that attacked or blocked (0.21.0; VisionSort's explain-combat-and-costs): haste,
 * goad, having to, a cost to attack, attacking with defender, reach, blocking more than one. {@link PlayReasons} ties it
 * to the declaration's line in the log.
 *
 * In two steps, as for a spell:
 *  1. right after the player chose ({@link #attack}, {@link #block}: HumanController and DecisionHook, there after a
 *     policy's changes) each creature's reasons are noted. Forge's own event comes too late for them: the attackers are
 *     tapped by then, and a tapped creature "can't attack", so nothing says any more that it had to. A choice Forge
 *     refuses is made again, and its note replaced;
 *  2. on the event, the notes of the creatures still in the combat become the line's facts. One whose cost wasn't paid
 *     has left it by then, so one that stayed with a cost paid it.
 *
 * The words for having to attack or block and for costs are CombatRules', which the attack and block screens show. A card
 * is named as the giver only when its own static ability applies to this creature. An effect that lasts for the turn (Act
 * of Treason's haste) leaves none behind: that's "given", and nobody is named.
 *
 * Only looks, as PlayReasons does. A creature whose reasons can't be read is sent as "unread", the others as they are.
 */
final class CombatReasons {
    private final PlayReasons owner;
    /** By the attacking or defending player, then by creature: a table of two teams declares once for each player. */
    private final Map<Integer, Map<Integer, JsonArray>> attacks = new HashMap<>();
    private final Map<Integer, Map<Integer, Block>> blocks = new HashMap<>();

    private record Block(List<Card> attackers, JsonArray why) {}

    CombatReasons(final PlayReasons owner) {
        this.owner = owner;
    }

    // --- 1. as it's chosen ---------------------------------------------------------------------------------------
    void attack(final Player p, final Combat combat) {
        final Map<Integer, JsonArray> noted = new HashMap<>();
        for (final Card c : combat.getAttackers()) {
            if (c.getController() == p) {
                owner.looking("attack", c, () -> noted.put(c.getId(), attackWhy(c, combat)));
            }
        }
        attacks.put(p.getId(), noted);
    }

    void block(final Player p, final Combat combat) {
        final Map<Integer, Block> noted = new HashMap<>();
        for (final Card c : combat.getAllBlockers()) {
            if (c.getController() == p) {
                note(c, combat, noted);
            }
        }
        blocks.put(p.getId(), noted);
    }

    private void note(final Card c, final Combat combat, final Map<Integer, Block> noted) {
        final List<Card> attackers = List.copyOf(combat.getAttackersBlockedBy(c));
        owner.looking("block", c, () -> noted.put(c.getId(), new Block(attackers, blockWhy(c, attackers))));
    }

    // --- 2. as it's declared -------------------------------------------------------------------------------------
    /** The attack as declared, or null without an attacker. */
    JsonObject attacked(final Player p, final Combat combat) {
        final Map<Integer, JsonArray> noted = new HashMap<>();
        attacks.values().forEach(noted::putAll);
        attacks.clear();
        final JsonArray creatures = new JsonArray();
        for (final Card c : combat.getAttackers()) {
            final JsonObject o = owner.describe(new JsonObject(), c);
            final GameEntity d = combat.getDefenderByAttacker(c);
            if (d instanceof Player at) {
                o.addProperty("to_seat", owner.seat(at));
            } else if (d instanceof Card at) {
                o.add("to", names(List.of(at)));
            }
            creatures.add(with(o, noted.get(c.getId())));
        }
        return declared("attack", p, creatures);
    }

    /** One player's blocks as declared, or null when they blocked nothing. */
    JsonObject blocked(final Player p, final Combat combat) {
        final Map<Integer, Block> was = blocks.remove(p.getId());
        final Map<Integer, Block> noted = was == null ? new HashMap<>() : was;
        final JsonArray creatures = new JsonArray();
        for (final Card c : combat.getAllBlockers()) {
            if (c.getController() != p) {
                continue;
            }
            final List<Card> attackers = List.copyOf(combat.getAttackersBlockedBy(c));
            final Block b = noted.get(c.getId());
            if (b != null && !b.attackers().equals(attackers)) {
                noted.remove(c.getId());
                note(c, combat, noted);          // (one of its blocks cost something and wasn't paid for)
            }
            final JsonObject o = owner.describe(new JsonObject(), c);
            o.add("to", names(attackers));
            creatures.add(with(o, noted.containsKey(c.getId()) ? noted.get(c.getId()).why() : null));
        }
        return declared("block", p, creatures);
    }

    private JsonObject declared(final String kind, final Player p, final JsonArray creatures) {
        if (creatures.isEmpty()) {
            return null;
        }
        final JsonObject o = new JsonObject();
        o.addProperty("kind", kind);
        o.addProperty("seat", owner.seat(p));
        o.add("creatures", creatures);
        return o;
    }

    private static JsonObject with(final JsonObject creature, final JsonArray why) {
        if (why == null) {
            creature.addProperty("unread", true);
        } else {
            creature.add("why", why);
        }
        return creature;
    }

    // --- the reasons ---------------------------------------------------------------------------------------------
    private JsonArray attackWhy(final Card c, final Combat combat) {
        final JsonArray why = new JsonArray();
        final Game game = c.getGame();
        final GameEntity d = combat.getDefenderByAttacker(c);
        if (c.isSick()) {
            final Card by = Statics.first(game, (host, st) -> st.checkConditions(StaticAbilityMode.CanAttackIfHaste)
                    && StaticAbilityCantAttackBlock.applyCanAttackHasteAbility(st, c, d) ? host : null);
            if (by != null) {
                why.add(asThough("haste", by, c));
            }
        } else if (c.isFirstTurnControlled()) {
            why.add(keyword("haste", c, Keyword.HASTE));
        }
        if (c.hasKeyword(Keyword.DEFENDER)) {
            final Card by = Statics.first(game, (host, st) -> st.checkConditions(StaticAbilityMode.CanAttackDefender)
                    && StaticAbilityCantAttackBlock.applyCanAttackDefenderAbility(st, c, d) ? host : null);
            if (by != null) {
                why.add(from(reason("defender"), by, c));
            }
        }
        for (final CombatRules.Reason r : CombatRules.mustAttackFor(c, combat, owner.viewer())) {
            why.add(required(r, c));
        }
        final JsonObject cost = CombatRules.attackCost(c, d, owner.viewer());
        if (cost != null) {
            final JsonObject r = reason("attack_cost");
            cost.entrySet().forEach(e -> r.add(e.getKey(), e.getValue()));
            why.add(r);
        }
        return why;
    }

    private JsonArray blockWhy(final Card c, final List<Card> attackers) {
        final JsonArray why = new JsonArray();
        final List<Card> fliers = attackers.stream().filter(a -> a.hasKeyword(Keyword.FLYING)).toList();
        if (!fliers.isEmpty()) {
            if (c.hasKeyword(Keyword.REACH) || c.hasKeyword(Keyword.FLYING)) {
                final boolean flies = !c.hasKeyword(Keyword.REACH) || own(c, Keyword.FLYING) && !own(c, Keyword.REACH);
                final JsonObject r = keyword("reach", c, flies ? Keyword.FLYING : Keyword.REACH);
                r.addProperty("keyword", flies ? "flying" : "reach");
                why.add(r);
            } else {
                final Card by = Statics.first(c.getGame(), (host, st) -> st.checkConditions(StaticAbilityMode.CanBlockIfReach)
                        && fliers.stream().anyMatch(a -> StaticAbilityCantAttackBlock.applyCanBlockIfReachAbility(st, a, c))
                        ? host : null);
                if (by != null) {
                    why.add(asThough("reach", by, c));
                }
            }
        }
        if (attackers.size() > 1) {
            why.add(blocksMore(c, attackers.size() - 1));
        }
        for (final Card a : attackers) {
            final String lure = CombatRules.mustBeBlocked(a);
            final boolean named = c.getMustBlockCards().contains(a);     // provoke: a card had this one block it
            if (lure != null || named) {
                final JsonObject r = reason("must_block");
                r.addProperty("words", lure != null ? lure : "Must block " + owner.named(a) + " if able");
                r.add("to", names(List.of(a)));
                why.add(r);
            }
        }
        for (final CombatRules.Reason r : CombatRules.blocksEachCombat(c, owner.viewer())) {
            why.add(required(r, c));
        }
        return why;
    }

    /** Forge keeps only how many more it may block, so whose static ability gives that is looked for. */
    private JsonObject blocksMore(final Card c, final int more) {
        final JsonObject r = reason("blocks_more");
        final int[] found = {0};
        Statics.each(c.getGame(), (host, st) -> {
            if (!st.hasParam("CanBlockAny") && !st.hasParam("CanBlockAmount") || !st.checkConditions(StaticAbilityMode.Continuous)
                    || !StaticAbilityContinuous.getAffectedCards(st, CardCollection.EMPTY).contains(c)) {
                return;
            }
            found[0] += st.hasParam("CanBlockAny") ? more
                    : AbilityUtils.calculateAmount(host, st.getParam("CanBlockAmount"), st, true);
            from(r, host, c);
        });
        if (found[0] < more) {
            r.addProperty("given", true);                    // Act of Heroism, alone or on top of a High Ground
        }
        return r;
    }

    /** A keyword it has, with the cards that give it. Its own names nobody; one that no card's static ability gives now
     *  is "given" (Act of Treason, a haste counter). */
    private JsonObject keyword(final String code, final Card c, final Keyword k) {
        final JsonObject r = reason(code);
        if (own(c, k)) {
            return r;
        }
        for (final KeywordInterface i : c.getKeywords(k)) {
            if (i.getStatic() != null) {
                from(r, i.getStatic().getHostCard(), c);
            }
        }
        if (!r.has("from")) {
            r.addProperty("given", true);
        }
        return r;
    }

    private static boolean own(final Card c, final Keyword k) {
        for (final KeywordInterface i : c.getKeywords(k)) {
            final StaticAbility st = i.getStatic();
            if (st != null ? PlayReasons.source(st.getHostCard()).getId() == c.getId()
                    : c.getCurrentState().getIntrinsicKeywords().contains(i)) {
                return true;
            }
        }
        return false;
    }

    private JsonObject asThough(final String code, final Card by, final Card c) {
        final JsonObject r = from(reason(code), by, c);
        r.addProperty("as_though", true);
        return r;
    }

    private JsonObject required(final CombatRules.Reason why, final Card c) {
        final JsonObject r = reason(why.code());
        r.addProperty("words", why.words());
        return why.host() == null ? r : from(r, why.host(), c);
    }

    private static JsonObject reason(final String code) {
        final JsonObject r = new JsonObject();
        r.addProperty("code", code);
        return r;
    }

    /** The card behind a reason, once, and not the creature itself. */
    private JsonObject from(final JsonObject reason, final Card host, final Card c) {
        if (PlayReasons.source(host).getId() != c.getId()) {
            final JsonArray from = reason.has("from") ? reason.getAsJsonArray("from") : new JsonArray();
            final JsonPrimitive name = new JsonPrimitive(owner.named(host));
            if (!from.contains(name)) {
                from.add(name);
            }
            reason.add("from", from);
        }
        return reason;
    }

    private JsonArray names(final List<Card> cards) {
        final JsonArray out = new JsonArray();
        cards.forEach(a -> out.add(owner.named(a)));
        return out;
    }
}
