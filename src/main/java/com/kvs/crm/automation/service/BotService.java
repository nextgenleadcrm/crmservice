package com.kvs.crm.automation.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.business.BusinessSettings;
import com.kvs.crm.channel.service.ContactMessenger;
import com.kvs.crm.routing.service.RoutingEngine;
import com.kvs.crm.sales.service.LeadBranch;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The qualifying bot for a new lead: asks for the language (buttons), then the product (list), then, when the tenant has 2
 * or more active branches, the branch (list), then the doctor (list), and routes the lead. Numbers belong to the tenant, so
 * the branch answer moves the lead to that branch (docs/plans/10-multiple-numbers.md, decision 5). The branch comes before
 * the doctor because a doctor works at one branch: the doctors offered are those of the product at the lead's branch, and
 * one such doctor is given without a question (the same order and rules as the Lead intake flow, plan 16).
 * It routes early when the customer types free text or stays silent for two minutes. A send failure routes at once.
 * State lives in bot_session: ASK_LANGUAGE, ASK_PRODUCT, ASK_BRANCH, ASK_DOCTOR, DONE.
 */
@Slf4j
@Service
public class BotService {

    public static final Duration ANSWER_WINDOW = Duration.ofMinutes(2);
    static final int MAX_PRODUCT_ROWS = 10;
    static final int MAX_BRANCH_ROWS = 10;
    static final int MAX_DOCTOR_ROWS = 10;
    static final String DOCTOR_QUESTION = "Which doctor would you like to see?";
    /** The question for a business that is not a hospital (docs/plans/40-business-type.md) */
    static final String PERSON_QUESTION = "Who would you like to see?";
    static final String CHOOSE = "Choose";
    static final String CHOOSE_HI = "चुनें";

    private record Session(UUID contactId, UUID dealId, UUID conversationId, String step) {
    }

    /** The questions after the language, in the order they are asked */
    private enum Question { PRODUCT, BRANCH, DOCTOR }

    /** What happened to one question: sent (the bot waits for the answer), not needed, or the send failed */
    private enum Ask { ASKED, SKIPPED, FAILED }

    private final JdbcTemplate jdbc;
    private final ContactMessenger messenger;
    private final RoutingEngine routing;
    private final BotSettingsService settings;
    private final LeadBranch leadBranch;
    private final FlowEngine flows;
    private final FlowSettingsService flowSettings;
    private final BusinessSettings business;

    public BotService(JdbcTemplate jdbc, ContactMessenger messenger, RoutingEngine routing, BotSettingsService settings,
                      LeadBranch leadBranch, FlowEngine flows, FlowSettingsService flowSettings, BusinessSettings business) {
        this.business = business;
        this.flows = flows;
        this.flowSettings = flowSettings;
        this.leadBranch = leadBranch;
        this.jdbc = jdbc;
        this.messenger = messenger;
        this.routing = routing;
        this.settings = settings;
    }

    /**
     * Starts the bot for a new lead. Returns false when the first question could not be sent, and the caller should route
     * the lead at once.
     */
    /** Whether flows answer new leads and this lead's flow sends the after-hours reply itself (a condition on business.open) */
    public boolean flowHandlesAfterHours(UUID dealId) {
        return flowSettings.useFlows() && flows.handlesAfterHours(dealId);
    }

    public boolean start(UUID contactId, UUID dealId, UUID conversationId, Instant now) {
        if (flowSettings.useFlows()) {
            // Plan 16: the active new-lead flow ("Lead intake") asks instead of the fixed questions below
            return flows.startNewLead(contactId, dealId, conversationId, now);
        }
        BotSettingsService.Texts texts = settings.current();
        String body = texts.languageQuestion();
        String metaId;
        try {
            metaId = messenger.sendButtons(contactId, body, List.of(
                    button("lang:en", texts.labelEnglish()),
                    button("lang:hi", texts.labelHindi()),
                    button("lang:other", texts.labelOther())));
        } catch (RuntimeException e) {
            log.warn("Bot could not send the language question, routing the lead now: {}", e.getMessage());
            return false;
        }
        messenger.recordBotMessage(conversationId, "interactive", body, metaId, now);
        Timestamp at = Timestamp.from(now);
        jdbc.update("INSERT INTO bot_session (contact_id, tenant_id, deal_id, step, answers, started_at, updated_at) "
                + "VALUES (?, ?, ?, 'ASK_LANGUAGE', '{}'::jsonb, ?, ?) "
                + "ON CONFLICT (contact_id) DO UPDATE SET deal_id = EXCLUDED.deal_id, tenant_id = EXCLUDED.tenant_id, "
                + "step = 'ASK_LANGUAGE', answers = '{}'::jsonb, started_at = EXCLUDED.started_at, updated_at = EXCLUDED.updated_at",
                contactId, tenant(), dealId, at, at);
        return true;
    }

    /** A customer reply during an open bot session. replyId is the button or list row they picked, or null for free text. */
    public void onCustomerReply(UUID contactId, String replyId, Instant now) {
        onCustomerReply(contactId, replyId, null, now);
    }

    /**
     * A customer reply: replyId is the button or row tapped (or null), text is what they typed when the message is a plain
     * text (or null). A flow's collect_input step reads the text; the bot reads only taps.
     */
    public void onCustomerReply(UUID contactId, String replyId, String text, Instant now) {
        if (flows.onCustomerReply(contactId, replyId, text, now)) {
            return; // the contact is in a flow (plan 16), whichever engine is switched on now
        }
        Session session = openSession(contactId).orElse(null);
        if (session == null) {
            return;
        }
        if ("ASK_LANGUAGE".equals(session.step()) && replyId != null && replyId.startsWith("lang:")) {
            String code = replyId.substring("lang:".length());
            String language = "other".equals(code) ? null : code;
            jdbc.update("UPDATE contacts SET language = ?, updated_at = ? WHERE id = ?",
                    language, Timestamp.from(now), contactId);
            if (askNext(session, now, Question.PRODUCT, Question.BRANCH, Question.DOCTOR)) {
                return;
            }
        } else if ("ASK_PRODUCT".equals(session.step()) && replyId != null && replyId.startsWith("prod:")) {
            jdbc.update("UPDATE deals SET product = ?, updated_at = ? WHERE id = ?",
                    replyId.substring("prod:".length()), Timestamp.from(now), session.dealId());
            if (askNext(session, now, Question.BRANCH, Question.DOCTOR)) {
                return;
            }
        } else if ("ASK_BRANCH".equals(session.step()) && replyId != null && replyId.startsWith("branch:")) {
            try {
                leadBranch.move(session.dealId(), UUID.fromString(replyId.substring("branch:".length())), now);
            } catch (IllegalArgumentException e) {
                log.warn("Bot got a branch reply it could not read: {}", replyId);
            }
            if (askNext(session, now, Question.DOCTOR)) {
                return;
            }
        } else if ("ASK_DOCTOR".equals(session.step()) && replyId != null && replyId.startsWith("doc:")) {
            // Only an active doctor of the product at the lead's branch is accepted; anything else leaves the lead without one
            jdbc.update("UPDATE deals SET doctor_id = (SELECT d.id FROM doctor d JOIN deals x ON x.id = ? "
                            + "WHERE d.id = CAST(? AS uuid) AND d.active AND " + FlowEngine.DOCTOR_OF_PRODUCT
                            + " AND d.branch_id = x.branch_id), updated_at = ? WHERE id = ?",
                    session.dealId(), uuidOrNull(replyId.substring("doc:".length())), Timestamp.from(now), session.dealId());
        }
        // Anything else (free text, an unexpected button, the last answer, or a failed send) routes with what we have
        finish(session, now);
    }

    /**
     * Asks the first of these questions that is needed, in order. True when one was sent and the bot waits for the answer;
     * false when none was needed or a send failed, and the lead should be routed now.
     */
    private boolean askNext(Session session, Instant now, Question... questions) {
        for (Question question : questions) {
            Ask result = switch (question) {
                case PRODUCT -> askProduct(session, now);
                case BRANCH -> askBranch(session, now);
                case DOCTOR -> askDoctor(session, now);
            };
            if (result == Ask.ASKED) {
                return true;
            }
            if (result == Ask.FAILED) {
                return false;
            }
        }
        return false;
    }

    /** Routes the leads whose bot or flow has been silent too long (ANSWER_WINDOW, or the flow's timeout). Returns how many. */
    public int expireStale(Instant now) {
        int flowRuns = flows.expireStale(now);
        List<Session> stale = jdbc.query(
                "SELECT b.contact_id, b.deal_id, d.conversation_id, b.step FROM bot_session b "
                        + "JOIN deals d ON d.id = b.deal_id WHERE b.step <> 'DONE' AND b.updated_at < ?",
                (rs, i) -> new Session(rs.getObject("contact_id", UUID.class), rs.getObject("deal_id", UUID.class),
                        rs.getObject("conversation_id", UUID.class), rs.getString("step")),
                Timestamp.from(now.minus(ANSWER_WINDOW)));
        for (Session session : stale) {
            finish(session, now);
        }
        return stale.size() + flowRuns;
    }

    /** Asks which product, in name order (as the Bot page shows them). Skipped with no products. */
    private Ask askProduct(Session session, Instant now) {
        List<Map<String, String>> rows = jdbc.query(
                "SELECT code, label FROM skill WHERE type = 'PRODUCT' ORDER BY label LIMIT ?",
                (rs, i) -> button("prod:" + rs.getString("code"), truncate(rs.getString("label"), 24)),
                MAX_PRODUCT_ROWS);
        if (rows.isEmpty()) {
            return Ask.SKIPPED;
        }
        String body = question(session, settings.current().productQuestion(), BotSettingsService.Texts.DEFAULTS.productQuestion(),
                FlowSettingsService.PRODUCT_QUESTION_HI);
        return sendList(session, now, "ASK_PRODUCT", body, rows, "product");
    }

    /** Asks "Which branch?" when the tenant has 2 or more active branches */
    private Ask askBranch(Session session, Instant now) {
        List<Map<String, Object>> branches = leadBranch.activeBranches();
        if (branches.size() < 2) {
            return Ask.SKIPPED;
        }
        List<Map<String, String>> rows = branches.stream().limit(MAX_BRANCH_ROWS)
                .map(b -> button("branch:" + b.get("id"), truncate(String.valueOf(b.get("name")), 24)))
                .toList();
        String body = question(session, settings.current().branchQuestion(), BotSettingsService.Texts.DEFAULT_BRANCH_QUESTION,
                FlowSettingsService.BRANCH_QUESTION_HI);
        return sendList(session, now, "ASK_BRANCH", body, rows, "branch");
    }

    /**
     * Asks which doctor, from the active doctors of the lead's product (by its code) at the lead's branch. With exactly one
     * such doctor the lead is given that doctor without asking. Skipped with none (or no product).
     */
    private Ask askDoctor(Session session, Instant now) {
        List<Map<String, String>> rows = jdbc.query(
                "SELECT d.id, d.name FROM doctor d JOIN deals x ON x.id = ? "
                        + "WHERE d.active AND " + FlowEngine.DOCTOR_OF_PRODUCT + " AND d.branch_id = x.branch_id "
                        + "ORDER BY d.name LIMIT ?",
                (rs, i) -> button("doc:" + rs.getString("id"), truncate(rs.getString("name"), 24)),
                session.dealId(), MAX_DOCTOR_ROWS);
        if (rows.isEmpty()) {
            return Ask.SKIPPED;
        }
        if (rows.size() == 1) {
            jdbc.update("UPDATE deals SET doctor_id = CAST(? AS uuid), updated_at = ? WHERE id = ?",
                    rows.get(0).get("id").substring("doc:".length()), Timestamp.from(now), session.dealId());
            return Ask.SKIPPED;
        }
        String en = business.ask(DOCTOR_QUESTION, PERSON_QUESTION);
        return sendList(session, now, "ASK_DOCTOR", question(session, en, en, business.ask(FlowSettingsService.DOCTOR_QUESTION_HI, FlowSettingsService.PERSON_QUESTION_HI)),
                rows, "doctor");
    }

    /**
     * The question in the customer's language. The Hindi wording is used only for a Hindi customer while the admin has kept
     * the built-in English (the same rule as the Lead intake flow); a changed English text is sent as it is.
     */
    private String question(Session session, String adminText, String defaultEn, String hi) {
        return "hi".equals(languageOf(session.contactId())) && adminText.equals(defaultEn) ? hi : adminText;
    }

    private String languageOf(UUID contactId) {
        List<String> rows = jdbc.queryForList("SELECT language FROM contacts WHERE id = ?", String.class, contactId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Sends one list question and moves the session to its step. FAILED when Meta refused it: the lead is routed now. */
    private Ask sendList(Session session, Instant now, String step, String body, List<Map<String, String>> rows, String what) {
        String metaId;
        try {
            String choose = "hi".equals(languageOf(session.contactId())) ? CHOOSE_HI : CHOOSE;
            metaId = messenger.sendList(session.contactId(), body, choose, rows);
        } catch (RuntimeException e) {
            log.warn("Bot could not send the {} list, routing the lead now: {}", what, e.getMessage());
            return Ask.FAILED;
        }
        messenger.recordBotMessage(session.conversationId(), "interactive", body, metaId, now);
        jdbc.update("UPDATE bot_session SET step = ?, updated_at = ? WHERE contact_id = ?",
                step, Timestamp.from(now), session.contactId());
        return Ask.ASKED;
    }

    /** Marks the session done and routes the lead, unless the lead was closed or already has an owner */
    private void finish(Session session, Instant now) {
        jdbc.update("UPDATE bot_session SET step = 'DONE', updated_at = ? WHERE contact_id = ?",
                Timestamp.from(now), session.contactId());
        Boolean unowned = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM deals WHERE id = ? AND status = 'open' AND assigned_to IS NULL)",
                Boolean.class, session.dealId());
        if (Boolean.TRUE.equals(unowned)) {
            routing.route(session.dealId(), Set.of(), "NEW", now);
        }
    }

    private java.util.Optional<Session> openSession(UUID contactId) {
        return jdbc.query(
                        "SELECT b.contact_id, b.deal_id, d.conversation_id, b.step FROM bot_session b "
                                + "JOIN deals d ON d.id = b.deal_id WHERE b.contact_id = ? AND b.step <> 'DONE'",
                        (rs, i) -> new Session(rs.getObject("contact_id", UUID.class), rs.getObject("deal_id", UUID.class),
                                rs.getObject("conversation_id", UUID.class), rs.getString("step")),
                        contactId)
                .stream().findFirst();
    }

    private static Map<String, String> button(String id, String title) {
        return Map.of("id", id, "title", title);
    }

    /** The text when it is a UUID, else null (a crafted reply then matches no doctor instead of failing the query) */
    private static String uuidOrNull(String s) {
        try {
            return UUID.fromString(s).toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String tenant() {
        return TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
    }
}
