package lk.gov.ciaboc.hrms.recruitment;

import com.fasterxml.jackson.databind.JsonNode;
import lk.gov.ciaboc.hrms.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;

import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Spec v2.1 REQ 8: SOR guided form → official format → versioned approval and lock → Publisher-only publishing with
 * preview / confirmation → per-channel results with retry that never re-posts → update and withdrawal with history.
 */
class SorPublishingIntegrationTest extends IntegrationTestBase {
    @Autowired
    JdbcTemplate jdbc;

    @Test
    void sorPreparationApprovalAndPublishing() throws Exception {
        String hr = login("hr", "Demo@12345");
        String headHr = login("headhr", "Demo@12345");
        String publisher = login("publisher", "Demo@12345");
        Long io = jdbc.queryForObject("SELECT id FROM designation WHERE code = 'IO'", Long.class);
        String grade = jdbc.queryForObject("SELECT grade FROM designation WHERE id = ?", String.class, io);

        // ---------------------------------------------------------------- 8.1 guided form; grade defaults from designation
        Map<String, Object> form = new HashMap<>(Map.of("designationId", io, "title", "Investigating Officer",
                "educationalQualifications", "A degree from a recognised university", "ageMin", 22, "ageMax", 35,
                "ageReference", "the closing date of applications", "selectionMethod", "OPEN_COMPETITIVE_EXAM",
                "serviceReference", "PA Circular 01/2026", "competencies", "Integrity; analytical thinking"));
        form.put("salaryCode", "MN-4");
        MvcResult cr = postJson(hr, "/api/recruitment/sor", form);
        expectStatus(cr, 200);
        JsonNode sor = body(cr);
        long sorId = sor.get("id").asLong();
        assertThat(sor.get("versionNo").asInt()).isEqualTo(1);
        assertThat(sor.get("status").asText()).isEqualTo("DRAFT");
        if (grade != null) assertThat(sor.get("grade").asText()).isEqualTo(grade);

        // Publisher cannot prepare SORs.
        expectStatus(postJson(publisher, "/api/recruitment/sor", form), 403);

        // Incomplete (no experience) cannot be submitted.
        expectStatus(postJson(hr, "/api/recruitment/sor/" + sorId + "/submit", Map.of()), 422);
        form.put("experience", "Two years in investigation or audit");
        form.put("translations", Map.of("si", Map.of("title", "විමර්ශන නිලධාරී")));
        if (grade == null) form.put("grade", "SL-1");
        expectStatus(putJson(hr, "/api/recruitment/sor/" + sorId, form), 200);

        // ---------------------------------------------------------------- 8.2 official format per language
        JsonNode en = getJson(hr, "/api/recruitment/sor/" + sorId + "/render?lang=en");
        assertThat(en.get("text").asText()).contains("Investigating Officer").contains("22").contains("35").contains("PA Circular 01/2026");
        assertThat(en.get("blocks").get(0).get("kind").asText()).isEqualTo("heading");
        JsonNode si = getJson(hr, "/api/recruitment/sor/" + sorId + "/render?lang=si");
        assertThat(si.get("text").asText()).contains("විමර්ශන නිලධාරී");
        assertThat(si.get("untranslated").size()).isGreaterThan(0);
        MvcResult pdf = mvc.perform(get("/api/recruitment/sor/" + sorId + "/pdf?lang=en").header("Authorization", hr)).andReturn();
        assertThat(pdf.getResponse().getStatus()).isEqualTo(200);
        assertThat(pdf.getResponse().getContentType()).isEqualTo("application/pdf");
        assertThat(new String(pdf.getResponse().getContentAsByteArray(), 0, 5)).isEqualTo("%PDF-");

        // ---------------------------------------------------------------- 8.3 approval workflow and lock
        MvcResult sub = postJson(hr, "/api/recruitment/sor/" + sorId + "/submit", Map.of());
        expectStatus(sub, 200);
        long wf = body(sub).get("workflowInstanceId").asLong();
        expectStatus(putJson(hr, "/api/recruitment/sor/" + sorId, form), 422); // pending → not editable
        expectStatus(postJson(headHr, "/api/workflow/instances/" + wf + "/act", Map.of("decision", "APPROVE", "comment", "ok")), 200);
        sor = getJson(hr, "/api/recruitment/sor/" + sorId);
        assertThat(sor.get("status").asText()).isEqualTo("APPROVED");
        assertThat(sor.get("locked").asBoolean()).isTrue();
        expectStatus(putJson(hr, "/api/recruitment/sor/" + sorId, form), 422); // locked
        expectStatus(postJson(hr, "/api/recruitment/sor/" + sorId + "/versions", Map.of("reason", "")), 400); // reason required

        // ---------------------------------------------------------------- vacancy to advertise
        String ref = "VAC-SOR-" + (System.nanoTime() % 1_000_000);
        jdbc.update("INSERT INTO rec_vacancy (version, created_at, created_by, reference_no, title, designation_id, org_unit_code, num_posts, status, "
                + "exam_weight, interview_weight, trigger_code, source, expected_date, filled_posts) VALUES (0, now(), 'test', ?, 'Investigating Officer', ?, "
                + "'INV-HO', 2, 'OPEN', 60, 40, 'MANUAL', 'MANUAL', CURRENT_DATE, 0)", ref, io);
        long vacancyId = jdbc.queryForObject("SELECT id FROM rec_vacancy WHERE reference_no = ?", Long.class, ref);
        LocalDate open = LocalDate.now();
        LocalDate close = LocalDate.now().plusDays(21);

        // X is switched on but has no endpoint/token → that channel fails; WEBSITE is switched off → simulated.
        jdbc.update("UPDATE integration_config SET enabled = TRUE, endpoint_url = NULL WHERE code = 'X'");
        jdbc.update("UPDATE integration_config SET enabled = FALSE WHERE code = 'WEBSITE'");
        try {
            Map<String, Object> req = new HashMap<>(Map.of("vacancyId", vacancyId, "sorId", sorId, "openingDate", open.toString(),
                    "closingDate", close.toString(), "channels", List.of("WEBSITE", "X")));

            // ------------------------------------------------------------ 8.5 only the Publisher; preview before publishing
            expectStatus(postJson(hr, "/api/recruitment/publishing/preview", req), 403);
            MvcResult pr = postJson(publisher, "/api/recruitment/publishing/preview", req);
            expectStatus(pr, 200);
            JsonNode preview = body(pr);
            String hash = preview.get("previewHash").asText();
            JsonNode posts = preview.get("posts");
            assertThat(posts.size()).isEqualTo(2);
            for (JsonNode p : posts) {
                assertThat(p.get("content").asText()).contains(ref); // built from the SOR + vacancy, nothing retyped
                if ("X".equals(p.get("channel").asText())) assertThat(p.get("length").asInt()).isLessThanOrEqualTo(280);
            }
            req.put("previewHash", "not-the-preview");
            expectStatus(postJson(publisher, "/api/recruitment/publishing", req), 422);
            req.put("previewHash", hash);

            // ------------------------------------------------------------ 8.6 per-channel results
            MvcResult pub = postJson(publisher, "/api/recruitment/publishing", req);
            expectStatus(pub, 200);
            JsonNode publication = body(pub);
            long pubId = publication.get("id").asLong();
            assertThat(publication.get("status").asText()).isEqualTo("PARTIAL");
            assertThat(postStatus(publication, "WEBSITE")).isEqualTo("SIMULATED");
            assertThat(postStatus(publication, "X")).isEqualTo("FAILED");
            assertThat(post(publication, "X").get("lastError").asText()).contains("not configured");
            assertThat(post(publication, "WEBSITE").get("postUrl").asText()).contains(ref);
            assertThat(getJson(hr, "/api/recruitment/vacancies/" + vacancyId).get("status").asText()).isEqualTo("ADVERTISED");
            // A second publication of an advertised vacancy is refused.
            expectStatus(postJson(publisher, "/api/recruitment/publishing/preview", req), 422);

            // Retry re-sends only the failed channel.
            jdbc.update("UPDATE integration_config SET enabled = FALSE WHERE code = 'X'");
            JsonNode retried = body(postJson(publisher, "/api/recruitment/publishing/" + pubId + "/retry", Map.of()));
            assertThat(retried.get("status").asText()).isEqualTo("PUBLISHED");
            assertThat(postStatus(retried, "X")).isEqualTo("SIMULATED");
            assertThat(post(retried, "X").get("attempts").asInt()).isEqualTo(2);
            assertThat(post(retried, "WEBSITE").get("attempts").asInt()).isEqualTo(1);
            expectStatus(postJson(publisher, "/api/recruitment/publishing/" + pubId + "/retry", Map.of()), 422);

            // Public feed for the applicant portal / website.
            JsonNode feed = body(mvc.perform(get("/api/public/vacancies")).andReturn());
            assertThat(feed.findValues("reference").stream().map(JsonNode::asText).toList()).contains(ref);

            // ------------------------------------------------------------ 8.3 new version with a reason; 8.7 update
            MvcResult nv = postJson(hr, "/api/recruitment/sor/" + sorId + "/versions", Map.of("reason", "Age limit revised by circular 02/2026"));
            expectStatus(nv, 200);
            long v2 = body(nv).get("id").asLong();
            assertThat(body(nv).get("versionNo").asInt()).isEqualTo(2);
            form.put("ageMax", 40);
            expectStatus(putJson(hr, "/api/recruitment/sor/" + v2, form), 200);
            long wf2 = body(postJson(hr, "/api/recruitment/sor/" + v2 + "/submit", Map.of())).get("workflowInstanceId").asLong();
            expectStatus(postJson(headHr, "/api/workflow/instances/" + wf2 + "/act", Map.of("decision", "APPROVE")), 200);
            assertThat(getJson(hr, "/api/recruitment/sor/" + sorId).get("status").asText()).isEqualTo("SUPERSEDED");

            expectStatus(postJson(publisher, "/api/recruitment/publishing/" + pubId + "/update", Map.of("sorId", v2)), 400); // reason required
            MvcResult up = postJson(publisher, "/api/recruitment/publishing/" + pubId + "/update", Map.of("sorId", v2,
                    "closingDate", close.plusDays(7).toString(), "reason", "SOR v2 and extended closing date"));
            expectStatus(up, 200);
            JsonNode updated = body(up);
            assertThat(post(updated, "WEBSITE").get("content").asText()).contains(close.plusDays(7).format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy")));
            assertThat(updated.get("sorRef").asText()).endsWith("v2");
            // X does not allow edits → a manual follow-up is recorded instead.
            assertThat(hasEvent(updated, "X", "UPDATE", "MANUAL")).isTrue();
            assertThat(hasEvent(updated, "WEBSITE", "UPDATE", "SIMULATED")).isTrue();

            // ------------------------------------------------------------ 8.7 withdrawal with reason and history
            expectStatus(postJson(publisher, "/api/recruitment/publishing/" + pubId + "/withdraw", Map.of("reason", "")), 400);
            JsonNode wd = body(postJson(publisher, "/api/recruitment/publishing/" + pubId + "/withdraw", Map.of("reason", "Recruitment postponed")));
            assertThat(wd.get("status").asText()).isEqualTo("WITHDRAWN");
            assertThat(postStatus(wd, "WEBSITE")).isEqualTo("WITHDRAWN");
            assertThat(hasEvent(wd, "WEBSITE", "WITHDRAW", "SIMULATED")).isTrue();
            assertThat(hasEvent(wd, "X", "PUBLISH", "FAILED")).isTrue();
            assertThat(getJson(hr, "/api/recruitment/vacancies/" + vacancyId).get("status").asText()).isEqualTo("OPEN");
        } finally {
            jdbc.update("UPDATE integration_config SET enabled = FALSE WHERE code IN ('X', 'WEBSITE')");
        }
    }

    private static JsonNode post(JsonNode publication, String channel) {
        for (JsonNode p : publication.get("posts")) if (channel.equals(p.get("channel").asText())) return p;
        throw new AssertionError("No post for " + channel);
    }

    private static String postStatus(JsonNode publication, String channel) {
        return post(publication, channel).get("status").asText();
    }

    private static boolean hasEvent(JsonNode publication, String channel, String action, String outcome) {
        for (JsonNode e : publication.get("events"))
            if (channel.equals(e.get("channel").asText()) && action.equals(e.get("action").asText()) && outcome.equals(e.get("outcome").asText()))
                return true;
        return false;
    }
}
