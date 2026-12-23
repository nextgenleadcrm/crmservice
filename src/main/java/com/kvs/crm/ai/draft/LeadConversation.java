package com.kvs.crm.ai.draft;

import com.kvs.crm.ai.provider.AiPrompt.Role;
import com.kvs.crm.ai.provider.AiPrompt.Turn;
import com.kvs.crm.web.ApiException;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Turns a lead's stored messages into what the model may see (plan 21, decision 6): the words only. A file becomes a
 * placeholder, and the names and the phone number we know are taken out, since our own templates greet a patient by name.
 */
final class LeadConversation {

    static final int MAX_CHARS = 2000;

    /** One stored message, as in the messages table */
    record Stored(String senderType, String contentType, String text) {
        @Override
        public String toString() {
            return "Stored[" + senderType + ", " + contentType + "]";
        }
    }

    private LeadConversation() {
    }

    /**
     * @param messages oldest first
     * @param names    names to take out: the contact's and the owner's; null and very short ones are skipped
     * @param phone    the contact's number, or null
     */
    static List<Turn> turns(List<Stored> messages, List<String> names, String phone) {
        List<Stored> kept = new ArrayList<>(messages);
        // The bot's own lines after the customer's last message ("we will call you") are not an answer to it
        while (!kept.isEmpty() && kept.get(kept.size() - 1).senderType().equals("bot")) {
            kept.remove(kept.size() - 1);
        }
        if (kept.stream().noneMatch(m -> m.senderType().equals("customer"))) {
            throw ApiException.conflict("no_messages", "The customer has not written anything yet.");
        }
        if (!kept.get(kept.size() - 1).senderType().equals("customer")) {
            throw ApiException.conflict("already_answered", "The customer has not written since the last reply.");
        }
        List<Pattern> private_ = privateParts(names, phone);
        return kept.stream()
                .map(m -> new Turn(m.senderType().equals("customer") ? Role.CUSTOMER : Role.AGENT, words(m, private_)))
                .toList();
    }

    private static String words(Stored m, List<Pattern> privateParts) {
        String text = m.text() == null ? "" : m.text().strip();
        for (Pattern p : privateParts) {
            text = p.matcher(text).replaceAll("[removed]");
        }
        if (text.length() > MAX_CHARS) {
            text = text.substring(0, MAX_CHARS);
        }
        String file = switch (m.contentType()) {
            case "image", "document", "audio", "video", "location" -> "[" + m.contentType() + "]";
            default -> text.isEmpty() ? "[message]" : "";
        };
        return (file + " " + text).strip();
    }

    private static List<Pattern> privateParts(List<String> names, String phone) {
        List<Pattern> out = new ArrayList<>();
        for (String name : names) {
            if (name != null && name.strip().length() >= 3) {
                // Whole words only, in any script: "Ravi" is not taken out of "Ravindra"
                out.add(Pattern.compile("(?<![\\p{L}\\p{M}])" + Pattern.quote(name.strip()) + "(?![\\p{L}\\p{M}])",
                        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
            }
        }
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        if (digits.length() >= 10) {
            // The last ten digits, however they are spaced, with or without +91
            String spaced = String.join("[\\s-]?", digits.substring(digits.length() - 10).split(""));
            out.add(Pattern.compile("(?:\\+?91[\\s-]?|0)?" + spaced));
        }
        return out;
    }
}
