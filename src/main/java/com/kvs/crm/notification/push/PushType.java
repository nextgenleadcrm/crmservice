package com.kvs.crm.notification.push;

import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;

/**
 * The alerts a phone can get (lead_mobileapp/docs/api-contract.md, §3). The texts are fixed: a push passes through Expo, Google and
 * Apple and shows on a locked screen, so it never holds a name, a number, a message or a branch.
 */
enum PushType {

    LEAD_ASSIGNED("lead.assigned", "New lead", "Reply within 5 minutes.", "leads", "/lead/", true, Duration.ofMinutes(5)),
    SLA_WARNING("lead.sla_warning", "Reply now", "A lead needs your reply within a minute.", "leads", "/lead/", true, Duration.ofMinutes(1)),
    LEAD_REASSIGNED("lead.reassigned", "Lead reassigned", "A lead was given to someone else.", "messages", "/", false, Duration.ofHours(1)),
    AVAILABILITY_OFF("availability.off", "You are offline", "A lead was not answered in time, so you stopped getting new leads.",
            "leads", "/me", true, Duration.ofHours(12)),
    LEAD_MESSAGE("lead.message", "New message", "A customer has written to you.", "messages", "/lead/", true, Duration.ofHours(1)),
    CALL_MISSED("call.missed", "Missed call", "Call the customer back within 15 minutes.", "leads", "/lead/", true, Duration.ofMinutes(15)),
    ALERT_CREATED("alert.created", "New alert", "Open Lead Desk to see it.", "alerts", "/alerts", false, Duration.ofHours(1));

    final String code;
    final String title;
    final String body;
    /** The Android channel, which the app creates */
    final String channel;
    private final String path;
    /** Wakes a sleeping phone */
    final boolean urgent;
    /** After this the alert is of no use, so it is neither sent nor delivered */
    final Duration usefulFor;

    PushType(String code, String title, String body, String channel, String path, boolean urgent, Duration usefulFor) {
        this.code = code;
        this.title = title;
        this.body = body;
        this.channel = channel;
        this.path = path;
        this.urgent = urgent;
        this.usefulFor = usefulFor;
    }

    /** The screen a tap opens */
    String url(String dealId) {
        return path.equals("/lead/") ? path + dealId : path;
    }

    static Optional<PushType> of(String code) {
        return Arrays.stream(values()).filter(t -> t.code.equals(code)).findFirst();
    }
}
