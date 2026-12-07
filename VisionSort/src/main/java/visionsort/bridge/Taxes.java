/*
 * VisionSort Forge bridge
 * Copyright (C) 2026 Bosch SoftWorks LLC
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version. See LICENSE at the root of this repository.
 */
package visionsort.bridge;

import com.google.gson.JsonObject;
import forge.ai.ComputerUtilMana;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.cost.CostPart;
import forge.game.cost.CostPartMana;
import forge.game.keyword.Keyword;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.Trigger;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Unless that player pays" taxes asked of the person (unless-they-pay): Rhystic Study, Smothering Tithe, Esper
 * Sentinel, an opponent's Mystic Remora, counters such as Mana Leak and Power Sink, and cumulative upkeep and echo on
 * the person's own permanents. Forge asks every one of them through PlayerController.payCostToPreventEffect - where
 * Forge itself knows it's a tax - so that's where they're recognised, never by Forge's prompt text.
 *
 * What Forge 2.0.16 does then (seen on real Forge, unless-they-pay's pre-flight): a mana cost goes straight to the
 * payment (InputPayManaOfCostPayment: "Pay {1} for Rhystic Study", its Cancel is not paying), with no yes / no question
 * first, and even when the person can't pay (CostPartMana.canPay is always true); a cost of life is a confirm ("Pay 2
 * life?"), and one that can't be paid isn't asked at all (Forge answers no). Attack costs (Ghostly Prison, Propaganda)
 * come through payCombatCost instead, so they're never marked here: they're combat-requirements'.
 *
 * describe() is what every decision asked meanwhile carries as "unless": the card, the cost, what happens if it isn't
 * paid, whether the card can ask again (a triggered ability of a permanent - not a spell, not upkeep or echo, whose
 * not paying sacrifices it), whether the person can pay now (false only when it's proven they can't, as Affordable's
 * NO), and which tax question of the game this is ("ask", counted from 1: the decisions of one payment share it, so
 * the table tells what's left of this tax from the next one). Working it out changes nothing in the game.
 */
final class Taxes {
    private static final Pattern CARD_ID = Pattern.compile("\\s*\\(\\d+\\)");
    /** "If the player doesn't, you create a Treasure token" (Smothering Tithe: its token effect has no stack text). */
    private static final Pattern IF_NOT = Pattern.compile(
            "(?i)\\bif (?:the|that) player (?:doesn't|does not|didn't)(?: pay)?,\\s*([^.(]+)");

    private Taxes() {
    }

    static JsonObject describe(final Cost cost, final SpellAbility sa, final Player payer, final int ask) {
        final Card host = sa.getHostCard();
        ManaCostBeingPaid mana = null;
        try {
            mana = ComputerUtilMana.calculateManaCost(cost, sa, payer, false, 0, true);   // X worked out: Power Sink's
        } catch (RuntimeException e) {
            System.err.println("tax: couldn't work out the mana cost of " + host + ": " + e);
        }
        final JsonObject u = new JsonObject();
        u.addProperty("ask", ask);
        u.addProperty("card", host.getId());
        u.addProperty("name", host.getName());
        u.addProperty("cost", costText(cost, mana));
        u.addProperty("otherwise", otherwise(sa));
        u.addProperty("repeats", repeats(sa));
        u.addProperty("can_pay", canPay(cost, sa, payer, mana));
        return u;
    }

    /** "{1}", "2 life", "{2} and 2 life": what the person would pay, as the table says it after "pay". */
    static String costText(final Cost cost, final ManaCostBeingPaid mana) {
        final List<String> parts = new ArrayList<>();
        for (final CostPart p : cost.getCostParts()) {
            if (p instanceof CostPartMana m) {
                if (mana != null && !mana.isPaid()) {
                    parts.add(HumanSeat.braces(mana.toString()));
                } else if (mana == null && !m.getMana().isZero()) {
                    parts.add(HumanSeat.braces(m.getMana().toString()));
                }
            } else {
                String s = HumanSeat.clean(p.toString());
                s = s.replaceFirst("^(?i)pay\\s+", "");
                parts.add(s.isEmpty() ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1));
            }
        }
        parts.removeIf(String::isEmpty);
        return parts.isEmpty() ? "{0}" : String.join(" and ", parts);
    }

    /** What happens if the person doesn't pay, in a few words: "Caesar draws a card", "Llanowar Elves is countered". */
    static String otherwise(final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (sa.getApi() == ApiType.Counter && sa.getTargets() != null) {
            final List<String> names = new ArrayList<>();
            for (final SpellAbility t : sa.getTargets().getTargetSpells()) {
                names.add(t.getHostCard().getName());
            }
            if (!names.isEmpty()) {
                String s = String.join(" and ", names) + (names.size() > 1 ? " are countered" : " is countered");
                if ("WhenNotPaid".equals(sa.getParam("UnlessResolveSubs")) && sa.getSubAbility() != null) {
                    s += ", and the rest of " + host.getName() + " happens";           // Power Sink taps your lands
                }
                return s;
            }
        }
        if (sa.isKeyword(Keyword.CUMULATIVE_UPKEEP) || sa.isKeyword(Keyword.ECHO)) {
            return "you sacrifice " + host.getName();
        }
        final String said = tidy(sa.getStackDescription());
        if (!said.isEmpty()) {
            return said;
        }
        final Trigger t = sa.getRootAbility().getTrigger();
        final String text = t == null ? sa.getDescription()
                : String.valueOf(t.getParam("TriggerDescription")).replace("CARDNAME", host.getName());
        final Matcher m = IF_NOT.matcher(text == null ? "" : text);
        if (m.find()) {
            return theirs(m.group(1).trim(), host.getController() == null ? "" : host.getController().getName());
        }
        return host.getName() + "'s effect happens";
    }

    /** A triggered ability of a permanent asks again (each spell, each draw); a spell's or upkeep's doesn't. */
    static boolean repeats(final SpellAbility sa) {
        final Card host = sa.getHostCard();
        return sa.getRootAbility().isTrigger() && host.isPermanent() && host.isInZone(ZoneType.Battlefield)
                && !sa.isKeyword(Keyword.CUMULATIVE_UPKEEP) && !sa.isKeyword(Keyword.ECHO);
    }

    /** False only when it's proven: a cost other than mana Forge says can't be paid, or mana no source could cover. */
    static boolean canPay(final Cost cost, final SpellAbility sa, final Player payer, final ManaCostBeingPaid mana) {
        for (final CostPart p : cost.getCostParts()) {
            if (!(p instanceof CostPartMana) && !p.canPay(sa, payer, true)) {
                return false;
            }
        }
        try {
            return mana == null || mana.isPaid() || !Affordable.provablyShort(sa, payer, mana);
        } catch (RuntimeException e) {
            System.err.println("tax: couldn't tell whether " + sa.getHostCard() + " can be paid: " + e);
            return true;                                // nothing proven: Pay stays offered
        }
    }

    /** Forge's stack text, tidied: " Taxes draws a card." -> "Taxes draws a card". */
    private static String tidy(final String s) {
        String out = CARD_ID.matcher(HumanSeat.clean(s)).replaceAll("").trim();
        while (out.endsWith(".")) {
            out = out.substring(0, out.length() - 1).trim();
        }
        return out;
    }

    /** "you create a Treasure token" said of the card's controller: "Caesar creates a Treasure token". */
    private static String theirs(final String clause, final String controller) {
        final Matcher m = Pattern.compile("(?i)^you\\s+(\\S+)(.*)$").matcher(clause);
        if (!m.matches() || controller.isEmpty()) {
            return clause;
        }
        final String verb = m.group(1);
        final String said = switch (verb.toLowerCase()) {
            case "may", "can", "must" -> verb;
            case "have" -> "has";
            default -> verb.matches(".*(s|sh|ch|x)") ? verb + "es"
                    : verb.matches(".*[^aeiou]y") ? verb.substring(0, verb.length() - 1) + "ies" : verb + "s";
        };
        return controller + " " + said + m.group(2);
    }
}
