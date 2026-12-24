package com.kvs.crm.ai.knowledge;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a customer's question into a Postgres full-text query that matches any of its words. Common words are left out, since they
 * are in every document, and a few hospital words also search for their other-language forms, so a Hindi or Hinglish question can
 * find an English document.
 */
final class SearchWords {

    private static final int MAX_WORDS = 40;
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+");
    /** [image], [removed] and the like: our own marks, not the customer's words */
    private static final Pattern MARK = Pattern.compile("\\[[a-z]+]");

    /** Words that ask for the same thing. In the form {@link #base} gives. */
    private static final List<Set<String>> SAME = List.of(
            words("time timing hour open close when samay baje kab khulta khulti समय बजे कब खुलता खुलती टाइम टाइमिंग"),
            words("visit visiting visitor milne milna मिलने मिलना"),
            words("fee price cost charge rate kharcha kharch paisa paise फीस फ़ीस शुल्क खर्च कीमत पैसे"),
            words("address location direction where kahan kaha pata पता कहाँ कहां"),
            words("doctor डॉक्टर डाक्टर चिकित्सक"),
            words("parking पार्किंग"),
            words("insurance cashless mediclaim bima बीमा कैशलेस"),
            words("department speciality vibhag विभाग"),
            words("report रिपोर्ट"),
            words("test lab janch jaanch जांच जाँच टेस्ट"),
            words("ambulance एम्बुलेंस"),
            words("appointment booking अपॉइंटमेंट"));

    private static final Set<String> COMMON = words("a an the i me my we our you your he she it its they them this that these those is are was were be been am do doe did "
            + "have has had can could will would shall should may to of in on at for from with by and or but if so as not no yes what which who whom why how "
            + "much many any some there here please tell want need know get give hi hello hey thank thanks ok okay sir madam hospital "
            + "hai hain ho hota hoti tha thi ka ki ke ko se me mein main mera meri mere aap aapka aapke aapki hum humein mujhe kya kaun kaise kitna kitne kitni "
            + "aur ya bhi par pe tak nahi nahin haan ji kar karo karna karne do de dena bhej batao bataiye chahiye namaste "
            + "है हैं हो होता होती था थी का की के को से में मैं मेरा मेरी मेरे आप आपका आपके आपकी हम हमें मुझे क्या कौन कैसे कितना कितने कितनी "
            + "और या भी पर तक नहीं हाँ हां जी कर करना करने दो दे दें यह वह ये वे इस उस बताएं बताइए चाहिए नमस्ते अस्पताल");

    private SearchWords() {
    }

    private static Set<String> words(String list) {
        return new LinkedHashSet<>(List.of(normal(list).split(" ")));
    }

    /** The query for to_tsquery, or null when the question has no word to search for. Only letters, digits and our operators. */
    static String query(String question) {
        Set<String> words = new LinkedHashSet<>();
        Matcher m = WORD.matcher(MARK.matcher(normal(question)).replaceAll(" "));
        while (m.find() && words.size() < MAX_WORDS) {
            String word = base(m.group());
            Set<String> same = SAME.stream().filter(s -> s.contains(word)).findFirst().orElse(null);
            if (same != null) {
                words.addAll(same);
            } else if (!COMMON.contains(word) && (word.length() > 1 || Character.isDigit(word.charAt(0)))) {
                words.add(word);
            }
        }
        // A word of three letters or more also finds its longer forms: fee finds fees
        return words.isEmpty() ? null : String.join(" | ", words.stream().map(w -> w.length() < 3 ? w : w + ":*").toList());
    }

    /** One way to write each letter, so a Hindi word typed in two ways is the same word. Documents are stored like this too. */
    static String normal(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC);
    }

    private static String base(String word) {
        String lower = word.toLowerCase(Locale.ROOT);
        boolean plural = lower.length() > 3 && lower.endsWith("s") && !lower.endsWith("ss");
        return plural ? lower.substring(0, lower.length() - 1) : lower;
    }
}
