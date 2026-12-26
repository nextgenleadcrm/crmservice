package com.kvs.crm.automation;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.automation.service.BotService;
import com.kvs.crm.channel.service.WhatsAppClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The bot against the real database, with Meta mocked: the language and product questions, and the routing afterwards */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class BotIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;

    @Autowired BotService bot;
    @Autowired JdbcTemplate jdbc;

    @MockBean WhatsAppClient whatsapp;

    protected UUID contact;
    private UUID conversation;
    private UUID deal;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".bot_session");
        // The built-in questions, unless a test saves its own
        jdbc.update("DELETE FROM " + SCHEMA + ".bot_settings");
        // The bot answers unless a subclass turns flows on (FlowBotIT); no flows are left from other tests
        jdbc.update("DELETE FROM " + SCHEMA + ".flow_settings");
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
        // The bot's questions go out from the tenant's default WhatsApp number (the client is mocked, so no token is needed)
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config");
        jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_config (phone_number_id, waba_id, access_token_enc, is_default, updated_by) "
                + "VALUES ('100000000000009', '200000000000009', 'unused-in-tests', true, "
                + "(SELECT id FROM common.users WHERE email = 'admin@test'))");
        jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label) "
                + "VALUES ('WHATSAPP', '1472233762638906', ?, 'test') ON CONFLICT DO NOTHING", TENANT);
        contact = contact(jdbc, "+919900000555", null);
        conversation = jdbc.queryForObject(
                "INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_inbound_at) VALUES (?, ?, ?, ?) RETURNING id",
                UUID.class, TENANT, contact, com.kvs.crm.routing.RoutingFixtures.MAIN_BRANCH, Timestamp.from(NOW));
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        when(whatsapp.sendButtons(anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.BTN1");
        when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.LST1");
    }

    /** False here: the bot answers. FlowBotIT turns the flows on. */
    protected boolean flowsOn() {
        return false;
    }

    /** Where the customer is: ASK_LANGUAGE, ASK_PRODUCT, ASK_DOCTOR, ASK_BRANCH or DONE */
    protected String step() {
        return jdbc.queryForObject("SELECT step FROM " + SCHEMA + ".bot_session WHERE contact_id = ?", String.class, contact);
    }

    private UUID owner() {
        return jdbc.queryForObject("SELECT assigned_to FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
    }

    @Test
    void startAsksTheLanguageAndDoesNotRouteYet() {
        boolean started = TenantContext.callAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));

        assertThat(started).isTrue();
        verify(whatsapp).sendButtons(anyString(), anyString(), anyString(), anyList());
        assertThat(step()).isEqualTo("ASK_LANGUAGE");
        assertThat(owner()).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".messages WHERE sender_type = 'bot'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void hindiThenProductRoutesToTheRepWhoSpeaksIt() {
        TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:hi", NOW));
        assertThat(jdbc.queryForObject("SELECT language FROM " + SCHEMA + ".contacts WHERE id = ?", String.class, contact)).isEqualTo("hi");
        assertThat(step()).isEqualTo("ASK_PRODUCT");
        verify(whatsapp, times(1)).sendList(anyString(), anyString(), anyString(), anyString(), anyList());

        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "prod:product-a", NOW));
        assertThat(step()).isEqualTo("DONE");
        assertThat(jdbc.queryForObject("SELECT product FROM " + SCHEMA + ".deals WHERE id = ?", String.class, deal)).isEqualTo("product-a");
        // Only Kiran has both Hindi and Product A in the seed
        assertThat(owner()).isEqualTo(KIRAN);
    }

    @Test
    void freeTextRoutesWithWhatWeHave() {
        TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, null, NOW));

        assertThat(step()).isEqualTo("DONE");
        assertThat(owner()).isNotNull();
        assertThat(jdbc.queryForObject("SELECT language FROM " + SCHEMA + ".contacts WHERE id = ?", String.class, contact)).isNull();
    }

    @Test
    void aHindiCustomerIsAskedInHindiWhileTheBuiltInTextsAreKept() {
        // The bot keeps its Hindi wording (plan 19); a flow sends one text to everyone (plan 16)
        org.junit.jupiter.api.Assumptions.assumeFalse(flowsOn());
        TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:hi", NOW));

        verify(whatsapp).sendList(anyString(), anyString(), eq("आप किस उत्पाद में रुचि रखते हैं?"), eq("चुनें"), anyList());
    }

    @Test
    void anEnglishCustomerIsAskedInEnglish() {
        TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:en", NOW));

        verify(whatsapp).sendList(anyString(), anyString(), eq("Which product are you interested in?"), eq("Choose"), anyList());
    }

    @Test
    void aChangedQuestionIsSentAsTypedEvenToAHindiCustomer() {
        // The flow copies the texts when it is made (in FlowBotIT, before this test runs), so only the bot reads them now
        org.junit.jupiter.api.Assumptions.assumeFalse(flowsOn());
        jdbc.update("DELETE FROM " + SCHEMA + ".bot_settings");
        jdbc.update("INSERT INTO " + SCHEMA + ".bot_settings (tenant_id, language_question, label_english, label_hindi, label_other, "
                + "product_question, branch_question, updated_at, updated_by) VALUES (?, 'Hi!', 'English', 'Hindi', 'Other', "
                + "'Pick one product', 'Which branch?', ?, (SELECT id FROM common.users WHERE email = 'admin@test'))",
                TENANT, Timestamp.from(NOW));
        TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));

        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:hi", NOW));

        verify(whatsapp).sendList(anyString(), anyString(), eq("Pick one product"), eq("चुनें"), anyList());
    }

    @Test
    void silentCustomerIsRoutedAfterTheAnswerWindow() {
        TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));

        int early = TenantContext.callAs(TENANT, () -> bot.expireStale(NOW.plus(Duration.ofMinutes(1))));
        assertThat(early).isZero();
        assertThat(owner()).isNull();

        int late = TenantContext.callAs(TENANT, () -> bot.expireStale(NOW.plus(Duration.ofMinutes(3))));
        assertThat(late).isEqualTo(1);
        assertThat(step()).isEqualTo("DONE");
        assertThat(owner()).isNotNull();
    }

    // ---- "Which doctor?" (after the product; the doctor's speciality is the product code) ----

    private UUID doctor(String name, String speciality) {
        return doctorAt(name, speciality, MAIN_BRANCH);
    }

    private UUID doctorAt(String name, String speciality, UUID branch) {
        return jdbc.queryForObject("INSERT INTO " + SCHEMA + ".doctor (tenant_id, name, speciality, branch_id) VALUES (?, ?, ?, ?) RETURNING id",
                UUID.class, TENANT, name, speciality, branch);
    }

    private UUID doctorOfLead() {
        return jdbc.queryForObject("SELECT doctor_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal);
    }

    /** Removes the doctors of one test speciality, and the links to them, after the test */
    private void dropDoctors(String speciality) {
        jdbc.update("DELETE FROM " + SCHEMA + ".rep_doctor WHERE doctor_id IN (SELECT id FROM " + SCHEMA + ".doctor WHERE speciality = ?)",
                speciality);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET doctor_id = NULL WHERE doctor_id IN (SELECT id FROM " + SCHEMA
                + ".doctor WHERE speciality = ?)", speciality);
        jdbc.update("DELETE FROM " + SCHEMA + ".doctor WHERE speciality = ?", speciality);
    }

    @Test
    void theDoctorIsAskedAfterTheProductAndTheLeadGoesToTheDoctorsRep() {
        String speciality = "test-doctor-speciality";
        dropDoctors(speciality);
        try {
            when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.LST1", "wamid.LST2");
            UUID anjali = doctor("Dr Test Anjali", speciality);
            doctor("Dr Test Rakesh", speciality);
            jdbc.update("INSERT INTO " + SCHEMA + ".rep_doctor (user_id, doctor_id, tenant_id) VALUES (?, ?, ?)", DIVYA, anjali, TENANT);
            TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));
            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:en", NOW));

            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "prod:" + speciality, NOW));
            assertThat(step()).isEqualTo("ASK_DOCTOR");
            verify(whatsapp, times(2)).sendList(anyString(), anyString(), anyString(), anyString(), anyList());

            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "doc:" + anjali, NOW));
            assertThat(step()).isEqualTo("DONE");
            assertThat(jdbc.queryForObject("SELECT doctor_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal)).isEqualTo(anjali);
            assertThat(owner()).isEqualTo(DIVYA);
        } finally {
            dropDoctors(speciality);
        }
    }

    @Test
    void aSingleDoctorOfTheProductIsGivenWithoutAsking() {
        String speciality = "test-single-doctor";
        dropDoctors(speciality);
        try {
            UUID only = doctor("Dr Test Only", speciality);
            TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));
            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:en", NOW));

            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "prod:" + speciality, NOW));

            assertThat(step()).isEqualTo("DONE");
            assertThat(jdbc.queryForObject("SELECT doctor_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal)).isEqualTo(only);
            verify(whatsapp, times(1)).sendList(anyString(), anyString(), anyString(), anyString(), anyList());
        } finally {
            dropDoctors(speciality);
        }
    }

    @Test
    void aDoctorWhoseSpecialityIsTheProductNameIsOffered() {
        // The product's code is made from its name ("Bot test care" -> bot-test-care), so the two match
        String speciality = "Bot test care";
        dropDoctors(speciality);
        try {
            when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.LST1", "wamid.LST2");
            doctor("Dr Test Name One", speciality);
            doctor("Dr Test Name Two", speciality);
            TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));
            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:en", NOW));

            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "prod:bot-test-care", NOW));

            assertThat(step()).isEqualTo("ASK_DOCTOR");
        } finally {
            dropDoctors(speciality);
        }
    }

    // ---- "Which branch?" (numbers belong to the tenant, so the customer picks the branch) ----

    /** A second active branch for one test. The leads are cleaned first, because they point at it. */
    private UUID withSecondBranch(Runnable test) {
        jdbc.update("DELETE FROM " + SCHEMA + ".branch WHERE code = 'TEST-SECOND'");
        UUID second = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".branch (tenant_id, code, name) VALUES (?, 'TEST-SECOND', 'Second') "
                + "RETURNING id", UUID.class, TENANT);
        try {
            test.run();
        } finally {
            cleanLeads(jdbc);
            jdbc.update("DELETE FROM " + SCHEMA + ".bot_session");
            jdbc.update("DELETE FROM " + SCHEMA + ".branch WHERE code = 'TEST-SECOND'");
        }
        return second;
    }

    private UUID branchOf(String table, UUID id) {
        return jdbc.queryForObject("SELECT branch_id FROM " + SCHEMA + "." + table + " WHERE id = ?", UUID.class, id);
    }

    @Test
    void withOneBranchTheBotDoesNotAskForTheBranch() {
        TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));
        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:en", NOW));
        TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "prod:product-a", NOW));

        assertThat(step()).isEqualTo("DONE");
        verify(whatsapp, times(1)).sendList(anyString(), anyString(), anyString(), anyString(), anyList());
    }

    @Test
    void withTwoBranchesTheBotAsksAndMovesTheLeadAndItsConversation() {
        withSecondBranch(() -> {
            UUID second = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".branch WHERE code = 'TEST-SECOND'", UUID.class);
            // Two lists go out (product, then branch), each with its own message id
            when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.LST1", "wamid.LST2");
            TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));
            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:en", NOW));
            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "prod:product-a", NOW));
            assertThat(step()).isEqualTo("ASK_BRANCH");
            verify(whatsapp, times(2)).sendList(anyString(), anyString(), anyString(), anyString(), anyList());

            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "branch:" + second, NOW));

            assertThat(step()).isEqualTo("DONE");
            assertThat(branchOf("deals", deal)).isEqualTo(second);
            assertThat(branchOf("conversations", conversation)).isEqualTo(second);
            // Nobody works at the new branch, but the reps come from the lead's number, not its branch (plan 35)
            assertThat(owner()).isNotNull();
        });
    }

    @Test
    void aCustomerWithAConversationInTheChosenBranchKeepsOneConversationThere() {
        withSecondBranch(() -> {
            UUID second = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".branch WHERE code = 'TEST-SECOND'", UUID.class);
            // Two lists go out (product, then branch), each with its own message id
            when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.LST1", "wamid.LST2");
            UUID earlier = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_inbound_at) "
                    + "VALUES (?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, second, Timestamp.from(NOW.minus(Duration.ofDays(3))));
            TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));
            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:en", NOW));
            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "prod:product-a", NOW));

            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "branch:" + second, NOW));

            assertThat(branchOf("deals", deal)).isEqualTo(second);
            assertThat(jdbc.queryForObject("SELECT conversation_id FROM " + SCHEMA + ".deals WHERE id = ?", UUID.class, deal)).isEqualTo(earlier);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".conversations WHERE id = ?", Integer.class, conversation)).isZero();
            // The bot's questions moved with the lead
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".messages WHERE conversation_id = ?", Integer.class, earlier))
                    .isGreaterThanOrEqualTo(3);
        });
    }

    @Test
    void theBranchIsAskedBeforeTheDoctorAndOnlyItsDoctorsAreOffered() {
        String speciality = "Bot branch care";
        withSecondBranch(() -> {
            UUID second = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".branch WHERE code = 'TEST-SECOND'", UUID.class);
            try {
                when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn("wamid.LST1", "wamid.LST2");
                doctor("Dr Test Main One", speciality);
                doctor("Dr Test Main Two", speciality);
                UUID there = doctorAt("Dr Test Second", speciality, second);
                TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));
                TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:en", NOW));

                TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "prod:bot-branch-care", NOW));
                assertThat(step()).isEqualTo("ASK_BRANCH");

                TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "branch:" + second, NOW));

                // The second branch has one doctor of the product, so it is given without a question; Main's two are not offered
                assertThat(step()).isEqualTo("DONE");
                assertThat(doctorOfLead()).isEqualTo(there);
                verify(whatsapp, times(2)).sendList(anyString(), anyString(), anyString(), anyString(), anyList());
            } finally {
                dropDoctors(speciality);
            }
        });
    }

    @Test
    void aCraftedReplyNamingADoctorAtAnotherBranchIsNotSaved() {
        String speciality = "Bot crafted care";
        withSecondBranch(() -> {
            UUID second = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".branch WHERE code = 'TEST-SECOND'", UUID.class);
            try {
                when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList()))
                        .thenReturn("wamid.LST1", "wamid.LST2", "wamid.LST3");
                UUID atMain = doctor("Dr Test Main", speciality);
                doctorAt("Dr Test Second One", speciality, second);
                doctorAt("Dr Test Second Two", speciality, second);
                TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));
                TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:en", NOW));
                TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "prod:bot-crafted-care", NOW));
                TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "branch:" + second, NOW));
                assertThat(step()).isEqualTo("ASK_DOCTOR");

                TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "doc:" + atMain, NOW));

                assertThat(step()).isEqualTo("DONE");
                assertThat(doctorOfLead()).isNull();
            } finally {
                dropDoctors(speciality);
            }
        });
    }

    @Test
    void aFailedListSendRoutesAtOnceInsteadOfAskingTheNextQuestion() {
        withSecondBranch(() -> {
            // The product list fails; the branch list would go out, but the lead is routed instead
            when(whatsapp.sendList(anyString(), anyString(), anyString(), anyString(), anyList()))
                    .thenThrow(new IllegalStateException("Meta is down")).thenReturn("wamid.LST2");
            TenantContext.runAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));

            TenantContext.runAs(TENANT, () -> bot.onCustomerReply(contact, "lang:en", NOW));

            assertThat(step()).isEqualTo("DONE");
            verify(whatsapp, times(1)).sendList(anyString(), anyString(), anyString(), anyString(), anyList());
            assertThat(owner()).isNotNull();
        });
    }

    @Test
    void aFailedSendTellsTheCallerToRouteAtOnce() {
        when(whatsapp.sendButtons(anyString(), anyString(), anyString(), anyList())).thenThrow(new IllegalStateException("Meta is down"));

        boolean started = TenantContext.callAs(TENANT, () -> bot.start(contact, deal, conversation, NOW));

        assertThat(started).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".bot_session", Integer.class)).isZero();
    }
}
