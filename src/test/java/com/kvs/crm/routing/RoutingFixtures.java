package com.kvs.crm.routing;

import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Shared test data for routing and outbound tests, on the real wacrm_test database. Seed users and skills stay. */
public final class RoutingFixtures {

    public static final String TENANT = "b7e2c0a4-6f1d-4a3e-9c5b-0a0c0ac0ffee";
    public static final String SCHEMA = "acmedata";
    /** The tenant's first branch, as the dev seed and the migrations create it */
    public static final UUID MAIN_BRANCH = UUID.fromString("22222222-0000-4000-8000-000000000001");
    public static final UUID MANAGER = UUID.fromString("a1000000-0000-4000-8000-000000000001");
    public static final UUID RAVI = UUID.fromString("a1000000-0000-4000-8000-000000000011");
    public static final UUID MEENA = UUID.fromString("a1000000-0000-4000-8000-000000000012");
    public static final UUID KIRAN = UUID.fromString("a1000000-0000-4000-8000-000000000013");
    public static final UUID DIVYA = UUID.fromString("a1000000-0000-4000-8000-000000000014");

    private static final AtomicInteger PHONES = new AtomicInteger(1);

    private RoutingFixtures() {
    }

    /** Removes the leads, conversations and history of earlier tests, and puts every rep back online at default caps */
    public static void cleanLeads(JdbcTemplate jdbc) {
        cleanTenantLeads(jdbc, SCHEMA);
        jdbc.execute("UPDATE " + SCHEMA + ".rep_profile SET status = 'OFFLINE', last_assigned_at = NULL, available_until = NULL");
        jdbc.update("UPDATE " + SCHEMA + ".rep_profile SET status = 'ONLINE', last_assigned_at = NULL, "
                + "max_active_leads = 30, max_new_per_hour = 8, weight = 1.00 "
                + "WHERE user_id IN (?, ?, ?, ?)", RAVI, MEENA, KIRAN, DIVYA);
    }

    /** The lead-history deletes of one tenant schema (no rep reset): the same list for every tenant a test uses */
    public static void cleanTenantLeads(JdbcTemplate jdbc, String schema) {
        jdbc.execute("DELETE FROM " + schema + ".alert");
        jdbc.execute("DELETE FROM " + schema + ".call_log");
        jdbc.execute("DELETE FROM " + schema + ".whatsapp_call");
        jdbc.execute("DELETE FROM " + schema + ".task");
        jdbc.execute("DELETE FROM " + schema + ".bot_session");
        jdbc.execute("DELETE FROM " + schema + ".flow_run_event");
        jdbc.execute("DELETE FROM " + schema + ".flow_run");
        jdbc.execute("DELETE FROM " + schema + ".appointment_event");
        jdbc.execute("DELETE FROM " + schema + ".appointment");
        jdbc.execute("DELETE FROM " + schema + ".broadcast_status_wait");
        jdbc.execute("DELETE FROM " + schema + ".broadcast_recipient");
        jdbc.execute("DELETE FROM " + schema + ".broadcast_upload");
        jdbc.execute("DELETE FROM " + schema + ".broadcast");
        jdbc.execute("DELETE FROM " + schema + ".messages");
        jdbc.execute("DELETE FROM " + schema + ".assignment");
        jdbc.execute("DELETE FROM " + schema + ".lead_routing");
        jdbc.execute("DELETE FROM " + schema + ".deals");
        jdbc.execute("DELETE FROM " + schema + ".conversations");
        jdbc.execute("DELETE FROM " + schema + ".contacts");
        jdbc.execute("DELETE FROM " + schema + ".rep_number"); // every number open to every rep
    }

    /** A WhatsApp business number of the test tenant (numbers belong to the tenant): the channel row that finds the tenant, and its config. */
    public static void tenantNumber(JdbcTemplate jdbc, String phoneNumberId, boolean isDefault) {
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label) VALUES ('WHATSAPP', ?, ?, 'test') "
                + "ON CONFLICT DO NOTHING", phoneNumberId, TENANT);
        jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_config (phone_number_id, is_default, waba_id, access_token_enc, updated_by) "
                + "VALUES (?, ?, '200000000000001', 'test-token', ?) ON CONFLICT (phone_number_id) DO NOTHING",
                phoneNumberId, isDefault && !hasDefault(jdbc), MANAGER);
    }

    /** The tenant has at most one default number: the fixtures keep to that. */
    private static boolean hasDefault(JdbcTemplate jdbc) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".whatsapp_config WHERE is_default", Integer.class);
        return n != null && n > 0;
    }

    public static String nextPhone() {
        return "+9199000" + String.format("%05d", PHONES.getAndIncrement());
    }

    public static UUID contact(JdbcTemplate jdbc, String phone, String language) {
        return jdbc.queryForObject(
                "INSERT INTO " + SCHEMA + ".contacts (tenant_id, phone, name, language) VALUES (?, ?, ?, ?) RETURNING id",
                UUID.class, TENANT, phone, "Test " + phone, language);
    }

    /** An open lead on the Leads pipeline at stage NEW, with no owner */
    public static UUID lead(JdbcTemplate jdbc, UUID contactId, String product) {
        UUID pipeline = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".pipelines WHERE code = 'LEADS'", UUID.class);
        UUID stage = jdbc.queryForObject(
                "SELECT id FROM " + SCHEMA + ".pipeline_stages WHERE pipeline_id = ? AND code = 'NEW'", UUID.class, pipeline);
        return jdbc.queryForObject(
                "INSERT INTO " + SCHEMA + ".deals (tenant_id, pipeline_id, stage_id, contact_id, branch_id, title, channel, product) "
                        + "VALUES (?, ?, ?, ?, ?, 'Test lead', 'WHATSAPP', ?) RETURNING id",
                UUID.class, TENANT, pipeline, stage, contactId, MAIN_BRANCH, product);
    }

    /** A new open lead with its own contact */
    public static UUID newLead(JdbcTemplate jdbc, String language, String product) {
        return lead(jdbc, contact(jdbc, nextPhone(), language), product);
    }

    /** Sets a lead's owner directly, as an earlier assignment would have */
    public static void owns(JdbcTemplate jdbc, UUID dealId, UUID rep) {
        jdbc.update("UPDATE " + SCHEMA + ".deals SET assigned_to = ? WHERE id = ?", rep, dealId);
    }

    /** A closed (won) lead, for history */
    public static UUID closedLead(JdbcTemplate jdbc, UUID contactId, UUID owner) {
        UUID deal = lead(jdbc, contactId, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET status = 'won', closed_at = now(), assigned_to = ? WHERE id = ?", owner, deal);
        return deal;
    }

    /** An assignment row in the past, as routing would have written it */
    public static void pastAssignment(JdbcTemplate jdbc, UUID dealId, UUID to, String reason, Instant at) {
        jdbc.update("INSERT INTO " + SCHEMA + ".assignment (tenant_id, deal_id, to_user_id, reason, created_at) VALUES (?, ?, ?, ?, ?)",
                TENANT, dealId, to, reason, Timestamp.from(at));
    }

    public static void setRep(JdbcTemplate jdbc, UUID rep, String status, int maxActive, String weight) {
        jdbc.update("UPDATE " + SCHEMA + ".rep_profile SET status = ?, max_active_leads = ?, weight = ? WHERE user_id = ?",
                status, maxActive, new BigDecimal(weight), rep);
    }

    public static void setAllReps(JdbcTemplate jdbc, String status, int maxActive, int maxNewPerHour, String weight) {
        jdbc.update("UPDATE " + SCHEMA + ".rep_profile SET status = ?, max_active_leads = ?, max_new_per_hour = ?, weight = ? "
                        + "WHERE user_id IN (?, ?, ?, ?)",
                status, maxActive, maxNewPerHour, new BigDecimal(weight), RAVI, MEENA, KIRAN, DIVYA);
    }

    /** Gives a rep n open leads, each with its own contact */
    public static void load(JdbcTemplate jdbc, UUID rep, int n) {
        for (int i = 0; i < n; i++) {
            owns(jdbc, newLead(jdbc, null, null), rep);
        }
    }
}
