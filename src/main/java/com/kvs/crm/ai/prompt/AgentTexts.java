package com.kvs.crm.ai.prompt;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The fixed texts of the agent: the line that says it is automated, the emergency text, and the handover text, which tells the
 * customer that a person will reply. An admin can replace each one, per
 * language; these are the built-in wordings, in English, Hindi and Nepali. A text that is neither written nor built in goes out in
 * English. The model never writes them.
 *
 * @param more by language code; a text can be null in one. English and Hindi have only their handover text here: the other two
 *             have fields of their own.
 */
public record AgentTexts(String disclosureEn, String disclosureHi, String emergencyEn, String emergencyHi, Map<String, Text> more) {

    /** The texts in one language */
    public record Text(String disclosure, String emergency, String handover) {
    }

    private static final Text NONE = new Text(null, null, null);

    static final String DISCLOSURE_NE = "तपाईं हाम्रो स्वचालित सहायकसँग कुरा गर्दै हुनुहुन्छ। हाम्रो टोलीका सदस्यले जुनसुकै बेला कुराकानी सम्हाल्न सक्नुहुन्छ।";
    /** The customer may be in Nepal, where 112 and 108 are not the ambulance: that is 102 */
    static final String EMERGENCY_NE = "यो आपतकालीन अवस्था हुन सक्छ। कृपया अहिले नै फोन गर्नुहोस्: भारतमा 112 वा 108, नेपालमा 102। "
            + "वा नजिकको अस्पतालको आकस्मिक कक्षमा जानुहोस्।";
    /** No time in it: it also goes out at night */
    static final String HANDOVER_EN = "Thank you for your message. Our team will reply to you here as soon as possible.";
    static final String HANDOVER_HI = "आपके संदेश के लिए धन्यवाद। हमारी टीम जल्द से जल्द आपको यहीं जवाब देगी।";
    static final String HANDOVER_NE = "तपाईंको सन्देशका लागि धन्यवाद। हाम्रो टोलीले सकेसम्म चाँडो तपाईंलाई यहीं जवाफ दिनेछ।";

    public static final AgentTexts DEFAULTS = new AgentTexts(
            "You are chatting with our automated assistant. A member of our team can take over at any time.",
            "आप हमारे ऑटोमेटेड असिस्टेंट से बात कर रहे हैं। हमारी टीम का कोई सदस्य कभी भी बातचीत संभाल सकता है।",
            "This may be an emergency. Please call 112 or 108 now, or go to the nearest hospital emergency department.",
            "यह आपातकालीन स्थिति हो सकती है। कृपया अभी 112 या 108 पर कॉल करें, या नज़दीकी अस्पताल के आपातकालीन विभाग में जाएँ।",
            Map.of("en", new Text(null, null, HANDOVER_EN), "hi", new Text(null, null, HANDOVER_HI),
                    "ne", new Text(DISCLOSURE_NE, EMERGENCY_NE, HANDOVER_NE)));

    /** Each blank text replaced by the built-in one, where there is one */
    public static AgentTexts orDefaults(String disclosureEn, String disclosureHi, String emergencyEn, String emergencyHi, Map<String, Text> more) {
        Map<String, Text> all = new HashMap<>(DEFAULTS.more);
        more.forEach((language, own) -> {
            Text builtIn = DEFAULTS.more.getOrDefault(language, NONE);
            all.put(language, new Text(or(own.disclosure, builtIn.disclosure), or(own.emergency, builtIn.emergency), or(own.handover, builtIn.handover)));
        });
        return new AgentTexts(or(disclosureEn, DEFAULTS.disclosureEn), or(disclosureHi, DEFAULTS.disclosureHi),
                or(emergencyEn, DEFAULTS.emergencyEn), or(emergencyHi, DEFAULTS.emergencyHi), all);
    }

    public String disclosure(String language) {
        return pick(language, disclosureEn, disclosureHi, in(language).disclosure);
    }

    public String emergency(String language) {
        return pick(language, emergencyEn, emergencyHi, in(language).emergency);
    }

    public String handover(String language) {
        return or(in(language).handover, in("en").handover);
    }

    /** The language of a message the agent sent, when it starts with one of these texts; null for any other message */
    public String languageOf(String sent) {
        return Stream.concat(Stream.of("en", "hi"), more.keySet().stream().sorted()).distinct()
                .filter(l -> List.of(disclosure(l), handover(l)).stream().anyMatch(sent::startsWith)).findFirst().orElse(null);
    }

    private Text in(String language) {
        return language == null ? NONE : more.getOrDefault(language, NONE);
    }

    private static String pick(String language, String en, String hi, String other) {
        return "hi".equals(language) ? hi : or(other, en);
    }

    private static String or(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
