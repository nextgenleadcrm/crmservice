package com.kvs.crm.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.channel.service.MetaGraph;
import com.kvs.crm.channel.service.TemplateImages;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.TemplateService.Template;
import com.kvs.crm.channel.service.TemplateService.TemplateRequest;
import com.kvs.crm.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.kvs.crm.routing.RoutingFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A template's image header (plan 14): the picture is kept here, sampled for Meta's review and sent by media id. Meta is mocked. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class TemplateImageIT {

    static final String NUMBER = "1472233762638906";
    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 13};
    static final byte[] JPG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F'};
    /** An MP4: a box size, then 'ftyp' at byte 4 */
    static final byte[] MP4 = {0, 0, 0, 24, 'f', 't', 'y', 'p', 'm', 'p', '4', '2', 0, 0, 0, 0};

    @Autowired TemplateService templates;
    @Autowired TemplateImages images;
    @Autowired JdbcTemplate jdbc;
    // The same mocks as WhatsAppCallIT, so both share one Spring context (each context holds its own connection pool)
    @MockBean MetaGraph graph;
    @MockBean ChannelSettings settings;
    @MockBean com.kvs.crm.channel.service.ContactMessenger messenger;

    private final UserRef admin = new UserRef(MANAGER, "ADMIN");

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_template");
        jdbc.update("DELETE FROM " + SCHEMA + ".whatsapp_media_upload");
        tenantNumber(jdbc, NUMBER, true);
        // Another test's number may be left as the default: templates belong to the default number's account
        // Cleared first: the default is unique, so setting it row by row could collide with a row another test left as default
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET is_default = false");
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_config SET is_default = (phone_number_id = ?)", NUMBER);
        doReturn(new ChannelSettings.AppState("777", null, null)).when(settings).appState();
        doReturn("test-token").when(settings).accessToken(anyString());
    }

    private Template draft(String header, String text) {
        var request = new TemplateRequest("clinic_offer", "en", text, "Our new clinic opens on Monday.", null, List.of(),
                "MARKETING", List.of("Book now"), null, header);
        return call(() -> templates.save(admin, null, request));
    }

    @Test
    void anImageHeaderHasNoHeaderTextAndNeedsItsPictureToBeComplete() {
        Template t = draft("IMAGE", "ignored");

        assertThat(t.headerFormat()).isEqualTo("IMAGE");
        assertThat(t.headerText()).isNull();
        assertThat(t.complete()).isFalse();

        Template withPicture = call(() -> templates.setImage(admin, t.id(), "C:\\fakepath\\Clinic banner.png", PNG));

        assertThat(withPicture.hasImage()).isTrue();
        assertThat(withPicture.complete()).isTrue();
        assertThat(call(() -> images.get(t.id())).orElseThrow().fileName()).isEqualTo("Clinic-banner.png");
    }

    @Test
    void onlyJpgOrPngIsKept() {
        Template t = draft("IMAGE", null);

        assertThatThrownBy(() -> call(() -> templates.setImage(admin, t.id(), "a.gif", "GIF89a....".getBytes())))
                .isInstanceOf(ApiException.class).hasMessageContaining("JPG or PNG");
        assertThat(call(() -> templates.setImage(admin, t.id(), "a.jpg", JPG)).hasImage()).isTrue();
    }

    @Test
    void aTextTemplateTakesNoPicture() {
        Template t = draft("TEXT", "Hello");

        assertThatThrownBy(() -> call(() -> templates.setImage(admin, t.id(), "a.png", PNG))).isInstanceOf(ApiException.class);
    }

    @Test
    void switchingBackToTextRemovesThePicture() {
        Template t = draft("IMAGE", null);
        call(() -> templates.setImage(admin, t.id(), "a.png", PNG));

        var back = new TemplateRequest("clinic_offer", "en", "Hello", "Our new clinic opens on Monday.", null, List.of(),
                "MARKETING", List.of(), null, "TEXT");
        Template saved = call(() -> templates.save(admin, t.id(), back));

        assertThat(saved.hasImage()).isFalse();
        assertThat(saved.headerText()).isEqualTo("Hello");
    }

    @Test
    @SuppressWarnings("unchecked")
    void submitGivesMetaTheSampleHandleInTheHeader() {
        Template t = draft("IMAGE", null);
        call(() -> templates.setImage(admin, t.id(), "banner.png", PNG));
        when(graph.uploadSample(anyString(), eq("test-token"), eq("777"), eq("banner.png"), eq("image/png"), any())).thenReturn("h:abc");
        when(graph.createTemplate(anyString(), anyString(), anyString(), any())).thenReturn("9001");

        Template sent = call(() -> templates.submit(admin, t.id()));

        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(graph).createTemplate(anyString(), anyString(), anyString(), body.capture());
        var components = (List<Map<String, Object>>) body.getValue().get("components");
        assertThat(components.get(0)).containsEntry("type", "HEADER").containsEntry("format", "IMAGE")
                .containsEntry("example", Map.of("header_handle", List.of("h:abc")));
        assertThat(sent.status()).isEqualTo("PENDING");
    }

    @Test
    void submitWithoutThePictureOrTheAppIdIsRefused() {
        Template t = draft("IMAGE", null);
        assertThatThrownBy(() -> call(() -> templates.submit(admin, t.id()))).hasMessageContaining("picture");

        call(() -> templates.setImage(admin, t.id(), "banner.png", PNG));
        doReturn(new ChannelSettings.AppState(null, null, null)).when(settings).appState();
        assertThatThrownBy(() -> call(() -> templates.submit(admin, t.id()))).hasMessageContaining("App ID");
        verify(graph, never()).createTemplate(anyString(), anyString(), anyString(), any());
    }

    @Test
    void aVideoHeaderTakesAnMp4AndNoPicture() {
        Template t = draft("VIDEO", null);

        assertThat(t.headerFormat()).isEqualTo("VIDEO");
        assertThat(t.complete()).isFalse();
        assertThatThrownBy(() -> call(() -> templates.setImage(admin, t.id(), "a.png", PNG)))
                .isInstanceOf(ApiException.class).hasMessageContaining("MP4");

        Template withVideo = call(() -> templates.setImage(admin, t.id(), "Clinic tour.mp4", MP4));
        assertThat(withVideo.complete()).isTrue();
        var kept = call(() -> images.get(t.id())).orElseThrow();
        assertThat(kept.contentType()).isEqualTo("video/mp4");
        assertThat(kept.fileName()).isEqualTo("Clinic-tour.mp4");
    }

    @Test
    void aPictureHeaderRefusesAnMp4() {
        Template t = draft("IMAGE", null);
        assertThatThrownBy(() -> call(() -> templates.setImage(admin, t.id(), "tour.mp4", MP4)))
                .isInstanceOf(ApiException.class).hasMessageContaining("JPG or PNG");
    }

    @Test
    @SuppressWarnings("unchecked")
    void submitGivesMetaAVideoHeaderWithItsSample() {
        Template t = draft("VIDEO", null);
        call(() -> templates.setImage(admin, t.id(), "tour.mp4", MP4));
        when(graph.uploadSample(anyString(), eq("test-token"), eq("777"), eq("tour.mp4"), eq("video/mp4"), any())).thenReturn("h:vid");
        when(graph.createTemplate(anyString(), anyString(), anyString(), any())).thenReturn("9002");

        call(() -> templates.submit(admin, t.id()));

        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(graph).createTemplate(anyString(), anyString(), anyString(), body.capture());
        var components = (List<Map<String, Object>>) body.getValue().get("components");
        assertThat(components.get(0)).containsEntry("type", "HEADER").containsEntry("format", "VIDEO")
                .containsEntry("example", Map.of("header_handle", List.of("h:vid")));
    }

    @Test
    void aVideoHeaderIsSentAsAVideo() {
        Template t = draft("VIDEO", null);
        call(() -> templates.setImage(admin, t.id(), "tour.mp4", MP4));
        when(graph.uploadMedia(anyString(), eq("test-token"), eq(NUMBER), eq("tour.mp4"), eq("video/mp4"), any())).thenReturn("v1");

        var media = call(() -> images.headerMedia(NUMBER, "clinic_offer", "en"));
        assertThat(media.mediaId()).isEqualTo("v1");
        assertThat(media.kind()).isEqualTo("video");
    }

    @Test
    void aSendUploadsThePictureOnceAndReusesItsMediaIdUntilItIsOld() {
        Template t = draft("IMAGE", null);
        call(() -> templates.setImage(admin, t.id(), "banner.png", PNG));
        when(graph.uploadMedia(anyString(), eq("test-token"), eq(NUMBER), eq("banner.png"), eq("image/png"), any())).thenReturn("m1", "m2");

        assertThat(call(() -> images.headerMediaId(NUMBER, "clinic_offer", "en"))).isEqualTo("m1");
        assertThat(call(() -> images.headerMediaId(NUMBER, "clinic_offer", "en"))).isEqualTo("m1");
        verify(graph, times(1)).uploadMedia(anyString(), anyString(), anyString(), anyString(), anyString(), any());

        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_media_upload SET uploaded_at = uploaded_at - interval '26 days'");
        assertThat(call(() -> images.headerMediaId(NUMBER, "clinic_offer", "en"))).isEqualTo("m2");
    }

    @Test
    void aTextTemplateSendsNoPictureAndAMissingPictureStopsTheSend() {
        draft("TEXT", "Hello");
        assertThat(call(() -> images.headerMediaId(NUMBER, "clinic_offer", "en"))).isNull();

        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_template SET header_format = 'IMAGE', header_text = NULL");
        assertThatThrownBy(() -> call(() -> images.headerMediaId(NUMBER, "clinic_offer", "en"))).hasMessageContaining("picture");
    }

    @Test
    void aTemplateMadeInMetaWithAPictureHeaderIsKeptAsImageAndHiddenUntilItHasOne() throws Exception {
        var meta = new ObjectMapper().readTree("""
                {"id": "555", "name": "festival_offer", "language": "en_US", "category": "MARKETING", "status": "APPROVED",
                 "components": [{"type": "HEADER", "format": "IMAGE", "example": {"header_handle": ["https://x"]}},
                                {"type": "BODY", "text": "Festival offer this week."}]}""");
        when(graph.templates(anyString(), anyString(), anyString())).thenReturn(List.of(meta));

        call(templates::syncTenant);

        String format = jdbc.queryForObject("SELECT header_format FROM " + SCHEMA + ".whatsapp_template WHERE meta_id = '555'", String.class);
        assertThat(format).isEqualTo("IMAGE");
        UUID id = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".whatsapp_template WHERE meta_id = '555'", UUID.class);
        assertThatThrownBy(() -> call(() -> templates.enable(admin, id, true))).hasMessageContaining("picture");
        call(() -> templates.setImage(admin, id, "festival.jpg", JPG));
        assertThat(call(() -> templates.enable(admin, id, true)).enabled()).isTrue();
    }

    @Test
    void aRepSeesOnlyTheTemplatesTheyCanSendAndTheirPictures() {
        UserRef rep = new UserRef(UUID.randomUUID(), "REP");
        Template withPicture = draft("IMAGE", null);
        call(() -> templates.setImage(admin, withPicture.id(), "banner.png", PNG));
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_template SET status = 'APPROVED', enabled = true WHERE id = ?", withPicture.id());
        // Approved and shown, but its picture is missing: not sendable, so not listed
        var noPicture = new TemplateRequest("festival_offer", "en", null, "Festival offer.", null, List.of(), "MARKETING", List.of(), null, "IMAGE");
        Template missing = call(() -> templates.save(admin, null, noPicture));
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_template SET status = 'APPROVED', enabled = true WHERE id = ?", missing.id());
        // A draft and a hidden approved one are not listed either
        var plain = new TemplateRequest("order_ready", "en", "Hi", "Your order is ready.", null, List.of(), "UTILITY", List.of(), null);
        Template hidden = call(() -> templates.save(admin, null, plain));
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_template SET status = 'APPROVED', enabled = false WHERE id = ?", hidden.id());
        var draftOnly = new TemplateRequest("draft_only", "en", "Hi", "Not sent yet.", null, List.of(), "UTILITY", List.of(), null);
        call(() -> templates.save(admin, null, draftOnly));

        var listed = call(() -> templates.available(rep));

        assertThat(listed).extracting(TemplateService.Available::name).containsExactly("clinic_offer");
        assertThat(call(() -> templates.image(rep, withPicture.id())).contentType()).isEqualTo("image/png");
        jdbc.update("UPDATE " + SCHEMA + ".whatsapp_template SET enabled = false WHERE id = ?", withPicture.id());
        assertThatThrownBy(() -> call(() -> templates.image(rep, withPicture.id()))).isInstanceOf(ApiException.class);
        assertThat(call(() -> templates.image(admin, withPicture.id())).contentType()).isEqualTo("image/png");
    }

    private static <T> T call(java.util.function.Supplier<T> c) {
        return TenantContext.callAs(TENANT, c);
    }
}
