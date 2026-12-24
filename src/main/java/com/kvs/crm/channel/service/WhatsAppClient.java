package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/** Sends WhatsApp messages through the Cloud API. Returns Meta's message ID (wamid) for each send. */
@Component
public class WhatsAppClient {

    private final WhatsAppApiProperties props;
    private final ChannelSettings settings;
    private final RestClient rest;
    private final TemplateImages images;

    public WhatsAppClient(WhatsAppApiProperties props, ChannelSettings settings, TemplateImages images) {
        this.props = props;
        this.settings = settings;
        this.images = images;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(10000);
        this.rest = RestClient.builder().baseUrl(props.baseUrl()).requestFactory(factory).build();
    }

    /** Reply buttons (at most 3). Each button is {id, title}; the id comes back as the customer's reply. */
    public String sendButtons(String phoneNumberId, String to, String body, List<Map<String, String>> buttons) {
        return sendButtons(phoneNumberId, to, body, buttons, null);
    }

    /** Reply buttons with a picture above the question (Meta's image header), when headerMediaId is set. Plan 24. */
    public String sendButtons(String phoneNumberId, String to, String body, List<Map<String, String>> buttons, String headerMediaId) {
        List<Map<String, Object>> actions = buttons.stream().map(b -> Map.<String, Object>of(
                "type", "reply",
                "reply", Map.of("id", b.get("id"), "title", b.get("title")))).toList();
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "to", to,
                "type", "interactive",
                "interactive", headerMediaId == null
                        ? Map.of("type", "button", "body", Map.of("text", body), "action", Map.of("buttons", actions))
                        : Map.of("type", "button", "header", Map.of("type", "image", "image", Map.of("id", headerMediaId)),
                                "body", Map.of("text", body), "action", Map.of("buttons", actions))));
    }

    /** A list message (at most 10 rows in total). rows are {id, title}. */
    public String sendList(String phoneNumberId, String to, String body, String buttonLabel, List<Map<String, String>> rows) {
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "to", to,
                "type", "interactive",
                "interactive", Map.of(
                        "type", "list",
                        "body", Map.of("text", body),
                        "action", Map.of(
                                "button", buttonLabel,
                                "sections", List.of(Map.of("title", "Products", "rows", rows))))));
    }

    /** to is the recipient's number as digits only, the form Meta expects */
    public String sendText(String phoneNumberId, String to, String body) {
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "to", to,
                "type", "text",
                "text", Map.of("body", body)));
    }

    /** A picture already uploaded to this number (its media id), with an optional caption under it (at most 1024). Plan 24. */
    public String sendImage(String phoneNumberId, String to, String mediaId, String caption) {
        Map<String, Object> image = caption == null || caption.isBlank()
                ? Map.of("id", mediaId)
                : Map.of("id", mediaId, "caption", caption);
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "recipient_type", "individual",
                "to", to,
                "type", "image",
                "image", image));
    }

    /** A document (a PDF) with its file name and an optional caption. Plan 24. */
    public String sendDocument(String phoneNumberId, String to, String mediaId, String fileName, String caption) {
        Map<String, Object> document = new java.util.LinkedHashMap<>();
        document.put("id", mediaId);
        document.put("filename", fileName);
        if (caption != null && !caption.isBlank()) {
            document.put("caption", caption);
        }
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "recipient_type", "individual",
                "to", to,
                "type", "document",
                "document", document));
    }

    /** A text whose link shows Meta's preview card (the page's title and picture) above the text. Plan 24. */
    public String sendTextWithPreview(String phoneNumberId, String to, String body) {
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "to", to,
                "type", "text",
                "text", Map.of("body", body, "preview_url", true)));
    }

    /** A message with one button that opens a web page (Meta's cta_url interactive message). label: at most 20 characters. Plan 24. */
    public String sendLinkButton(String phoneNumberId, String to, String body, String label, String url) {
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "recipient_type", "individual",
                "to", to,
                "type", "interactive",
                "interactive", Map.of(
                        "type", "cta_url",
                        "body", Map.of("text", body),
                        "action", Map.of(
                                "name", "cta_url",
                                "parameters", Map.of("display_text", label, "url", url)))));
    }

    /** Asks the customer for permission to call them (free-form: only inside the 24-hour window). Plan 11, Phase 2. */
    public String sendCallPermissionRequest(String phoneNumberId, String to, String body) {
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "recipient_type", "individual",
                "to", to,
                "type", "interactive",
                "interactive", Map.of(
                        "type", "call_permission_request",
                        "action", Map.of("name", "call_permission_request"),
                        "body", Map.of("text", body))));
    }

    /** Sends an approved template. Used outside the 24-hour customer-service window. */
    public String sendTemplate(String phoneNumberId, String to, String name, String language, List<String> params) {
        // A template without variables (the call consent) has no body component at all
        Map<String, Object> template = new java.util.HashMap<>();
        template.put("name", name);
        template.put("language", Map.of("code", language));
        List<Map<String, Object>> components = new java.util.ArrayList<>();
        // An image header carries its picture on every send (plan 14): Meta's media id for this number
        // A video header (plan 28) is sent the same way, as a video
        TemplateImages.HeaderMedia media = images == null ? null : images.headerMedia(phoneNumberId, name, language);
        if (media != null) {
            components.add(Map.of("type", "header", "parameters",
                    List.of(Map.of("type", media.kind(), media.kind(), Map.of("id", media.mediaId())))));
        }
        if (!params.isEmpty()) {
            components.add(Map.of(
                    "type", "body",
                    "parameters", params.stream().map(p -> Map.of("type", "text", "text", p)).toList()));
        }
        if (!components.isEmpty()) {
            template.put("components", components);
        }
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "to", to,
                "type", "template",
                "template", template));
    }

    /**
     * Sends an authentication template (a one-time code, plan 12 Phase 3). The code is the body parameter. With a copy-code
     * button, the same code goes on the button too, as Meta's sample for copy-code templates does. With a one-tap autofill
     * button, pass copyCodeButton false.
     */
    public String sendAuthenticationTemplate(String phoneNumberId, String to, String name, String language, String code,
                                             boolean copyCodeButton) {
        List<Map<String, Object>> components = new java.util.ArrayList<>();
        components.add(Map.of(
                "type", "body",
                "parameters", List.of(Map.of("type", "text", "text", code))));
        if (copyCodeButton) {
            components.add(Map.of(
                    "type", "button",
                    "sub_type", "url",
                    "index", "0",
                    "parameters", List.of(Map.of("type", "text", "text", code))));
        }
        return send(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "to", to,
                "type", "template",
                "template", Map.of(
                        "name", name,
                        "language", Map.of("code", language),
                        "components", components)));
    }

    /** Marks the customer's message read and shows them "typing…" */
    public void showTyping(String phoneNumberId, String customerMessageId) {
        post(phoneNumberId, Map.of(
                "messaging_product", "whatsapp",
                "status", "read",
                "message_id", customerMessageId,
                "typing_indicator", Map.of("type", "text")));
    }

    private String send(String phoneNumberId, Map<String, Object> payload) {
        JsonNode response = post(phoneNumberId, payload);
        String id = response == null ? null : response.path("messages").path(0).path("id").asText(null);
        if (id == null || id.isBlank()) {
            throw new IllegalStateException("WhatsApp accepted the request without a message ID");
        }
        return id;
    }

    private JsonNode post(String phoneNumberId, Map<String, Object> payload) {
        String accessToken = settings.accessToken(phoneNumberId);
        if (accessToken.isBlank()) {
            throw new IllegalStateException("No saved access token for WhatsApp number " + phoneNumberId + ". Connect the number in Settings.");
        }
        return rest.post()
                .uri("/{version}/{phoneNumberId}/messages", props.graphVersion(), phoneNumberId)
                .header("Authorization", "Bearer " + accessToken)
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .body(JsonNode.class);
    }
}
