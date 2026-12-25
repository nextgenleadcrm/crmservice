package com.kvs.crm.channel.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.kvs.crm.auth.service.LeadAccess;
import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.web.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Billing tab's figures, read from Meta's analytics for the account (pricing_analytics and call_analytics). Admins only.
 * Meta's numbers are approximate and can differ from the invoice. Answers are kept for 15 minutes per account and range,
 * so opening the tab does not call Meta every time.
 *
 * <p>Meta gives no costs for an account that is billed through a partner and refuses the whole question when it asks for them.
 * The counts are then read without the costs, and every cost is null: not shown, which is not the same as zero.
 */
@Service
public class BillingSummaryService {

    static final int MAX_DAYS = 365; // Meta keeps one year of analytics; the window starts one day inside it (see summary)
    static final long CACHE_SECONDS = 15 * 60;

    /** One row of a breakdown: a pricing category or a call direction. The cost is null when Meta does not show costs. */
    public record Line(String name, long volume, BigDecimal cost) {
    }

    public record Messages(long volume, BigDecimal cost, List<Line> byCategory) {
    }

    /** averageSeconds is weighted by call count; null when there were no calls. */
    public record Calls(long count, Double averageSeconds, BigDecimal cost, List<Line> byDirection) {
    }

    public record Summary(int days, Instant from, Instant to, Messages messages, Calls calls, Instant fetchedAt, boolean cached) {
    }

    private record Cached(Summary summary, Instant at) {
    }

    private final JdbcTemplate jdbc;
    private final LeadAccess access;
    private final ChannelSettings settings;
    private final MetaGraph meta;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public BillingSummaryService(JdbcTemplate jdbc, LeadAccess access, ChannelSettings settings, MetaGraph meta, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.settings = settings;
        this.meta = meta;
        this.clock = clock;
    }

    public Summary summary(UserRef caller, int days, boolean refresh) {
        access.requireAdmin(caller);
        if (days < 1 || days > MAX_DAYS) {
            throw ApiException.badRequest("days_out_of_range", "Pick between 1 and " + MAX_DAYS + " days.");
        }
        Instant now = clock.instant();
        // The account is the tenant's: its WABA and the token of its default number (the same token the sends use)
        List<String[]> rows = jdbc.query("SELECT waba_id, phone_number_id FROM whatsapp_config ORDER BY is_default DESC LIMIT 1",
                (rs, i) -> new String[] {rs.getString("waba_id"), rs.getString("phone_number_id")});
        if (rows.isEmpty()) {
            throw ApiException.conflict("no_number", "Connect a WhatsApp number first. Its billing figures come from Meta.");
        }
        String waba = rows.get(0)[0];
        String pnid = rows.get(0)[1];
        String key = waba + ":" + days;
        Cached hit = cache.get(key);
        if (!refresh && hit != null && hit.at().plusSeconds(CACHE_SECONDS).isAfter(now)) {
            Summary s = hit.summary();
            return new Summary(s.days(), s.from(), s.to(), s.messages(), s.calls(), s.fetchedAt(), true);
        }

        String token = settings.accessToken(pnid);
        if (token == null || token.isBlank()) {
            throw ApiException.conflict("no_token", "The saved access token can't be read. Enter it again in the number settings.");
        }
        // Meta rejects a call-analytics start of exactly one year back (code 100), so the window starts a day inside it
        long start = now.minusSeconds(Math.min(days, MAX_DAYS - 1) * 86_400L).getEpochSecond();
        long end = now.getEpochSecond();
        boolean costs = true;
        JsonNode pricing;
        JsonNode calls;
        try {
            pricing = meta.pricingAnalytics("billing.messages", token, waba, start, end, true);
            calls = meta.callAnalytics("billing.calls", token, waba, start, end, true);
        } catch (MetaCallException e) {
            if (!MetaGraph.costNotShown(e.error())) {
                throw e;
            }
            costs = false;
            pricing = meta.pricingAnalytics("billing.messages", token, waba, start, end, false);
            calls = meta.callAnalytics("billing.calls", token, waba, start, end, false);
        }

        Summary fresh = new Summary(days, Instant.ofEpochSecond(start), Instant.ofEpochSecond(end),
                parseMessages(pricing, costs), parseCalls(calls, costs), now, false);
        cache.put(key, new Cached(fresh, now));
        return fresh;
    }

    /** data[].data_points[] with pricing_category, volume and cost, summed by category. */
    static Messages parseMessages(JsonNode body, boolean costs) {
        Map<String, long[]> volume = new LinkedHashMap<>();
        Map<String, BigDecimal> cost = new LinkedHashMap<>();
        for (JsonNode point : points(body)) {
            String category = point.path("pricing_category").asText("UNKNOWN");
            volume.computeIfAbsent(category, k -> new long[1])[0] += point.path("volume").asLong(0);
            cost.merge(category, money(point.path("cost")), BigDecimal::add);
        }
        List<Line> lines = new ArrayList<>();
        long total = 0;
        BigDecimal totalCost = BigDecimal.ZERO;
        for (String category : volume.keySet()) {
            long v = volume.get(category)[0];
            BigDecimal c = cost.get(category);
            lines.add(new Line(category, v, costs ? c : null));
            total += v;
            totalCost = totalCost.add(c);
        }
        return new Messages(total, costs ? totalCost : null, lines);
    }

    /** data[].data_points[] with direction, count, average_duration (seconds) and cost. */
    static Calls parseCalls(JsonNode body, boolean costs) {
        Map<String, long[]> count = new LinkedHashMap<>();
        Map<String, BigDecimal> cost = new LinkedHashMap<>();
        long totalCount = 0;
        double weightedSeconds = 0;
        BigDecimal totalCost = BigDecimal.ZERO;
        for (JsonNode point : points(body)) {
            String direction = point.path("direction").asText("UNKNOWN");
            long n = point.path("count").asLong(0);
            count.computeIfAbsent(direction, k -> new long[1])[0] += n;
            BigDecimal c = money(point.path("cost"));
            cost.merge(direction, c, BigDecimal::add);
            totalCost = totalCost.add(c);
            totalCount += n;
            weightedSeconds += n * point.path("average_duration").asDouble(0);
        }
        List<Line> lines = new ArrayList<>();
        for (String direction : count.keySet()) {
            lines.add(new Line(direction, count.get(direction)[0], costs ? cost.get(direction) : null));
        }
        Double average = totalCount == 0 ? null : Math.round(weightedSeconds / totalCount * 10) / 10.0;
        return new Calls(totalCount, average, costs ? totalCost : null, lines);
    }

    /** Every data point of every node in a Meta analytics answer. An answer with no data is empty, not an error. */
    private static List<JsonNode> points(JsonNode body) {
        List<JsonNode> out = new ArrayList<>();
        if (body == null) {
            return out;
        }
        for (JsonNode node : body.path("data")) {
            for (JsonNode point : node.path("data_points")) {
                out.add(point);
            }
        }
        return out;
    }

    private static BigDecimal money(JsonNode node) {
        return node.isNumber() ? node.decimalValue() : BigDecimal.ZERO;
    }
}
