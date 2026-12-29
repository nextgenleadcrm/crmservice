package com.kvs.crm.channel.service;

import com.kvs.core.tenancy.TenantContext;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.ChannelSettings.UrlSecretState;
import com.kvs.crm.web.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The Exotel side of Settings: this tenant's ExoPhones, and the tenant's own URL secret that Exotel sends back in the ?k= of
 * its two URLs. Rotating makes a new secret; the one before it keeps working for 24 hours, so the URLs saved in Exotel don't
 * break at once. Only an admin may use it. The secret is never logged, and it is returned only by a rotation, once.
 */
@Service
public class ExotelSettingsService {

    static final String AREA = "exotel";
    static final String PROVIDER = "EXOTEL";
    /** The most ExoPhones a tenant may have when its tenant_setting row {@link #LIMIT_SETTING} is not saved (see {@link #numberLimit()}) */
    static final int DEFAULT_LIMIT = 10;
    static final String LIMIT_SETTING = "exophone_limit";
    private static final Pattern EXOPHONE = Pattern.compile("^\\+[0-9]{8,15}$");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What the Calls tab shows. baseUrl is null until CRM_PUBLIC_URL is set; the URLs are built from it. */
    public record ExotelView(boolean encryptionReady, String exophone, String baseUrl, boolean secretSet,
                             Instant secretUpdatedAt, String secretUpdatedBy, Instant previousSecretValidUntil) {
    }

    /** The two URLs with the secret, returned once by a rotation */
    public record RotatedUrls(String connectUrl, String passthruUrl, Instant previousSecretValidUntil) {
    }

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final ChannelSettings settings;
    private final LeadAccess access;
    private final TransactionTemplate tx;
    private final Clock clock;
    
    private final String contextPath;

    public ExotelSettingsService(JdbcTemplate jdbc, SecretCipher cipher, ChannelSettings settings, LeadAccess access,
                                 TransactionTemplate tx, Clock clock,
                                 
                                 @Value("${server.servlet.context-path:}") String contextPath) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.settings = settings;
        this.access = access;
        this.tx = tx;
        this.clock = clock;
        
        this.contextPath = contextPath == null ? "" : contextPath;
    }

    public ExotelView view(UserRef caller) {
        access.requireAdmin(caller);
        List<String> numbers = jdbc.queryForList("SELECT exophone FROM exotel_config ORDER BY updated_at DESC LIMIT 1", String.class);
        UrlSecretState state = settings.urlSecretState();
        return new ExotelView(cipher.ready(), numbers.isEmpty() ? null : numbers.get(0), baseUrl(), state.current().set(),
                state.current().updatedAt(), state.current().updatedBy(), state.previousUntil());
    }

    /** One ExoPhone, as the Calls page lists it (docs/plans/10-multiple-numbers.md). */
    public record ExophoneView(String exophone, String label, String whatsappPhoneNumberId, Instant updatedAt) {
    }

    /** The single-ExoPhone Settings page: saves an ExoPhone, or keeps the one already saved. */
    public ExotelView saveExophone(UserRef caller, String exophone) {
        addExophone(caller, exophone, null, null);
        return view(caller);
    }

    /** Every ExoPhone of the tenant. */
    public List<ExophoneView> listExophones(UserRef caller) {
        access.requireAdmin(caller);
        return jdbc.query("SELECT e.exophone, e.label, e.whatsapp_phone_number_id, e.updated_at FROM exotel_config e "
                        + "ORDER BY e.exophone",
                (rs, i) -> new ExophoneView(rs.getString("exophone"), rs.getString("label"), rs.getString("whatsapp_phone_number_id"),
                        rs.getTimestamp("updated_at").toInstant()));
    }

    /**
     * Adds an ExoPhone to the tenant, or updates one already saved. Its WhatsApp number, for missed-call templates, can be
     * any of the tenant's numbers.
     */
    public ExophoneView addExophone(UserRef caller, String exophone, String label, String whatsappPhoneNumberId) {
        access.requireAdmin(caller);
        String number = exophone == null ? "" : exophone.trim();
        if (!EXOPHONE.matcher(number).matches()) {
            throw ApiException.badRequest("exophone_not_e164", "The ExoPhone is in international form, for example +919900000091.");
        }
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        Optional<String> saved = jdbc.queryForList("SELECT exophone FROM exotel_config WHERE exophone = ?", String.class, number)
                .stream().findFirst();
        List<String> owners = jdbc.queryForList(
                "SELECT tenant_id FROM common.channel_number WHERE provider = ? AND external_id = ?", String.class, PROVIDER, digits(number));
        if (!owners.isEmpty() && !owners.get(0).equals(tenant)) {
            throw ApiException.conflict("exophone_owned_elsewhere", "This ExoPhone is already connected to another account.");
        }
        if (saved.isEmpty() && countExophones() >= numberLimit()) {
            throw ApiException.conflict("too_many_numbers", "This account already has the most ExoPhones it can have.");
        }
        String paired = trimToNull(whatsappPhoneNumberId);
        if (paired != null && jdbc.queryForObject("SELECT count(*) FROM whatsapp_config WHERE phone_number_id = ?",
                Integer.class, paired) == 0) {
            throw ApiException.badRequest("whatsapp_number_not_found", "The WhatsApp number for missed calls is not connected.");
        }
        String name = trimToNull(label);
        tx.executeWithoutResult(status -> {
            // The Exotel webhooks look the tenant up by the digits of the ExoPhone, so that is what is stored
            jdbc.update("INSERT INTO common.channel_number (provider, external_id, tenant_id, label) VALUES (?, ?, ?, 'ExoPhone') "
                    + "ON CONFLICT (provider, external_id) DO UPDATE SET label = EXCLUDED.label", PROVIDER, digits(number), tenant);
            jdbc.update("INSERT INTO exotel_config (exophone, label, whatsapp_phone_number_id, updated_by, updated_at) "
                            + "VALUES (?, ?, ?, ?, now()) "
                            + "ON CONFLICT (exophone) DO UPDATE SET label = EXCLUDED.label, "
                            + "whatsapp_phone_number_id = EXCLUDED.whatsapp_phone_number_id, updated_by = EXCLUDED.updated_by, updated_at = now()",
                    number, name, paired, caller.id());
            audit(caller, saved.isPresent() ? "exophone_updated" : "exophone_added", "{exophone}");
        });
        return listExophones(caller).stream().filter(e -> e.exophone().equals(number)).findFirst().orElseThrow();
    }

    /** Removes an ExoPhone. Calls to it stop reaching this tenant. */
    public void removeExophone(UserRef caller, String exophone) {
        access.requireAdmin(caller);
        String tenant = TenantContext.current().orElseThrow(() -> new IllegalStateException("No tenant in context"));
        int removed = jdbc.update("DELETE FROM exotel_config WHERE exophone = ?", exophone);
        if (removed == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "exophone_not_found", "No ExoPhone with that number is saved.");
        }
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM common.channel_number WHERE provider = ? AND external_id = ? AND tenant_id = ?",
                    PROVIDER, digits(exophone), tenant);
            audit(caller, "exophone_removed", "{exophone}");
        });
    }

    private int countExophones() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM exotel_config", Integer.class);
        return n == null ? 0 : n;
    }

    /**
     * The most ExoPhones this tenant may have: the whole number in its tenant_setting row exophone_limit, read on each save.
     * With no row, or a value that is not a whole number of 1 or more, it is {@link #DEFAULT_LIMIT}.
     */
    public int numberLimit() {
        List<String> rows = jdbc.query("SELECT value FROM tenant_setting WHERE name = ?", (rs, i) -> rs.getString(1), LIMIT_SETTING);
        if (rows.isEmpty()) {
            return DEFAULT_LIMIT;
        }
        try {
            int n = Integer.parseInt(rows.get(0).trim());
            return n >= 1 ? n : DEFAULT_LIMIT;
        } catch (NumberFormatException e) {
            return DEFAULT_LIMIT;
        }
    }

    private static String digits(String number) {
        return number.replaceAll("[^0-9]", "");
    }

    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    /**
     * Makes a new URL secret and returns the two URLs with it, once. The previous secret keeps working for 24 hours.
     * Needs the encryption key and CRM_PUBLIC_URL, because the URLs are built from the public address.
     */
    public RotatedUrls rotateSecret(UserRef caller) {
        access.requireAdmin(caller);
        if (!cipher.ready()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "encryption_not_configured",
                    "The server has no encryption key (CRM_ENCRYPTION_KEY), so the secret can't be saved.");
        }
        String base = baseUrl();
        if (base == null) {
            throw ApiException.conflict("public_url_not_set", "Set CRM_PUBLIC_URL on the server first. The URLs are built from it.");
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String encrypted = cipher.encrypt(secret);
        Instant now = clock.instant();
        Instant previousUntil = now.plus(ChannelSettings.ROTATION_GRACE);
        // This tenant's own channel_secret table: another tenant's URL secret is never read or replaced here
        boolean hadSecret = !jdbc.queryForList(
                "SELECT value_enc FROM channel_secret WHERE provider = ? AND name = 'url_secret'", String.class, PROVIDER).isEmpty();
        tx.executeWithoutResult(status -> {
            // The row being replaced becomes the previous secret, with its end time
            jdbc.update("INSERT INTO channel_secret (provider, name, value_enc, previous_enc, previous_until, updated_by, updated_at) "
                            + "VALUES (?, 'url_secret', ?, NULL, NULL, ?, ?) "
                            + "ON CONFLICT (provider, name) DO UPDATE SET previous_enc = channel_secret.value_enc, "
                            + "previous_until = ?, value_enc = EXCLUDED.value_enc, "
                            + "updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                    PROVIDER, encrypted, caller.id(), Timestamp.from(now), Timestamp.from(previousUntil));
            audit(caller, "secret_rotated", "{url_secret}");
        });
        // The transaction has committed by now, so the next read sees the new secret
        settings.invalidate();
        return new RotatedUrls(
                base + "/connect?k=" + secret,
                base + "/passthru?k=" + secret,
                hadSecret ? previousUntil : null);
    }

    /** The public base of the Exotel URLs, or null when CRM_PUBLIC_URL is not set */
    String baseUrl() {
        String origin = settings.publicOrigin();
        if (origin == null) {
            return null;
        }
        return origin + contextPath + "/api/v1/public/webhooks/exotel";
    }

    private void audit(UserRef caller, String action, String fields) {
        jdbc.update("INSERT INTO settings_audit (area, action, fields, outcome, changed_by) VALUES (?, ?, ?::text[], 'ok', ?)",
                AREA, action, fields, caller.id());
    }
}
