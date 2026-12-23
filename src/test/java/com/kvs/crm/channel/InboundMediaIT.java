package com.kvs.crm.channel;

import com.kvs.core.messaging.JobContext;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.AuthService;
import com.kvs.crm.channel.job.InboundMediaJob;
import com.kvs.crm.channel.job.WhatsAppInboundJob;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.InboundMedia;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.WebhookIntake;
import com.kvs.crm.routing.RoutingFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.UUID;

import static com.kvs.crm.TestClockConfig.MONDAY_11_IST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;

/** The files customers send (docs/plans/31-inbound-media.md): webhook, download from a fake Meta, sweep, and who may read a file */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(com.kvs.crm.TestClockConfig.class)
class InboundMediaIT {

    static final String TENANT = RoutingFixtures.TENANT;
    static final String SCHEMA = RoutingFixtures.SCHEMA;
    static final String PNID = "1234567890";
    static final String TOKEN = "sentinel-media-token";
    static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F'};

    @DynamicPropertySource
    static void pointMetaAtTheFake(DynamicPropertyRegistry registry) {
        registry.add("crm.whatsapp-api.base-url", () -> "http://127.0.0.1:" + FakeMeta.port());
    }

    @Autowired WebhookIntake intake;
    @Autowired WhatsAppInboundJob inboundJob;
    @Autowired InboundMediaJob mediaJob;
    @Autowired InboundMedia media;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate rest;
    @SpyBean ChannelSettings settings;

    @BeforeEach
    void clean() {
        FakeMeta.reset();
        jdbc.execute("DELETE FROM " + SCHEMA + ".webhook_event");
        jdbc.execute("DELETE FROM " + SCHEMA + ".job");
        RoutingFixtures.cleanLeads(jdbc);
        RoutingFixtures.tenantNumber(jdbc, PNID, true);
        doReturn(TOKEN).when(settings).accessToken(PNID);
    }

    @AfterEach
    void leaveNothing() {
        jdbc.execute("DELETE FROM " + SCHEMA + ".job");
        RoutingFixtures.cleanLeads(jdbc);
    }

    // ----- helpers -----

    private UUID receive(String wamid, String kind, String mediaJson) {
        String body = """
                {"object":"whatsapp_business_account","entry":[{"id":"waba-1","changes":[{"field":"messages","value":{
                  "messaging_product":"whatsapp","metadata":{"display_phone_number":"15550000000","phone_number_id":"%s"},
                  "contacts":[{"profile":{"name":"Asha"},"wa_id":"919900000333"}],
                  "messages":[{"from":"919900000333","id":"%s","timestamp":"1801000000","type":"%s","%s":%s}]}}]}]}"""
                .formatted(PNID, wamid, kind, kind, mediaJson);
        TenantContext.runAs(TENANT, () -> {
            UUID event = intake.store("WHATSAPP", body.getBytes(StandardCharsets.UTF_8), WhatsAppInboundJob.TYPE);
            try {
                inboundJob.run(context(new WhatsAppInboundJob.Payload(event.toString()), 1));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        UUID id = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".messages WHERE message_id = ?", UUID.class, wamid);
        // The message was received at the test clock's time, like a live one
        jdbc.update("UPDATE " + SCHEMA + ".messages SET created_at = ? WHERE id = ?", Timestamp.from(MONDAY_11_IST), id);
        return id;
    }

    private void metaHas(String mediaId, String mime, long size, byte[] bytes) {
        FakeMeta.reply("GET", "/v25.0/" + mediaId, 200, "{\"messaging_product\":\"whatsapp\",\"url\":\"http://127.0.0.1:" + FakeMeta.port()
                + "/files/" + mediaId + "\",\"mime_type\":\"" + mime + "\",\"sha256\":\"x\",\"file_size\":" + size + ",\"id\":\"" + mediaId + "\"}");
        FakeMeta.replyBytes("GET", "/files/" + mediaId, 200, bytes);
    }

    private void fetch(UUID message, int attempt) {
        TenantContext.runAs(TENANT, () -> mediaJob.run(context(new InboundMediaJob.Payload(message.toString()), attempt)));
    }

    private int sweep() {
        return TenantContext.callAs(TENANT, () -> media.sweep());
    }

    private String state(UUID message) {
        return jdbc.queryForObject("SELECT state FROM " + SCHEMA + ".message_media WHERE message_id = ?", String.class, message);
    }

    private int queued() {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".job WHERE job_type = ?", Integer.class, InboundMediaJob.TYPE);
    }

    private static JobContext context(Object payload, int attempt) {
        return new JobContext() {
            public UUID jobId() { return UUID.randomUUID(); }
            public String tenantId() { return TENANT; }
            public String createdBy() { return null; }
            public int attempt() { return attempt; }
            @SuppressWarnings("unchecked")
            public <T> T payload(Class<T> type) { return (T) payload; }
            public void progress(int done, int total) { }
            public void result(Object result) { }
        };
    }

    // ----- fetching -----

    @Test
    void aPhotoIsQueuedWithItsMessageAndKept() {
        UUID message = receive("wamid.M1", "image", "{\"id\":\"9001\",\"mime_type\":\"image/jpeg\",\"caption\":\"My knee\"}");
        assertThat(state(message)).isEqualTo("PENDING");
        assertThat(queued()).isEqualTo(1);

        metaHas("9001", "image/jpeg", JPEG.length, JPEG);
        fetch(message, 1);

        assertThat(state(message)).isEqualTo("READY");
        assertThat(jdbc.queryForObject("SELECT bytes FROM " + SCHEMA + ".message_media", byte[].class)).isEqualTo(JPEG);
        // Both calls carried the number's own token
        assertThat(FakeMeta.calls()).filteredOn(c -> c.path().contains("9001")).hasSize(2)
                .allSatisfy(c -> assertThat(c.authorization()).isEqualTo("Bearer " + TOKEN));

        // A second run of the job asks Meta nothing
        int calls = FakeMeta.calls().size();
        fetch(message, 1);
        assertThat(FakeMeta.calls()).hasSize(calls);
    }

    @Test
    void aStickerIsAPictureAndADocumentKeepsItsName() {
        receive("wamid.M2", "sticker", "{\"id\":\"9002\",\"mime_type\":\"image/webp\"}");
        assertThat(jdbc.queryForObject("SELECT content_type FROM " + SCHEMA + ".messages WHERE message_id = 'wamid.M2'", String.class)).isEqualTo("image");
        UUID doc = receive("wamid.M3", "document", "{\"id\":\"9003\",\"mime_type\":\"application/pdf\",\"filename\":\"../../Blood report.pdf\"}");
        assertThat(jdbc.queryForObject("SELECT file_name FROM " + SCHEMA + ".message_media WHERE message_id = ?", String.class, doc))
                .isEqualTo("Blood report.pdf");
    }

    @Test
    void aFailureIsTriedAgainThenMarkedFailedAndTheSweepRetries() {
        UUID message = receive("wamid.M4", "image", "{\"id\":\"9004\",\"mime_type\":\"image/jpeg\"}");
        FakeMeta.reply("GET", "/v25.0/9004", 500, "{\"error\":{\"message\":\"Try later\",\"code\":2}}");
        assertThatThrownBy(() -> fetch(message, 1)).isInstanceOf(MetaCallException.class);
        assertThat(state(message)).isEqualTo("PENDING");
        fetch(message, InboundMediaJob.MAX_ATTEMPTS);
        assertThat(state(message)).isEqualTo("FAILED");

        assertThat(sweep()).isZero(); // asked less than an hour ago
        jdbc.update("UPDATE " + SCHEMA + ".message_media SET requested_at = ?", Timestamp.from(MONDAY_11_IST.minus(Duration.ofHours(1))));
        assertThat(sweep()).isEqualTo(1);
        metaHas("9004", "image/jpeg", JPEG.length, JPEG);
        fetch(message, 1);
        assertThat(state(message)).isEqualTo("READY");
    }

    @Test
    void aFileOverTheLimitIsNotDownloaded() {
        UUID message = receive("wamid.M5", "document", "{\"id\":\"9005\",\"mime_type\":\"application/pdf\",\"filename\":\"scan.pdf\"}");
        metaHas("9005", "application/pdf", 90_000_000, JPEG);
        fetch(message, 1);
        assertThat(state(message)).isEqualTo("TOO_BIG");
        assertThat(FakeMeta.calls()).noneMatch(c -> c.path().startsWith("/files/"));
    }

    @Test
    void theTokenIsNeverSentToAnotherHost() {
        UUID message = receive("wamid.M6", "image", "{\"id\":\"9006\",\"mime_type\":\"image/jpeg\"}");
        FakeMeta.reply("GET", "/v25.0/9006", 200, "{\"url\":\"http://localhost:" + FakeMeta.port() + "/files/9006\",\"mime_type\":\"image/jpeg\",\"file_size\":10}");
        assertThatThrownBy(() -> fetch(message, 1)).isInstanceOf(MetaCallException.class).hasMessageContaining("not on a Meta address");
        assertThat(FakeMeta.calls()).noneMatch(c -> c.path().startsWith("/files/"));
    }

    @Test
    void theSweepQueuesRecentPhotosFromBeforeThisWasBuiltAndGivesUpOnOldOnes() {
        UUID recent = receive("wamid.M7", "image", "{\"id\":\"9007\",\"mime_type\":\"image/jpeg\"}");
        UUID old = receive("wamid.M8", "image", "{\"id\":\"9008\",\"mime_type\":\"image/jpeg\"}");
        UUID stuck = receive("wamid.M9", "image", "{\"id\":\"9009\",\"mime_type\":\"image/jpeg\"}");
        jdbc.update("DELETE FROM " + SCHEMA + ".message_media WHERE message_id IN (?, ?)", recent, old);
        jdbc.execute("DELETE FROM " + SCHEMA + ".job");
        jdbc.update("UPDATE " + SCHEMA + ".messages SET created_at = ? WHERE id IN (?, ?)", Timestamp.from(MONDAY_11_IST.minus(Duration.ofDays(8))), old, stuck);

        assertThat(sweep()).isEqualTo(1);
        assertThat(state(recent)).isEqualTo("PENDING");
        assertThat(state(stuck)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".message_media WHERE message_id = ?", Integer.class, old)).isZero();
        assertThat(queued()).isEqualTo(1);
        assertThat(sweep()).isZero();
    }

    // ----- reading -----

    private ResponseEntity<byte[]> get(String path, String email) {
        HttpHeaders headers = new HttpHeaders();
        if (email != null) {
            headers.setBearerAuth(auth.login(email, "Password@123").accessToken());
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);
    }

    private UUID conversationOwnedBy(UUID rep) {
        jdbc.update("UPDATE " + SCHEMA + ".conversations SET assigned_agent_id = ?", rep);
        return jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".conversations", UUID.class);
    }

    @Test
    void onlyThePeopleWhoCanReadTheConversationGetTheFile() {
        UUID message = receive("wamid.R1", "image", "{\"id\":\"9101\",\"mime_type\":\"image/jpeg\"}");
        UUID owner = jdbc.queryForObject("SELECT id FROM common.users WHERE email = 'rep1@test'", UUID.class);
        UUID conversation = conversationOwnedBy(owner);
        String thread = "/api/v1/inbox/conversations/" + conversation + "/messages";
        String file = thread + "/" + message + "/media";
        assertThat(get(file, "rep1@test").getStatusCode().value()).isEqualTo(404); // not fetched yet
        assertThat(new String(get(thread, "rep1@test").getBody(), StandardCharsets.UTF_8)).contains("\"media_state\":\"PENDING\"");

        metaHas("9101", "image/jpeg", JPEG.length, JPEG);
        fetch(message, 1);

        ResponseEntity<byte[]> mine = get(file, "rep1@test");
        assertThat(mine.getStatusCode().value()).isEqualTo(200);
        assertThat(mine.getBody()).isEqualTo(JPEG);
        assertThat(mine.getHeaders().getContentType()).hasToString("image/jpeg");
        assertThat(mine.getHeaders().getCacheControl()).contains("no-store");
        assertThat(mine.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(get(file, "manager@test").getStatusCode().value()).isEqualTo(200);
        String body = new String(get(thread, "manager@test").getBody(), StandardCharsets.UTF_8);
        assertThat(body).contains("\"media_state\":\"READY\"").doesNotContain("meta-media").doesNotContain("9101");

        // Another rep, nobody, and the right message under the wrong conversation
        assertThat(get(file, "rep2@test").getStatusCode().value()).isEqualTo(404);
        assertThat(get(file, null).getStatusCode().value()).isIn(401, 403);
        assertThat(get("/api/v1/inbox/conversations/" + UUID.randomUUID() + "/messages/" + message + "/media", "manager@test")
                .getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void aTypeTheBrowserCouldRunIsOnlyADownload() {
        UUID message = receive("wamid.R2", "document", "{\"id\":\"9102\",\"mime_type\":\"text/html\",\"filename\":\"page.html\"}");
        UUID conversation = conversationOwnedBy(null);
        metaHas("9102", "text/html", JPEG.length, JPEG);
        fetch(message, 1);
        ResponseEntity<byte[]> file = get("/api/v1/inbox/conversations/" + conversation + "/messages/" + message + "/media", "manager@test");
        assertThat(file.getHeaders().getContentType()).hasToString("application/octet-stream");
        assertThat(file.getHeaders().getContentDisposition().isAttachment()).isTrue();
    }
}
