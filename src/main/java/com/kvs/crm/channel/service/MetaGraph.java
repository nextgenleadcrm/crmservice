package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The Meta Graph calls the number settings need: check a number, list the numbers of a WhatsApp Business Account,
 * register a number with its PIN, subscribe the account to our app, and read the subscriptions. A failure becomes a
 * MetaCallException that names the step.
 */
@Component
public class MetaGraph {

    /**
     * A number as Meta describes it. {@code isOnBizApp} is true while the number is also on the WhatsApp Business app on a phone
     * (coexistence, plan 29); such a number must never be registered, since that takes it off the phone.
     */
    public record NumberInfo(String displayPhone, String verifiedName, boolean isOnBizApp, String platformType) {
        public NumberInfo(String displayPhone, String verifiedName) {
            this(displayPhone, verifiedName, false, null);
        }
    }

    private final RestClient rest;
    private final ObjectMapper json;
    private final String version;
    private final String baseUrl;
    /** For received files: another host than the Graph API, and no redirects, since the token goes with the request */
    private final java.net.http.HttpClient files = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(5))
            .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
            .build();

    public MetaGraph(WhatsAppApiProperties props, ObjectMapper json) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(10000);
        this.rest = RestClient.builder().baseUrl(props.baseUrl()).requestFactory(factory).build();
        this.json = json;
        this.version = props.graphVersion();
        this.baseUrl = props.baseUrl();
    }

    public NumberInfo number(String step, String token, String phoneNumberId) {
        JsonNode body = get(step, token, "/{v}/{id}?fields=display_phone_number,verified_name,is_on_biz_app,platform_type",
                version, phoneNumberId);
        return new NumberInfo(body.path("display_phone_number").asText(""), body.path("verified_name").asText(""),
                body.path("is_on_biz_app").asBoolean(false), body.path("platform_type").asText(null));
    }

    /**
     * The messaging limit of the number's business portfolio, as Meta names it (for example TIER_250): how many different
     * people may be messaged outside a customer-service window in 24 hours (plan 17, messaging tier). Meta's field is
     * {@code whatsapp_business_manager_messaging_limit}; the older {@code messaging_limit_tier} is deprecated and is only
     * asked when the new one is refused (an older Graph version). Null when Meta gives none. Read only.
     */
    public String messagingLimitTier(String step, String token, String phoneNumberId) {
        String tier;
        try {
            tier = get(step, token, "/{v}/{id}?fields=whatsapp_business_manager_messaging_limit", version, phoneNumberId)
                    .path("whatsapp_business_manager_messaging_limit").asText("");
        } catch (MetaCallException e) {
            tier = get(step, token, "/{v}/{id}?fields=messaging_limit_tier", version, phoneNumberId)
                    .path("messaging_limit_tier").asText("");
        }
        return tier.isBlank() ? null : tier;
    }

    public Set<String> wabaNumberIds(String step, String token, String wabaId) {
        JsonNode body = get(step, token, "/{v}/{waba}/phone_numbers?fields=id&limit=100", version, wabaId);
        Set<String> ids = new HashSet<>();
        body.path("data").forEach(n -> ids.add(n.path("id").asText()));
        return ids;
    }

    /** The numbers of a WABA that are also on the WhatsApp Business app (coexistence, plan 29). Read only. */
    public Set<String> wabaCoexistenceNumberIds(String step, String token, String wabaId) {
        JsonNode body = get(step, token, "/{v}/{waba}/phone_numbers?fields=id,is_on_biz_app&limit=100", version, wabaId);
        Set<String> ids = new HashSet<>();
        body.path("data").forEach(n -> {
            if (n.path("is_on_biz_app").asBoolean(false)) {
                ids.add(n.path("id").asText());
            }
        });
        return ids;
    }

    /**
     * Asks Meta to send the number's contacts or its past chats (sync_type "smb_app_state_sync" or "history"), once per number
     * and kind, within 24 hours of onboarding (plan 29, §2). Returns Meta's request_id, which support needs.
     */
    public String smbAppData(String step, String token, String phoneNumberId, String syncType) {
        JsonNode body = post(step, token, Map.of("messaging_product", "whatsapp", "sync_type", syncType),
                "/{v}/{id}/smb_app_data", version, phoneNumberId);
        return body.path("request_id").asText(null);
    }

    public void register(String step, String token, String phoneNumberId, String pin) {
        post(step, token, Map.of("messaging_product", "whatsapp", "pin", pin), "/{v}/{id}/register", version, phoneNumberId);
    }

    public void subscribe(String step, String token, String wabaId) {
        post(step, token, Map.of(), "/{v}/{waba}/subscribed_apps", version, wabaId);
    }

    public Set<String> subscribedAppIds(String step, String token, String wabaId) {
        JsonNode body = get(step, token, "/{v}/{waba}/subscribed_apps", version, wabaId);
        Set<String> ids = new HashSet<>();
        body.path("data").forEach(n -> ids.add(n.path("whatsapp_business_api_data").path("id").asText()));
        return ids;
    }

    /**
     * Exchanges the Embedded Signup code for the business token (plan 23 §2, step 6). The app secret and the code go in the
     * query, so this call's URL must never reach a log or an exception message: every failure here is a fixed text.
     */
    public String exchangeCode(String step, String appId, String appSecret, String code) {
        JsonNode body = call(step, () -> rest.get()
                .uri("/{v}/oauth/access_token?client_id={app}&client_secret={secret}&code={code}", version, appId, appSecret, code)
                .retrieve()
                .body(JsonNode.class));
        String token = body.path("access_token").asText("");
        if (token.isBlank()) {
            throw new MetaCallException(new MetaError(step, null, null, null, "Meta did not return an access token for the code."));
        }
        return token;
    }

    /**
     * debug_token for a token the browser handed us (plan 23 §2, step 7). Asked with the app's own token, APP_ID|APP_SECRET, in
     * the Authorization header. Returns the {@code data} object: is_valid, app_id, expires_at, scopes, granular_scopes.
     */
    public JsonNode debugToken(String step, String appId, String appSecret, String inputToken) {
        JsonNode body = call(step, () -> rest.get()
                .uri("/{v}/debug_token?input_token={input}", version, inputToken)
                .header("Authorization", "Bearer " + appId + "|" + appSecret)
                .retrieve()
                .body(JsonNode.class));
        return body.path("data");
    }

    /** Removes our app's subscription from the WABA, so Meta stops sending its events (plan 23 §4, DELETE number). */
    public void unsubscribe(String step, String token, String wabaId) {
        call(step, () -> rest.delete()
                .uri("/{v}/{waba}/subscribed_apps", version, wabaId)
                .header("Authorization", "Bearer " + token)
                .retrieve()
                .body(JsonNode.class));
    }

    // ===== WhatsApp voice calls (plan 11). POST /{phone-number-id}/calls with an action. =====

    /** pre_accept or accept: our SDP answer to the customer's offer. Both must carry the same answer. */
    public void answerCall(String step, String token, String phoneNumberId, String callId, String action, String sdpAnswer) {
        post(step, token, Map.of("messaging_product", "whatsapp", "call_id", callId, "action", action,
                "session", Map.of("sdp_type", "answer", "sdp", sdpAnswer)), "/{v}/{id}/calls", version, phoneNumberId);
    }

    /** reject (a ringing call) or terminate (a call in progress; Meta needs it even after the audio stops, for billing) */
    public void endCall(String step, String token, String phoneNumberId, String callId, String action) {
        post(step, token, Map.of("messaging_product", "whatsapp", "call_id", callId, "action", action),
                "/{v}/{id}/calls", version, phoneNumberId);
    }

    /** Calls the customer (plan 11, Phase 2): our SDP offer; Meta's connect webhook brings the answer. Returns the call id. */
    public String startCall(String step, String token, String phoneNumberId, String to, String sdpOffer) {
        JsonNode body = post(step, token, Map.of("messaging_product", "whatsapp", "to", to, "action", "connect",
                "session", Map.of("sdp_type", "offer", "sdp", sdpOffer)), "/{v}/{id}/calls", version, phoneNumberId);
        String id = body.path("calls").path(0).path("id").asText(null);
        if (id == null || id.isBlank()) {
            throw new MetaCallException(new MetaError(step, null, null, null, "WhatsApp did not return a call id."));
        }
        return id;
    }

    /** Whether we may call this customer, or ask to: {permission: {status}, actions: [{action_name, can_perform_action}]} */
    public JsonNode callPermission(String step, String token, String phoneNumberId, String userWaId) {
        return get(step, token, "/{v}/{id}/call_permissions?user_wa_id={wa}", version, phoneNumberId, userWaId);
    }

    /** The number's calling settings: {"calling": {"status": "ENABLED" | "DISABLED", ...}} or nothing when never set */
    public JsonNode callSettings(String step, String token, String phoneNumberId) {
        return get(step, token, "/{v}/{id}/settings", version, phoneNumberId);
    }

    /** Turns calling on or off. On also allows calling back anyone who called us (Meta's 7-day callback permission). */
    public void setCalling(String step, String token, String phoneNumberId, boolean on) {
        String status = on ? "ENABLED" : "DISABLED";
        post(step, token, Map.of("calling", Map.of("status", status, "callback_permission_status", status)),
                "/{v}/{id}/settings", version, phoneNumberId);
    }

    // ===== Billing (the WhatsApp Billing tab). Read only: nothing is sent to a customer. =====

    /**
     * True when Meta refused only because it does not show costs for this account: "COST is not shown for businesses who bill
     * through a partner". The same question without COST is answered.
     */
    public static boolean costNotShown(MetaError error) {
        return Integer.valueOf(10).equals(error.code()) && Integer.valueOf(2388184).equals(error.subcode());
    }

    /** Message volume, and cost if asked, by pricing category, per day, for the account's numbers. Unix seconds for the range. */
    public JsonNode pricingAnalytics(String step, String token, String wabaId, long start, long end, boolean cost) {
        return get(step, token, "/{v}/{waba}/pricing_analytics?start={s}&end={e}&granularity=DAILY"
                + "&metric_types={m}&dimensions={d}", version, wabaId, start, end,
                cost ? "[\"VOLUME\",\"COST\"]" : "[\"VOLUME\"]", "[\"PRICING_CATEGORY\"]");
    }

    /** Call count, average duration, and cost if asked, by direction, per day, for the account's numbers. Unix seconds for the range. */
    public JsonNode callAnalytics(String step, String token, String wabaId, long start, long end, boolean cost) {
        return get(step, token, "/{v}/{waba}/call_analytics?start={s}&end={e}&granularity=DAILY"
                + "&metric_types={m}&dimensions={d}", version, wabaId, start, end,
                cost ? "[\"COUNT\",\"AVERAGE_DURATION\",\"COST\"]" : "[\"COUNT\",\"AVERAGE_DURATION\"]", "[\"DIRECTION\"]");
    }

    // ===== Message templates (plan 14). The WhatsApp Business Account (WABA) owns them. =====

    /** Every template of the account, 100 at a time, following the paging links to the end */
    public List<JsonNode> templates(String step, String token, String wabaId) {
        List<JsonNode> all = new java.util.ArrayList<>();
        JsonNode page = get(step, token, "/{v}/{waba}/message_templates?fields=id,name,language,category,status,rejected_reason,components&limit=100",
                version, wabaId);
        while (true) {
            page.path("data").forEach(all::add);
            String next = page.path("paging").path("next").asText("");
            if (next.isBlank()) {
                return all;
            }
            java.net.URI nextUri = java.net.URI.create(next);
            page = call(step, () -> rest.get().uri(nextUri)
                    .header("Authorization", "Bearer " + token)
                    .retrieve()
                    .body(JsonNode.class));
        }
    }

    /** Submits a template for review. Returns Meta's template id. */
    public String createTemplate(String step, String token, String wabaId, Map<String, Object> body) {
        return post(step, token, body, "/{v}/{waba}/message_templates", version, wabaId).path("id").asText(null);
    }

    /** Edits a rejected or draft template in Meta. Only the components can change. */
    public void editTemplate(String step, String token, String metaId, Map<String, Object> body) {
        post(step, token, body, "/{v}/{id}", version, metaId);
    }

    /** Deletes the template in Meta. Meta removes every language of that name. */
    public void deleteTemplate(String step, String token, String wabaId, String name) {
        call(step, () -> rest.delete().uri("/{v}/{waba}/message_templates?name={n}", version, wabaId, name)
                .header("Authorization", "Bearer " + token)
                .retrieve()
                .body(JsonNode.class));
    }

    // ===== Pictures (plan 14, image header) =====

    /**
     * Gives Meta a sample of a template's header picture for its review, through the app's resumable upload: open a session
     * on the app, send the bytes, get a handle. The handle goes in the template's header example.
     */
    public String uploadSample(String step, String token, String appId, String fileName, String contentType, byte[] bytes) {
        JsonNode session = call(step, () -> rest.post()
                .uri("/{v}/{app}/uploads?file_name={n}&file_length={l}&file_type={t}", version, appId, fileName, bytes.length, contentType)
                .header("Authorization", "Bearer " + token)
                .retrieve()
                .body(JsonNode.class));
        String id = session.path("id").asText("");
        if (id.isBlank()) {
            throw new MetaCallException(new MetaError(step, null, null, null, "Meta did not open an upload for the picture."));
        }
        // The id is "upload:<id>?sig=<sig>": used as it is, so its ? and : are not encoded
        java.net.URI uri = java.net.URI.create(baseUrl.replaceAll("/+$", "") + "/" + version + "/" + id);
        JsonNode done = call(step, () -> rest.post().uri(uri)
                .header("Authorization", "OAuth " + token)
                .header("file_offset", "0")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(bytes)
                .retrieve()
                .body(JsonNode.class));
        String handle = done.path("h").asText("");
        if (handle.isBlank()) {
            throw new MetaCallException(new MetaError(step, null, null, null, "Meta took the picture without a handle."));
        }
        return handle;
    }

    /** Uploads a picture to a sending number's media, for a message to carry. Returns Meta's media id (kept 30 days). */
    public String uploadMedia(String step, String token, String phoneNumberId, String fileName, String contentType, byte[] bytes) {
        org.springframework.util.LinkedMultiValueMap<String, Object> parts = new org.springframework.util.LinkedMultiValueMap<>();
        parts.add("messaging_product", "whatsapp");
        parts.add("type", contentType);
        org.springframework.http.HttpHeaders fileHeaders = new org.springframework.http.HttpHeaders();
        fileHeaders.setContentType(MediaType.parseMediaType(contentType));
        parts.add("file", new org.springframework.http.HttpEntity<>(new org.springframework.core.io.ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return fileName;
            }
        }, fileHeaders));
        JsonNode body = call(step, () -> rest.post().uri("/{v}/{id}/media", version, phoneNumberId)
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(parts)
                .retrieve()
                .body(JsonNode.class));
        String id = body.path("id").asText("");
        if (id.isBlank()) {
            throw new MetaCallException(new MetaError(step, null, null, null, "Meta took the picture without a media id."));
        }
        return id;
    }

    // ===== Files customers send (plan 31) =====

    /** A received file as Meta describes it. The url works for 5 minutes and must not be logged. */
    public record MediaInfo(String url, String mimeType, long size) {
    }

    /** Where a received file can be read, its type and its size. Meta keeps it 7 days. */
    public MediaInfo mediaInfo(String step, String token, String mediaId) {
        JsonNode body = get(step, token, "/{v}/{id}", version, mediaId);
        String url = body.path("url").asText("");
        if (url.isBlank()) {
            throw new MetaCallException(new MetaError(step, null, null, null, "Meta did not return a link for the file."));
        }
        return new MediaInfo(url, body.path("mime_type").asText(null), body.path("file_size").asLong(0));
    }

    /**
     * Downloads a received file, at most {@code maxBytes}; null when it is bigger. The access token goes with the request, so
     * only Meta's own hosts are asked and a redirect is not followed. No failure text names the link.
     */
    public byte[] downloadMedia(String step, String token, String url, int maxBytes) {
        java.net.URI uri;
        try {
            uri = java.net.URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new MetaCallException(new MetaError(step, null, null, null, "Meta returned a link this service could not read."));
        }
        if (!isMetaHost(uri)) {
            throw new MetaCallException(new MetaError(step, null, null, null, "The file's link is not on a Meta address."));
        }
        try {
            java.net.http.HttpResponse<java.io.InputStream> res = files.send(java.net.http.HttpRequest.newBuilder(uri)
                            .timeout(java.time.Duration.ofSeconds(30))
                            .header("Authorization", "Bearer " + token)
                            .header("User-Agent", "crmservice")
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            try (java.io.InputStream in = res.body()) {
                if (res.statusCode() != 200) {
                    throw new MetaCallException(new MetaError(step, res.statusCode(), null, null, "Meta did not return the file."));
                }
                byte[] bytes = in.readNBytes(maxBytes + 1);
                return bytes.length > maxBytes ? null : bytes;
            }
        } catch (java.io.IOException e) {
            throw new MetaCallException(new MetaError(step, null, null, null, "Could not download the file from Meta."));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MetaCallException(new MetaError(step, null, null, null, "The download was interrupted."));
        }
    }

    /** Meta's own hosts over HTTPS, or the configured Graph address itself (a fake Meta in tests) */
    boolean isMetaHost(java.net.URI uri) {
        String host = uri.getHost();
        if (host == null) {
            return false;
        }
        java.net.URI base = java.net.URI.create(baseUrl);
        if (host.equalsIgnoreCase(base.getHost()) && uri.getPort() == base.getPort() && base.getScheme().equalsIgnoreCase(uri.getScheme())) {
            return true;
        }
        String h = host.toLowerCase(java.util.Locale.ROOT);
        return "https".equalsIgnoreCase(uri.getScheme())
                && (h.endsWith(".fbsbx.com") || h.endsWith(".fbcdn.net") || h.endsWith(".facebook.com") || h.endsWith(".whatsapp.net"));
    }

    private JsonNode get(String step, String token, String uri, Object... vars) {
        return call(step, () -> rest.get().uri(uri, vars)
                .header("Authorization", "Bearer " + token)
                .retrieve()
                .body(JsonNode.class));
    }

    private JsonNode post(String step, String token, Map<String, Object> body, String uri, Object... vars) {
        return call(step, () -> rest.post().uri(uri, vars)
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode.class));
    }

    private JsonNode call(String step, Supplier<JsonNode> request) {
        try {
            JsonNode body = request.get();
            return body == null ? json.createObjectNode() : body;
        } catch (RestClientResponseException e) {
            throw new MetaCallException(parse(step, e.getResponseBodyAsString()));
        } catch (ResourceAccessException e) {
            throw new MetaCallException(new MetaError(step, null, null, null, "Could not reach Meta. Try again in a minute."));
        } catch (RestClientException e) {
            // Any other client error may name the URL, and the URL can carry a secret: say nothing of it.
            throw new MetaCallException(new MetaError(step, null, null, null, "Meta returned an answer this service could not read."));
        }
    }

    /** Meta's error object is {"error": {message, code, error_subcode, fbtrace_id}}. */
    MetaError parse(String step, String body) {
        try {
            JsonNode err = json.readTree(body == null ? "" : body).path("error");
            return new MetaError(step,
                    intOrNull(err.path("code")),
                    intOrNull(err.path("error_subcode")),
                    err.path("fbtrace_id").isTextual() ? err.path("fbtrace_id").asText() : null,
                    err.path("message").asText("Meta did not give a reason."),
                    err.path("error_user_msg").asText("").isBlank() ? null : err.path("error_user_msg").asText());
        } catch (Exception e) {
            return new MetaError(step, null, null, null, "Meta returned an answer this service does not understand.");
        }
    }

    private static Integer intOrNull(JsonNode node) {
        return node.isNumber() ? node.asInt() : null;
    }
}
