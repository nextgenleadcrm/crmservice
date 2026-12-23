package com.kvs.crm.ai.prompt;

/**
 * The fixed texts of the agent, in English and Hindi: the line that says it is automated, and the emergency text. An admin can
 * replace each one; these are the built-in wordings. The model never writes them.
 */
public record AgentTexts(String disclosureEn, String disclosureHi, String emergencyEn, String emergencyHi) {

    public static final AgentTexts DEFAULTS = new AgentTexts(
            "You are chatting with our automated assistant. A member of our team can take over at any time.",
            "आप हमारे ऑटोमेटेड असिस्टेंट से बात कर रहे हैं। हमारी टीम का कोई सदस्य कभी भी बातचीत संभाल सकता है।",
            "This may be an emergency. Please call 112 or 108 now, or go to the nearest hospital emergency department.",
            "यह आपातकालीन स्थिति हो सकती है। कृपया अभी 112 या 108 पर कॉल करें, या नज़दीकी अस्पताल के आपातकालीन विभाग में जाएँ।");

    /** Each blank text replaced by the built-in one */
    public static AgentTexts orDefaults(String disclosureEn, String disclosureHi, String emergencyEn, String emergencyHi) {
        return new AgentTexts(or(disclosureEn, DEFAULTS.disclosureEn), or(disclosureHi, DEFAULTS.disclosureHi),
                or(emergencyEn, DEFAULTS.emergencyEn), or(emergencyHi, DEFAULTS.emergencyHi));
    }

    public String disclosure(String language) {
        return "hi".equals(language) ? disclosureHi : disclosureEn;
    }

    public String emergency(String language) {
        return "hi".equals(language) ? emergencyHi : emergencyEn;
    }

    private static String or(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
