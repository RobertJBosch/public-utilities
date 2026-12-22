/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import forge.game.Game;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.Trigger;

import java.util.Map;
import java.util.function.Function;

/**
 * What set off a triggered ability (0.19.0, for PlayReasons): "Grizzly Bears entered the battlefield". A trigger on the
 * stack keeps the objects of its event, and its trigger says which kind of event it waits for; both are read here, never
 * the ability's words. A code the app words, with only what that kind of event has: the card or cards, the player, an
 * amount, and whom or what it was done to. A kind not listed gives nothing, and the app then claims nothing.
 *
 * A trigger that waits for a card to change zones names the zones itself; when it takes more than one ("from anywhere"),
 * only what is certain is said. A drawn card is never named, whoever drew it.
 */
final class TriggerCause {
    private final JsonObject out = new JsonObject();
    private final Map<AbilityKey, Object> objects;
    private final Function<Card, String> named;
    private final Function<Player, Integer> seat;

    private TriggerCause(final Map<AbilityKey, Object> objects, final Function<Card, String> named,
            final Function<Player, Integer> seat) {
        this.objects = objects;
        this.named = named;
        this.seat = seat;
    }

    /** {"why", "card"?, "cards"?, "seat"?, "amount"?, "to"?, "to_seat"?, "step"?}, or null when it can't be told. */
    static JsonObject of(final Game game, final SpellAbility sa, final Function<Card, String> named,
            final Function<Player, Integer> seat) {
        final Trigger t = sa.getTrigger();
        final Map<AbilityKey, Object> objects = sa.getTriggeringObjects();
        if (t == null || t.getMode() == null || objects == null) {
            return null;
        }
        return new TriggerCause(objects, named, seat).read(game, t);
    }

    private JsonObject read(final Game game, final Trigger t) {
        final SpellAbility cast = objects.get(AbilityKey.SpellAbility) instanceof SpellAbility s ? s : null;
        final boolean told = switch (t.getMode()) {
            case ChangesZone -> why(moved(t)) && card(AbilityKey.Card);
            case ChangesZoneAll -> why(moved(t)) && cards(AbilityKey.Cards);
            case Attacks -> why("attacked") && card(AbilityKey.Attacker) && to(AbilityKey.Defender);
            case AttackersDeclared, AttackersDeclaredOneTarget -> why("attacked") && cards(AbilityKey.Attackers);
            case Blocks -> why("blocked") && card(AbilityKey.Blocker);
            case AttackerBlocked, AttackerBlockedOnce, AttackerBlockedByCreature -> why("was_blocked") && card(AbilityKey.Attacker);
            case AttackerUnblocked, AttackerUnblockedOnce -> why("unblocked") && card(AbilityKey.Attacker);
            case SpellCast, SpellCastOrCopy, SpellCopy, SpellAbilityCast, SpellAbilityCopy, AbilityCast ->
                    cast != null && why(cast.isCopied() ? "copied" : cast.isSpell() ? "cast" : "activated")
                            && card(AbilityKey.Card) && player(AbilityKey.Activator);
            case DamageDone -> why("damage") && card(AbilityKey.Source) && to(AbilityKey.Target) && amount(AbilityKey.DamageAmount);
            case DamageDealtOnce -> why("damage") && card(AbilityKey.Source) && amount(AbilityKey.DamageAmount);
            case DamageDoneOnce -> why("damaged") && to(AbilityKey.Target) && amount(AbilityKey.DamageAmount);
            case Phase -> why("step") && step(game) && player(AbilityKey.Player);
            case LifeGained -> why("gained") && player(AbilityKey.Player) && amount(AbilityKey.LifeAmount);
            case LifeLost -> why("lost") && player(AbilityKey.Player) && amount(AbilityKey.LifeAmount);
            case Drawn -> why("drew") && player(AbilityKey.Player);
            case Discarded -> why("discarded") && card(AbilityKey.Card);
            case DiscardedAll -> why("discarded") && cards(AbilityKey.Cards);
            case Sacrificed -> why("sacrificed") && card(AbilityKey.Card);
            case SacrificedOnce -> why("sacrificed") && cards(AbilityKey.Cards);
            case CounterAdded, CounterAddedOnce -> why("counters") && (card(AbilityKey.Card) || player(AbilityKey.Player));
            case Taps -> why("tapped") && card(AbilityKey.Card);
            case TapsForMana -> why("tapped_mana") && card(AbilityKey.Card);
            case Untaps -> why("untapped") && card(AbilityKey.Card);
            case BecomesTarget, BecomesTargetOnce -> why("targeted") && to(AbilityKey.Target) && card(AbilityKey.Source);
            case TokenCreated -> why("created") && card(AbilityKey.Card);
            case TokenCreatedOnce -> why("created") && cards(AbilityKey.Cards);
            case Transformed -> why("transformed") && card(AbilityKey.Card);
            case TurnFaceUp -> why("face_up") && card(AbilityKey.Card);
            case Cycled -> why("cycled") && card(AbilityKey.Card);
            case LandPlayed -> why("land") && card(AbilityKey.Card);
            case Exiled -> why("exiled") && card(AbilityKey.Card);
            case Destroyed -> why("destroyed") && card(AbilityKey.Card);
            case Countered -> why("countered") && card(AbilityKey.Card);
            case Milled -> why("milled") && card(AbilityKey.Card);
            case MilledOnce, MilledAll -> why("milled") && cards(AbilityKey.Cards);
            case Exploited -> why("exploited") && card(AbilityKey.Exploited);
            case Scry -> why("scried") && player(AbilityKey.Player);
            case Surveil -> why("surveilled") && player(AbilityKey.Player);
            case CommitCrime -> why("crime") && player(AbilityKey.Player);
            default -> false;
        };
        return told ? out : null;
    }

    /** Where the card came from and went, by the trigger's own words for it; "" when it leaves that open. */
    private String moved(final Trigger t) {
        final String from = t.getParamOrDefault("Origin", "Any");
        final String to = t.getParamOrDefault("Destination", "Any");
        final boolean left = from.equals("Battlefield");
        return switch (to) {
            case "Battlefield" -> "entered";
            case "Graveyard" -> left && creature() ? "died" : "graveyard";
            case "Exile" -> "exiled";
            case "Hand" -> left ? "returned" : "";
            default -> left ? "left" : from.equals("Graveyard") ? "left_graveyard" : "";
        };
    }

    private boolean creature() {
        if (objects.get(AbilityKey.Cards) instanceof Iterable<?> all) {
            for (final Object o : all) {
                if (!(o instanceof Card c) || !c.isCreature()) {
                    return false;
                }
            }
            return true;
        }
        return objects.get(AbilityKey.Card) instanceof Card c && c.isCreature();
    }

    private boolean why(final String code) {
        out.addProperty("why", code);
        return !code.isEmpty();
    }

    private boolean card(final AbilityKey key) {
        final Object o = objects.get(key);
        if (o instanceof Card c) {
            out.addProperty("card", named.apply(c));
            return true;
        }
        return false;
    }

    private boolean cards(final AbilityKey key) {
        final JsonArray names = new JsonArray();
        if (objects.get(key) instanceof Iterable<?> all) {
            for (final Object o : all) {
                if (o instanceof Card c) {
                    names.add(named.apply(c));
                }
            }
        }
        out.add("cards", names);
        return names.size() > 0;
    }

    private boolean player(final AbilityKey key) {
        if (objects.get(key) instanceof Player p) {
            out.addProperty("seat", seat.apply(p));
            return true;
        }
        return false;
    }

    /** Whom or what it was done to: a player or a card (a planeswalker attacked). */
    private boolean to(final AbilityKey key) {
        final Object o = objects.get(key);
        if (o instanceof Player p) {
            out.addProperty("to_seat", seat.apply(p));
        } else if (o instanceof Card c) {
            out.addProperty("to", named.apply(c));
        } else {
            return false;
        }
        return true;
    }

    private boolean amount(final AbilityKey key) {
        if (objects.get(key) instanceof Integer n) {
            out.addProperty("amount", n);
        }
        return true;                                              // (without one, the rest still stands)
    }

    private boolean step(final Game game) {
        final PhaseType phase = game.getPhaseHandler().getPhase();
        out.addProperty("step", phase == null ? "" : ViewState.phase(phase));
        return phase != null;
    }
}
