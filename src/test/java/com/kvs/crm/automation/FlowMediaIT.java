package com.kvs.crm.automation;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.automation.service.FlowEngine;
import com.kvs.crm.automation.service.FlowMedia;
import com.kvs.crm.automation.service.FlowMedia.Kind;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaGraph;
import com.kvs.crm.channel.service.WhatsAppClient;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Callable;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The flow steps' files (docs/plans/24-flow-media-steps.md): Send a picture, Send a document, the picture above Ask with buttons; upload checks, sending, reuse, clean-up */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class FlowMediaIT {

    static final Instant NOW = TestClockConfig.MONDAY_11_IST;
    static final String NUMBER = "100000000000009";
    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 13};
    static final byte[] PDF = {'%', 'P', 'D', 'F', '-', '1', '.', '4', 10, '%', 'E', 'O', 'F'};
    static final byte[] GIF = {'G', 'I', 'F', '8', '9', 'a', 1, 0, 1, 0};

    @Autowired FlowEngine flows;
    @Autowired FlowMedia images;
    @Autowired com.kvs.crm.channel.service.MediaUploads uploads;
    @Autowired JdbcTemplate jdbc;
    @MockBean WhatsAppClient whatsapp;
    @MockBean MetaGraph graph;
    @MockBean ChannelSettings settings;

    private UserRef admin;
    private UUID contact;
    private UUID conversation;
    private UUID deal;

    @BeforeEach
    void setUp() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
        jdbc.update("DELETE FROM " + SCHEMA + ".flow_media");
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_media_upload");
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_config");
        jdbc.update("INSERT INTO " + SCHEMA + ".whatsapp_config (phone_number_id, waba_id, access_token_enc, is_default, updated_by) "
                + "VALUES (?, '200000000000009', 'unused-in-tests', true, (SELECT id FROM common.users WHERE email = 'admin@test'))", NUMBER);
        admin = new UserRef(jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'admin@test'", UUID.class), "ADMIN");
        contact = contact(jdbc, "+919900000557", null);
        jdbc.update("UPDATE " + SCHEMA + ".contacts SET name = 'Asha Verma' WHERE id = ?", contact);
        conversation = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".conversations (tenant_id, contact_id, branch_id, last_inbound_at) "
                + "VALUES (?, ?, ?, ?) RETURNING id", UUID.class, TENANT, contact, MAIN_BRANCH, Timestamp.from(NOW));
        deal = lead(jdbc, contact, null);
        jdbc.update("UPDATE " + SCHEMA + ".deals SET conversation_id = ? WHERE id = ?", conversation, deal);
        when(settings.accessToken(NUMBER)).thenReturn("test-token");
        when(graph.uploadMedia(anyString(), eq("test-token"), eq(NUMBER), anyString(), eq("image/png"), any())).thenReturn("m1", "m2");
        when(graph.uploadMedia(anyString(), eq("test-token"), eq(NUMBER), anyString(), eq("application/pdf"), any())).thenReturn("d1");
        when(whatsapp.sendImage(anyString(), anyString(), anyString(), any())).thenReturn("wamid.I1", "wamid.I2");
    }

    @AfterEach
    void tearDown() {
        cleanLeads(jdbc);
        jdbc.update("DELETE FROM " + SCHEMA + ".flow");
        jdbc.update("DELETE FROM " + SCHEMA + ".flow_media");
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_media_upload");
    }

    private <T> T as(Callable<T> work) {
        return TenantContext.callAs(TENANT, () -> {
            try {
                return work.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** start → pic (send_image) → to_rep */
    private void pictureFlow(String imageId) {
        oneStepFlow("send_image", "{\"image_id\":\"" + imageId + "\",\"caption\":\"Hi {{contact.firstName}}, our clinic\",\"next\":\"to_rep\"}");
    }

    /** start → pic (the given step) → to_rep */
    private void oneStepFlow(String type, String config) {
        UUID flow = jdbc.queryForObject("INSERT INTO " + SCHEMA + ".flow (tenant_id, name, status, trigger_type, entry_node_key, fallback_policy) "
                + "VALUES (?, 'Media flow', 'ACTIVE', 'NEW_LEAD', 'start', CAST(? AS jsonb)) RETURNING id", UUID.class, TENANT,
                "{\"onUnknownReply\":\"ROUTE\",\"maxReprompts\":0,\"timeoutMinutes\":2,\"onExhaust\":\"ROUTE\"}");
        node(flow, "start", "start", "{\"next\":\"pic\"}");
        node(flow, "pic", type, config);
        node(flow, "to_rep", "route", "{}");
    }

    private void node(UUID flow, String key, String type, String config) {
        jdbc.update("INSERT INTO " + SCHEMA + ".flow_node (flow_id, node_key, node_type, config) VALUES (?, ?, ?, CAST(? AS jsonb))",
                flow, key, type, config);
    }

    private String runStatus() {
        return jdbc.queryForObject("SELECT status FROM " + SCHEMA + ".flow_run WHERE contact_id = ?", String.class, contact);
    }

    @Test
    void onlyAnAdminUploadsAndOnlyAJpgOrPngOfUpTo5Mb() {
        FlowMedia.Info info = as(() -> images.upload(admin, Kind.IMAGE, "C:\\fakepath\\Clinic front.png", PNG));
        assertThat(info.fileName()).isEqualTo("Clinic-front.png");
        assertThat(info.contentType()).isEqualTo("image/png");
        assertThat(as(() -> images.bytes(info.id())).orElseThrow()).isEqualTo(PNG);

        assertThatThrownBy(() -> as(() -> images.upload(admin, Kind.IMAGE, "a.gif", GIF))).isInstanceOf(ApiException.class).hasMessageContaining("JPG or PNG");
        byte[] big = new byte[5 * 1024 * 1024 + 1];
        System.arraycopy(PNG, 0, big, 0, PNG.length);
        assertThatThrownBy(() -> as(() -> images.upload(admin, Kind.IMAGE, "big.png", big))).isInstanceOf(ApiException.class).hasMessageContaining("5 MB");
        UserRef manager = new UserRef(UUID.randomUUID(), "MANAGER");
        assertThatThrownBy(() -> as(() -> images.upload(manager, Kind.IMAGE, "a.png", PNG))).isInstanceOf(ApiException.class);
    }

    @Test
    void thePictureIsSentWithItsCaptionAndUploadedToTheNumberOnce() {
        FlowMedia.Info info = as(() -> images.upload(admin, Kind.IMAGE, "clinic.png", PNG));
        pictureFlow(info.id().toString());

        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        verify(whatsapp).sendImage(eq(NUMBER), anyString(), eq("m1"), eq("Hi Asha, our clinic"));
        assertThat(runStatus()).isEqualTo("ROUTED");
        assertThat(jdbc.queryForObject("SELECT content_type FROM " + SCHEMA + ".messages WHERE conversation_id = ? AND sender_type = 'bot'",
                String.class, conversation)).isEqualTo("image");
        // The conversation view shows the picture: the message names the flow file
        assertThat(jdbc.queryForMap("SELECT media_url, media_type FROM " + SCHEMA + ".messages WHERE conversation_id = ? AND sender_type = 'bot'",
                conversation)).containsEntry("media_url", "flow-media:" + info.id()).containsEntry("media_type", "image/png");

        // The next send from the same number reuses Meta's media id: no second upload
        String again = as(() -> uploads.mediaId("flow_media", NUMBER, images.media(info.id(), Kind.IMAGE).orElseThrow()));
        assertThat(again).isEqualTo("m1");
        verify(graph, times(1)).uploadMedia(anyString(), anyString(), anyString(), anyString(), anyString(), any());
        assertThat(jdbc.queryForObject("SELECT media_id FROM " + SCHEMA + ".whatsapp_media_upload WHERE phone_number_id = ?",
                String.class, NUMBER)).isEqualTo("m1");
    }

    @Test
    void aPictureThatIsGoneFailsTheStepAndTheLeadGoesToARep() {
        pictureFlow(UUID.randomUUID().toString());

        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        verify(whatsapp, never()).sendImage(anyString(), anyString(), anyString(), any());
        assertThat(runStatus()).isEqualTo("FAILED");
    }

    @Test
    void aDocumentIsAPdfOfUpTo10MbAndIsSentUnderItsFileName() {
        FlowMedia.Info info = as(() -> images.upload(admin, Kind.DOCUMENT, "Price list 2027.pdf", PDF));
        assertThat(info.fileName()).isEqualTo("Price-list-2027.pdf");
        assertThat(info.contentType()).isEqualTo("application/pdf");
        assertThatThrownBy(() -> as(() -> images.upload(admin, Kind.DOCUMENT, "a.pdf", PNG))).isInstanceOf(ApiException.class).hasMessageContaining("PDF");
        assertThatThrownBy(() -> as(() -> images.upload(admin, Kind.IMAGE, "a.png", PDF))).isInstanceOf(ApiException.class).hasMessageContaining("JPG or PNG");
        byte[] big = new byte[10 * 1024 * 1024 + 1];
        System.arraycopy(PDF, 0, big, 0, PDF.length);
        assertThatThrownBy(() -> as(() -> images.upload(admin, Kind.DOCUMENT, "big.pdf", big))).isInstanceOf(ApiException.class).hasMessageContaining("10 MB");
        when(whatsapp.sendDocument(anyString(), anyString(), anyString(), anyString(), any())).thenReturn("wamid.D1");
        oneStepFlow("send_document", "{\"document_id\":\"" + info.id() + "\",\"caption\":\"Prices for {{contact.firstName}}\",\"next\":\"to_rep\"}");

        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        verify(whatsapp).sendDocument(eq(NUMBER), anyString(), eq("d1"), eq("Price-list-2027.pdf"), eq("Prices for Asha"));
        assertThat(runStatus()).isEqualTo("ROUTED");
        assertThat(jdbc.queryForObject("SELECT content_type FROM " + SCHEMA + ".messages WHERE conversation_id = ? AND sender_type = 'bot'",
                String.class, conversation)).isEqualTo("document");
    }

    @Test
    void aPictureNamedAsADocumentIsNotSentAndTheLeadGoesToARep() {
        FlowMedia.Info picture = as(() -> images.upload(admin, Kind.IMAGE, "clinic.png", PNG));
        oneStepFlow("send_document", "{\"document_id\":\"" + picture.id() + "\",\"next\":\"to_rep\"}");

        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        verify(whatsapp, never()).sendDocument(anyString(), anyString(), anyString(), anyString(), any());
        assertThat(runStatus()).isEqualTo("FAILED");
    }

    @Test
    void buttonsCanHaveAPictureAboveTheQuestion() {
        FlowMedia.Info picture = as(() -> images.upload(admin, Kind.IMAGE, "clinic.png", PNG));
        when(whatsapp.sendButtons(anyString(), anyString(), anyString(), any(), any())).thenReturn("wamid.B1");
        oneStepFlow("send_buttons", "{\"text\":\"Visit us?\",\"image_id\":\"" + picture.id() + "\","
                + "\"buttons\":[{\"reply_id\":\"yes\",\"title\":\"Yes\",\"next\":\"to_rep\"}]}");

        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));

        verify(whatsapp).sendButtons(eq(NUMBER), anyString(), eq("Visit us?"), any(), eq("m1"));
    }

    @Test
    void aPictureNoStepNamesIsRemovedADayAfterItsUpload() {
        FlowMedia.Info used = as(() -> images.upload(admin, Kind.IMAGE, "used.png", PNG));
        FlowMedia.Info unused = as(() -> images.upload(admin, Kind.IMAGE, "unused.png", PNG));
        FlowMedia.Info fresh = as(() -> images.upload(admin, Kind.IMAGE, "fresh.png", PNG));
        FlowMedia.Info pdf = as(() -> images.upload(admin, Kind.DOCUMENT, "used.pdf", PDF));
        pictureFlow(used.id().toString());
        jdbc.update("UPDATE " + SCHEMA + ".flow SET status = 'DRAFT'");
        oneStepFlow("send_document", "{\"document_id\":\"" + pdf.id() + "\",\"next\":\"to_rep\"}");
        jdbc.update("UPDATE " + SCHEMA + ".flow_media SET uploaded_at = ? WHERE id IN (?, ?, ?)",
                Timestamp.from(NOW.minus(Duration.ofDays(2))), used.id(), unused.id(), pdf.id());

        assertThat(as(images::cleanUp)).isEqualTo(1);

        assertThat(jdbc.queryForList("SELECT file_name FROM " + SCHEMA + ".flow_media ORDER BY file_name", String.class))
                .containsExactly("fresh.png", "used.pdf", "used.png");
    }

    @Test
    void aFileASentMessageShowsIsKeptAfterItsStepIsGone() {
        FlowMedia.Info sent = as(() -> images.upload(admin, Kind.IMAGE, "sent.png", PNG));
        pictureFlow(sent.id().toString());
        TenantContext.runAs(TENANT, () -> flows.startNewLead(contact, deal, conversation, NOW));
        jdbc.update("DELETE FROM " + SCHEMA + ".flow_node WHERE node_key = 'pic'");
        jdbc.update("UPDATE " + SCHEMA + ".flow_media SET uploaded_at = ?", Timestamp.from(NOW.minus(Duration.ofDays(2))));

        assertThat(as(images::cleanUp)).isZero();
    }
}
