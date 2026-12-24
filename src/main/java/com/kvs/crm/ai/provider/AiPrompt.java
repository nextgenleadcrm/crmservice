package com.kvs.crm.ai.provider;

import java.util.List;

/**
 * One model call. {@code stableSystem} is the same on every call of a tenant, so a provider can cache it;
 * {@code dynamicSystem} changes (opening hours, branch, knowledge) and always comes after it. The turns start and end with the
 * customer. toString never shows the text.
 */
public record AiPrompt(String stableSystem, String dynamicSystem, List<Turn> turns) {

    public enum Role { CUSTOMER, AGENT }

    public record Turn(Role role, String text) {
        @Override
        public String toString() {
            return "Turn[" + role + "]";
        }
    }

    @Override
    public String toString() {
        return "AiPrompt[turns=" + turns.size() + "]";
    }
}
