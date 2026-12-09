package com.quadrofleet.sim;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Fetches the station's /health JSON (epoch-millisecond timestamps) and prints how old each one is. */
final class HealthProbe {

    private static final Pattern FIELD = Pattern.compile("\"(\\w+)\"\\s*:\\s*(-?\\d+)");
    private static final Map<String, String> LABELS = new LinkedHashMap<>();

    static {
        LABELS.put("lastControlSendMs", "control sent");
        LABELS.put("lastTelemetryPacketMs", "telemetry rx");
        LABELS.put("lastOipcPacketMs", "openipc rx");
        LABELS.put("lastVideoRelayPacketMs", "video packet");
        LABELS.put("lastVideoFrameMs", "video frame");
    }

    private final URI uri;
    private final HttpClient client = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofMillis(1500))
            .build();

    HealthProbe(String url) {
        this.uri = URI.create(url);
    }

    String poll() {
        String time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
        try {
            HttpResponse<String> r = client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            long now = System.currentTimeMillis();
            Map<String, Long> values = new LinkedHashMap<>();
            Matcher m = FIELD.matcher(r.body());
            while (m.find()) values.put(m.group(1), Long.parseLong(m.group(2)));
            if (values.isEmpty()) {
                return "[health " + time + "] HTTP " + r.statusCode() + ", unexpected body: " + r.body();
            }
            StringBuilder sb = new StringBuilder("[health " + time + "] HTTP " + r.statusCode());
            LABELS.forEach((key, label) -> {
                Long v = values.get(key);
                sb.append("\n   ").append(String.format("%-13s", label));
                if (v == null) sb.append("missing");
                else if (v == 0) sb.append("never");
                else {
                    long age = now - v;
                    sb.append(age).append(" ms ago").append(age > 1000 ? "   <-- STALE" : "");
                }
            });
            return sb.toString();
        } catch (Exception e) {
            return "[health " + time + "] " + uri + " unreachable: " + e.getClass().getSimpleName()
                    + (e.getMessage() != null ? " " + e.getMessage() : "") + " (is the station running?)";
        }
    }
}
