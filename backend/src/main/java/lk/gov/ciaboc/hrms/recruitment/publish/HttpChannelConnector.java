package lk.gov.ciaboc.hrms.recruitment.publish;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * HTTP connector for the publishing channels (N-6). The endpoint of each channel is configured in integration_config;
 * the access token is never stored in the database.
 * <ul>
 *   <li>FACEBOOK – Graph API. Endpoint = {@code https://graph.facebook.com/<version>/<page-id>}; posts to {@code /feed},
 *   edits and deletes {@code /<post-id>}. Token = page access token.</li>
 *   <li>X – API v2. Endpoint = {@code https://api.x.com/2/tweets}; POST to create, DELETE {@code /<id>} to remove. Posts
 *   cannot be edited. Token = OAuth 2.0 user-context bearer token.</li>
 *   <li>WEBSITE, APPLICANT_PORTAL, LINKEDIN and any other code – generic JSON: POST {@code endpoint} to create, PUT
 *   {@code endpoint/<id>} to update, DELETE {@code endpoint/<id>} to remove; the response is {@code {"id": .., "url": ..}}.
 *   For LinkedIn this is the Commission's relay to the LinkedIn Posts API.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class HttpChannelConnector implements ChannelConnector {
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();

    @Override
    public Result post(Target t, Message m) {
        return switch (t.channel()) {
            case "FACEBOOK" -> {
                JsonNode r = send(t, "POST", t.endpoint() + "/feed", form(Map.of("message", m.content(), "link", nz(m.link()))), FORM);
                String id = text(r, "id");
                yield new Result(id, "https://www.facebook.com/" + id);
            }
            case "X" -> {
                JsonNode r = send(t, "POST", t.endpoint(), body(Map.of("text", m.content())), JSON);
                String id = text(r.path("data"), "id");
                yield new Result(id, "https://x.com/i/web/status/" + id);
            }
            default -> {
                JsonNode r = send(t, "POST", t.endpoint(), body(generic(t, m)), JSON);
                yield new Result(text(r, "id"), r.hasNonNull("url") ? r.get("url").asText() : m.link());
            }
        };
    }

    @Override
    public Result update(Target t, String externalId, Message m) {
        return switch (t.channel()) {
            case "FACEBOOK" -> {
                send(t, "POST", graphRoot(t.endpoint()) + "/" + enc(externalId), form(Map.of("message", m.content())), FORM);
                yield new Result(externalId, "https://www.facebook.com/" + externalId);
            }
            case "X" -> throw new ChannelException("X posts cannot be edited");
            default -> {
                JsonNode r = send(t, "PUT", t.endpoint() + "/" + enc(externalId), body(generic(t, m)), JSON);
                yield new Result(externalId, r != null && r.hasNonNull("url") ? r.get("url").asText() : m.link());
            }
        };
    }

    @Override
    public void remove(Target t, String externalId) {
        String url = "FACEBOOK".equals(t.channel()) ? graphRoot(t.endpoint()) + "/" + enc(externalId) : t.endpoint() + "/" + enc(externalId);
        send(t, "DELETE", url, null, null);
    }

    // ------------------------------------------------------------------ http

    private static final String JSON = "application/json";
    private static final String FORM = "application/x-www-form-urlencoded";

    private JsonNode send(Target t, String method, String url, String payload, String contentType) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(t.timeout())
                .header("Authorization", "Bearer " + t.token())
                .header("Accept", JSON);
        if (payload == null) b.method(method, HttpRequest.BodyPublishers.noBody());
        else b.header("Content-Type", contentType).method(method, HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        HttpResponse<String> res;
        try {
            res = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException e) {
            throw new ChannelException("The channel did not respond within " + t.timeout().toSeconds() + " seconds", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ChannelException("Interrupted while contacting the channel", e);
        } catch (Exception e) {
            throw new ChannelException("Could not reach the channel: " + e.getMessage(), e);
        }
        if (res.statusCode() / 100 != 2)
            throw new ChannelException("The channel refused the request (HTTP " + res.statusCode() + ")" + errorText(res.body()));
        if (res.body() == null || res.body().isBlank()) return null;
        try {
            return json.readTree(res.body());
        } catch (Exception e) {
            return null;
        }
    }

    private Map<String, Object> generic(Target t, Message m) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("channel", t.channel());
        p.put("reference", m.reference());
        p.put("title", m.title());
        p.put("content", m.content());
        p.put("openingDate", m.openingDate() == null ? null : m.openingDate().toString());
        p.put("closingDate", m.closingDate() == null ? null : m.closingDate().toString());
        p.put("link", m.link());
        return p;
    }

    private String body(Map<String, ?> m) {
        try {
            return json.writeValueAsString(m);
        } catch (Exception e) {
            throw new ChannelException("Could not prepare the post", e);
        }
    }

    private static String form(Map<String, String> m) {
        StringBuilder sb = new StringBuilder();
        m.forEach((k, v) -> {
            if (v == null || v.isEmpty()) return;
            if (!sb.isEmpty()) sb.append('&');
            sb.append(enc(k)).append('=').append(enc(v));
        });
        return sb.toString();
    }

    private String errorText(String body) {
        if (body == null || body.isBlank()) return "";
        try {
            JsonNode n = json.readTree(body);
            JsonNode msg = n.path("error").path("message");
            if (msg.isTextual()) return ": " + clip(msg.asText());
            if (n.path("detail").isTextual()) return ": " + clip(n.path("detail").asText());
            if (n.path("message").isTextual()) return ": " + clip(n.path("message").asText());
        } catch (Exception ignored) {
            // not JSON
        }
        return ": " + clip(body);
    }

    private static String text(JsonNode n, String field) {
        if (n == null || !n.hasNonNull(field)) throw new ChannelException("The channel accepted the request but returned no post id");
        return n.get(field).asText();
    }

    /** https://graph.facebook.com/v19.0/<page-id> -> https://graph.facebook.com/v19.0 */
    private static String graphRoot(String endpoint) {
        String e = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        return e.substring(0, e.lastIndexOf('/'));
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String clip(String s) {
        String x = s.replaceAll("\\s+", " ").trim();
        return x.length() > 300 ? x.substring(0, 300) + "…" : x;
    }
}
