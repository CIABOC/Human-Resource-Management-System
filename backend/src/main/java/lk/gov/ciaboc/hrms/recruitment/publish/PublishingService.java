package lk.gov.ciaboc.hrms.recruitment.publish;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lk.gov.ciaboc.hrms.audit.AuditAction;
import lk.gov.ciaboc.hrms.audit.AuditService;
import lk.gov.ciaboc.hrms.common.ApiException;
import lk.gov.ciaboc.hrms.integration.IntegrationConfig;
import lk.gov.ciaboc.hrms.integration.IntegrationConfigRepository;
import lk.gov.ciaboc.hrms.masterdata.SettingsService;
import lk.gov.ciaboc.hrms.recruitment.RecruitmentEntities.Vacancy;
import lk.gov.ciaboc.hrms.recruitment.RecruitmentEntities.VacancyStatus;
import lk.gov.ciaboc.hrms.recruitment.RecruitmentService;
import lk.gov.ciaboc.hrms.recruitment.publish.PublishEntities.*;
import lk.gov.ciaboc.hrms.recruitment.sor.SorEntities.Sor;
import lk.gov.ciaboc.hrms.recruitment.sor.SorEntities.SorStatus;
import lk.gov.ciaboc.hrms.recruitment.sor.SorService;
import lk.gov.ciaboc.hrms.security.CurrentUser;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Publishing an approved SOR / vacancy to the official channels (spec v2.1 REQ 8.4-8.7).
 * <ul>
 *   <li>8.4 the Publisher picks the channels; each post is built from the SOR with the channel's template, no retyping;</li>
 *   <li>8.5 {@link #preview} shows exactly what will be posted; {@link #publish} accepts only the previewed content
 *   (hash check). Only SOR_PUBLISH holders reach these methods (controller);</li>
 *   <li>8.6 each channel is recorded separately (status, link, time, attempts, error). The publication row is committed
 *   before any channel is contacted and every channel result is committed on its own, so {@link #retry} re-sends only
 *   the channels that failed — successful posts are never duplicated;</li>
 *   <li>8.7 {@link #update} and {@link #withdraw} act on each channel where the platform allows it (publish.can-update /
 *   publish.can-withdraw) and record a manual follow-up where it does not. Every attempt is kept in rec_publication_event
 *   and the audit log.</li>
 * </ul>
 * A channel whose connector is switched off in integration_config is recorded as SIMULATED (nothing leaves the system).
 */
@Service
public class PublishingService {
    private static final String ENTITY = "Publication";
    private static final DateTimeFormatter D = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final Set<PostStatus> RETRYABLE = EnumSet.of(PostStatus.FAILED, PostStatus.PENDING);

    private final PublicationRepository publications;
    private final PublicationPostRepository posts;
    private final PublicationEventRepository events;
    private final RecruitmentService recruitment;
    private final SorService sorService;
    private final IntegrationConfigRepository integrations;
    private final SettingsService settings;
    private final ChannelConnector connector;
    private final Environment env;
    private final AuditService audit;
    private final EntityManager em;
    private final TransactionTemplate tx;

    public PublishingService(PublicationRepository publications, PublicationPostRepository posts, PublicationEventRepository events,
                             RecruitmentService recruitment, SorService sorService, IntegrationConfigRepository integrations,
                             SettingsService settings, ChannelConnector connector, Environment env, AuditService audit,
                             EntityManager em, PlatformTransactionManager txm) {
        this.publications = publications;
        this.posts = posts;
        this.events = events;
        this.recruitment = recruitment;
        this.sorService = sorService;
        this.integrations = integrations;
        this.settings = settings;
        this.connector = connector;
        this.env = env;
        this.audit = audit;
        this.em = em;
        this.tx = new TransactionTemplate(txm);
    }

    // ===================================================================== channels

    public enum Mode {LIVE, SIMULATED, NOT_CONFIGURED}

    public record ChannelInfo(String code, String name, Mode mode, boolean canUpdate, boolean canWithdraw, Integer maxLength,
                              String note) {
    }

    @Transactional(readOnly = true)
    public List<ChannelInfo> channels() {
        List<ChannelInfo> out = new ArrayList<>();
        for (String code : csv(settings.get("publish.channels", "WEBSITE,APPLICANT_PORTAL"))) out.add(channel(code));
        return out;
    }

    private ChannelInfo channel(String code) {
        Optional<IntegrationConfig> ic = integrations.findByCode(code);
        Mode mode = mode(code, ic.orElse(null));
        String note = switch (mode) {
            case LIVE -> "Posts are sent to " + ic.map(IntegrationConfig::getEndpointUrl).orElse("the channel");
            case SIMULATED -> "Connector switched off: the post is recorded but not sent";
            case NOT_CONFIGURED -> "Connector switched on but the endpoint or access token is missing: posting will fail";
        };
        int max = settings.getInt("publish.max-length." + code, 0);
        return new ChannelInfo(code, ic.map(IntegrationConfig::getName).orElse(code), mode, csv(settings.get("publish.can-update", "")).contains(code),
                csv(settings.get("publish.can-withdraw", "")).contains(code), max > 0 ? max : null, note);
    }

    private Mode mode(String code, IntegrationConfig ic) {
        if (ic == null || !ic.isEnabled()) return Mode.SIMULATED;
        return blank(ic.getEndpointUrl()) || blank(token(code)) ? Mode.NOT_CONFIGURED : Mode.LIVE;
    }

    /** Access tokens come from the secrets vault / environment (APP_PUBLISHING_CREDENTIALS_<CODE>), never the database. */
    private String token(String code) {
        return env.getProperty("app.publishing.credentials." + code);
    }

    // ===================================================================== 8.4 / 8.5 preview

    public record PublishRequest(Long vacancyId, Long sorId, LocalDate openingDate, LocalDate closingDate, List<String> channels,
                                 String previewHash) {
    }

    public record PostPreview(String channel, String channelName, Mode mode, String title, String content, int length,
                              Integer maxLength, boolean shortened) {
    }

    public record PublishPreview(Long vacancyId, String vacancyRef, String vacancyTitle, Long sorId, String sorRef,
                                 LocalDate openingDate, LocalDate closingDate, List<PostPreview> posts, List<String> warnings,
                                 String previewHash) {
    }

    @Transactional(readOnly = true)
    public PublishPreview preview(PublishRequest r) {
        Checked c = check(r);
        List<PostPreview> list = build(c);
        List<String> warnings = new ArrayList<>();
        for (PostPreview p : list) {
            if (p.mode() == Mode.SIMULATED) warnings.add(p.channelName() + ": connector is switched off; the post will be recorded but not sent.");
            if (p.mode() == Mode.NOT_CONFIGURED) warnings.add(p.channelName() + ": endpoint or access token missing; this channel will fail.");
            if (p.shortened()) warnings.add(p.channelName() + ": text shortened to the " + p.maxLength() + "-character limit.");
        }
        List<String> untranslated = sorService.untranslated(c.sor());
        if (!untranslated.isEmpty()) warnings.add("The SOR has " + untranslated.size() + " untranslated Sinhala/Tamil field(s); posts use the English text.");
        if (c.vacancy().getStatus() == VacancyStatus.CLOSED) warnings.add("The vacancy is closed; publishing re-advertises it with the new dates.");
        return new PublishPreview(c.vacancy().getId(), c.vacancy().getReferenceNo(), c.vacancy().getTitle(), c.sor().getId(),
                c.sor().getSorNo() + " v" + c.sor().getVersionNo(), r.openingDate(), r.closingDate(), list, warnings, hash(c, list));
    }

    private record Checked(Vacancy vacancy, Sor sor, LocalDate opening, LocalDate closing, List<String> channels) {
    }

    private Checked check(PublishRequest r) {
        if (r.vacancyId() == null) throw ApiException.badRequest("Choose the vacancy to advertise");
        Vacancy v = recruitment.vacancy(r.vacancyId());
        if (v.getStatus() == VacancyStatus.ADVERTISED)
            throw ApiException.rule("ALREADY_ADVERTISED", "Vacancy " + v.getReferenceNo() + " is already advertised; update or withdraw its publication instead");
        if (v.getStatus() != VacancyStatus.OPEN && v.getStatus() != VacancyStatus.CLOSED)
            throw ApiException.rule("VACANCY_NOT_OPEN", "Only an open (or closed, to re-advertise) vacancy can be published; " + v.getReferenceNo() + " is "
                    + v.getStatus().name().toLowerCase());
        publications.findByVacancyIdOrderByIdDesc(v.getId()).stream().filter(p -> p.getStatus() != PublicationStatus.WITHDRAWN).findFirst()
                .ifPresent(p -> {
                    throw ApiException.rule("ACTIVE_PUBLICATION", "Publication #" + p.getId() + " of this vacancy is still "
                            + p.getStatus().name().toLowerCase() + "; retry its failed channels or withdraw it first");
                });
        if (recruitment.remainingPosts(v) <= 0) throw ApiException.rule("NO_POSTS", "All posts of this vacancy are already filled");
        Long sorId = r.sorId() != null ? r.sorId() : v.getSorId();
        if (sorId == null) throw ApiException.rule("SOR_REQUIRED", "Link an approved Scheme of Recruitment to the vacancy before publishing");
        Sor s = approvedSor(sorId, v);
        if (r.openingDate() == null || r.closingDate() == null) throw ApiException.badRequest("Opening and closing dates are required");
        if (r.closingDate().isBefore(r.openingDate())) throw ApiException.badRequest("Closing date cannot be before the opening date");
        if (r.closingDate().isBefore(LocalDate.now())) throw ApiException.badRequest("Closing date cannot be in the past");
        List<String> allowed = csv(settings.get("publish.channels", "WEBSITE,APPLICANT_PORTAL"));
        if (r.channels() == null || r.channels().isEmpty()) throw ApiException.badRequest("Choose at least one channel");
        LinkedHashSet<String> chosen = new LinkedHashSet<>();
        for (String ch : r.channels()) {
            String code = ch == null ? "" : ch.trim().toUpperCase();
            if (!allowed.contains(code)) throw ApiException.badRequest("Channel " + ch + " is not offered for publishing");
            chosen.add(code);
        }
        return new Checked(v, s, r.openingDate(), r.closingDate(), List.copyOf(chosen));
    }

    private Sor approvedSor(Long sorId, Vacancy v) {
        Sor s = sorService.sor(sorId);
        if (s.getStatus() != SorStatus.APPROVED || !s.isLocked())
            throw ApiException.rule("SOR_NOT_APPROVED", "SOR " + s.getSorNo() + " v" + s.getVersionNo() + " is " + s.getStatus().name().toLowerCase()
                    + "; only the approved, locked version can be published");
        if (!s.getDesignationId().equals(v.getDesignationId()))
            throw ApiException.rule("SOR_MISMATCH", "SOR " + s.getSorNo() + " is for a different designation than vacancy " + v.getReferenceNo());
        return s;
    }

    /** Builds every channel's post from the SOR and the vacancy (REQ 8.4: no manual retyping). */
    private List<PostPreview> build(Checked c) {
        Map<String, String> values = placeholders(c.vacancy(), c.sor(), c.opening(), c.closing());
        List<PostPreview> out = new ArrayList<>();
        for (String code : c.channels()) {
            ChannelInfo ch = channel(code);
            String template = settings.get("publish.template." + code, settings.get("publish.template.WEBSITE", "{{title}}\n{{link}}"));
            String content = fill(template, values).strip();
            boolean shortened = false;
            if (ch.maxLength() != null && content.codePointCount(0, content.length()) > ch.maxLength()) {
                content = shorten(content, values.get("link"), ch.maxLength());
                shortened = true;
            }
            String title = clip("Vacancy: " + values.get("title") + " (" + c.vacancy().getReferenceNo() + ")", 300);
            out.add(new PostPreview(code, ch.name(), ch.mode(), title, content, content.codePointCount(0, content.length()), ch.maxLength(), shortened));
        }
        return out;
    }

    private Map<String, String> placeholders(Vacancy v, Sor s, LocalDate opening, LocalDate closing) {
        Map<String, String> sor = sorService.values(s, "en");
        RecruitmentService.VacancyView vv = recruitment.view(v);
        Map<String, String> m = new HashMap<>();
        m.put("orgName", sor.get("orgName"));
        m.put("title", sor.get("title"));
        m.put("posts", String.valueOf(recruitment.remainingPosts(v)));
        m.put("unit", nz(vv.orgUnitName()));
        m.put("grade", sor.get("grade"));
        m.put("salaryCode", sor.get("salaryCode"));
        m.put("qualifications", sor.get("qualifications"));
        String firstLine = sor.get("qualifications").lines().map(String::strip).filter(x -> !x.isEmpty()).findFirst().orElse("—");
        m.put("qualificationsShort", clip(firstLine, 160));
        m.put("experience", sor.get("experience"));
        m.put("ageLimits", s.getAgeMin() == null || s.getAgeMax() == null ? "—"
                : s.getAgeMin() + "–" + s.getAgeMax() + " years" + (blank(s.getAgeReference()) ? "" : " as at " + s.getAgeReference()));
        m.put("selectionMethod", sor.get("selectionMethod"));
        m.put("openingDate", D.format(opening));
        m.put("closingDate", D.format(closing));
        m.put("vacancyRef", v.getReferenceNo());
        m.put("sorNo", s.getSorNo());
        m.put("sorVersion", String.valueOf(s.getVersionNo()));
        String base = settings.get("publish.public-base-url", "https://www.ciaboc.gov.lk");
        m.put("link", (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/vacancies/"
                + URLEncoder.encode(v.getReferenceNo(), StandardCharsets.UTF_8));
        return m;
    }

    // ===================================================================== 8.4 / 8.5 / 8.6 publish

    public PublicationView publish(PublishRequest r) {
        record Created(Long publicationId, List<Long> postIds) {
        }
        Created created = tx.execute(st -> {
            Checked c = check(r);
            List<PostPreview> built = build(c);
            if (blank(r.previewHash()) || !r.previewHash().equals(hash(c, built)))
                throw ApiException.rule("PREVIEW_CHANGED", "The content is not the one previewed (the SOR, vacancy or templates changed). Preview again and confirm.");
            // Concurrent publishers of the same vacancy: the second commit fails on the vacancy version.
            em.lock(c.vacancy(), LockModeType.OPTIMISTIC_FORCE_INCREMENT);
            Publication p = new Publication();
            p.setVacancyId(c.vacancy().getId());
            p.setSorId(c.sor().getId());
            p.setOpeningDate(c.opening());
            p.setClosingDate(c.closing());
            p.setStatus(PublicationStatus.FAILED); // until a channel accepts it
            p.setConfirmedAt(Instant.now());
            p.setConfirmedBy(CurrentUser.username());
            publications.save(p);
            List<Long> ids = new ArrayList<>();
            for (PostPreview b : built) {
                PublicationPost post = new PublicationPost();
                post.setPublicationId(p.getId());
                post.setChannel(b.channel());
                post.setTitle(b.title());
                post.setContent(b.content());
                post.setStatus(PostStatus.PENDING);
                posts.save(post);
                ids.add(post.getId());
            }
            Vacancy v = c.vacancy();
            String before = v.getSorId() + " | " + v.getOpeningDate() + "→" + v.getClosingDate();
            v.setSorId(c.sor().getId());
            v.setOpeningDate(c.opening());
            v.setClosingDate(c.closing());
            audit.log(AuditAction.PROCESS, ENTITY, p.getId(), "Publication of " + v.getReferenceNo() + " with SOR " + c.sor().getSorNo() + " v"
                    + c.sor().getVersionNo() + " confirmed for " + String.join(", ", c.channels()), before,
                    v.getSorId() + " | " + v.getOpeningDate() + "→" + v.getClosingDate());
            return new Created(p.getId(), ids);
        });
        for (Long postId : Objects.requireNonNull(created).postIds()) attempt(postId, EventAction.PUBLISH);
        return tx.execute(st -> settle(created.publicationId()));
    }

    /** Re-sends only the channels that failed (REQ 8.6). Channels already posted are left untouched. */
    public PublicationView retry(Long id) {
        List<Long> ids = tx.execute(st -> {
            Publication p = publication(id);
            if (p.getStatus() == PublicationStatus.WITHDRAWN) throw ApiException.rule("WITHDRAWN", "The publication was withdrawn");
            if (p.getClosingDate().isBefore(LocalDate.now()))
                throw ApiException.rule("CLOSING_DATE_PASSED", "The closing date has passed; update the dates first");
            List<Long> failed = posts.findByPublicationIdOrderByIdAsc(id).stream().filter(x -> RETRYABLE.contains(x.getStatus()))
                    .map(PublicationPost::getId).toList();
            if (failed.isEmpty()) throw ApiException.rule("NOTHING_TO_RETRY", "Every channel of this publication has already been posted");
            return failed;
        });
        for (Long postId : Objects.requireNonNull(ids)) attempt(postId, EventAction.RETRY);
        return tx.execute(st -> settle(id));
    }

    private record Attempt(Long postId, Long publicationId, String channel, Mode mode, ChannelConnector.Target target,
                           ChannelConnector.Message message) {
    }

    private record Outcome(EventOutcome outcome, PostStatus status, String externalId, String url, String detail) {
    }

    /** One channel: prepare (own transaction) → call the channel (no transaction) → record the result (own transaction). */
    private void attempt(Long postId, EventAction action) {
        Attempt a = tx.execute(st -> {
            PublicationPost post = posts.findById(postId).orElseThrow();
            Publication p = publication(post.getPublicationId());
            post.setAttempts(post.getAttempts() + 1);
            post.setLastAttemptAt(Instant.now());
            return new Attempt(post.getId(), p.getId(), post.getChannel(), mode(post.getChannel(), integrations.findByCode(post.getChannel()).orElse(null)),
                    target(post.getChannel()), message(p, post));
        });
        Objects.requireNonNull(a);
        Outcome o = switch (a.mode()) {
            case SIMULATED -> new Outcome(EventOutcome.SIMULATED, PostStatus.SIMULATED, "SIM-" + a.postId(), a.message().link(),
                    "Connector switched off: recorded, not sent");
            case NOT_CONFIGURED -> new Outcome(EventOutcome.FAILED, PostStatus.FAILED, null, null,
                    "Channel endpoint or access token is not configured");
            case LIVE -> {
                try {
                    ChannelConnector.Result res = connector.post(a.target(), a.message());
                    yield new Outcome(EventOutcome.SUCCESS, PostStatus.POSTED, res.externalId(), res.postUrl(), "Posted");
                } catch (RuntimeException e) {
                    yield new Outcome(EventOutcome.FAILED, PostStatus.FAILED, null, null, clip(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), 1000));
                }
            }
        };
        tx.executeWithoutResult(st -> {
            PublicationPost post = posts.findById(a.postId()).orElseThrow();
            post.setStatus(o.status());
            if (o.status() == PostStatus.FAILED) {
                post.setLastError(o.detail());
            } else {
                post.setExternalId(clip(o.externalId(), 200));
                post.setPostUrl(clip(o.url(), 500));
                post.setPostedAt(Instant.now());
                post.setLastError(null);
            }
            event(a.publicationId(), post, action, o.outcome(), o.detail(), o.url());
            audit.log(o.status() == PostStatus.FAILED ? AuditAction.PROCESS : AuditAction.CREATE, "PublicationPost", post.getId(),
                    action + " " + a.channel() + " for publication #" + a.publicationId() + ": " + o.outcome() + (o.detail() == null ? "" : " — " + o.detail()));
        });
    }

    /** Publication status from its posts; the vacancy is ADVERTISED once at least one channel carries the post. */
    private PublicationView settle(Long id) {
        Publication p = publication(id);
        List<PublicationPost> list = posts.findByPublicationIdOrderByIdAsc(id);
        long live = list.stream().filter(PublicationPost::isLive).count();
        PublicationStatus before = p.getStatus();
        if (p.getStatus() != PublicationStatus.WITHDRAWN)
            p.setStatus(live == list.size() ? PublicationStatus.PUBLISHED : live > 0 ? PublicationStatus.PARTIAL : PublicationStatus.FAILED);
        Vacancy v = recruitment.vacancy(p.getVacancyId());
        if (live > 0 && p.getStatus() != PublicationStatus.WITHDRAWN
                && (v.getStatus() == VacancyStatus.OPEN || v.getStatus() == VacancyStatus.CLOSED)) {
            VacancyStatus from = v.getStatus();
            v.setStatus(VacancyStatus.ADVERTISED);
            v.setStatusReason("Advertised through publication #" + id);
            audit.log(AuditAction.UPDATE, "Vacancy", v.getId(), "Vacancy " + v.getReferenceNo() + " " + from + " → ADVERTISED (publication #" + id + ")",
                    from.name(), "ADVERTISED");
        }
        if (before != p.getStatus())
            audit.log(AuditAction.UPDATE, ENTITY, id, "Publication #" + id + " is " + p.getStatus(), before.name(), p.getStatus().name());
        return view(p, true);
    }

    // ===================================================================== 8.7 update / withdraw

    public record UpdateRequest(LocalDate closingDate, Long sorId, String reason) {
    }

    /**
     * Rebuilds the posts with a new closing date and/or a newer approved SOR version and pushes the new text to every
     * live channel that allows editing. Channels that do not allow editing get a manual follow-up entry.
     */
    public PublicationView update(Long id, UpdateRequest r) {
        record Job(Long postId, String channel, boolean live, boolean canUpdate, Mode mode, String externalId,
                   ChannelConnector.Target target, ChannelConnector.Message message) {
        }
        List<Job> jobs = tx.execute(st -> {
            Publication p = publication(id);
            if (p.getStatus() == PublicationStatus.WITHDRAWN) throw ApiException.rule("WITHDRAWN", "A withdrawn publication cannot be updated");
            if (blank(r.reason())) throw ApiException.badRequest("Give the reason for the update");
            Vacancy v = recruitment.vacancy(p.getVacancyId());
            LocalDate closing = r.closingDate() == null ? p.getClosingDate() : r.closingDate();
            if (closing.isBefore(p.getOpeningDate())) throw ApiException.badRequest("Closing date cannot be before the opening date");
            if (closing.isBefore(LocalDate.now())) throw ApiException.badRequest("Closing date cannot be in the past");
            Sor s = r.sorId() == null ? sorService.sor(p.getSorId()) : approvedSor(r.sorId(), v);
            if (closing.equals(p.getClosingDate()) && s.getId().equals(p.getSorId()))
                throw ApiException.badRequest("Nothing to update: choose a new closing date or a newer approved SOR version");
            String before = p.getSorId() + " | closes " + p.getClosingDate();
            p.setClosingDate(closing);
            p.setSorId(s.getId());
            p.setUpdatedReason(clip(r.reason().trim(), 1000));
            v.setClosingDate(closing);
            v.setSorId(s.getId());
            if (v.getStatus() == VacancyStatus.CLOSED && p.getStatus() != PublicationStatus.FAILED) {
                v.setStatus(VacancyStatus.ADVERTISED);
                audit.log(AuditAction.UPDATE, "Vacancy", v.getId(), "Vacancy " + v.getReferenceNo() + " re-opened by publication update", "CLOSED", "ADVERTISED");
            }
            audit.log(AuditAction.UPDATE, ENTITY, id, "Publication #" + id + " updated: " + p.getUpdatedReason(), before, s.getId() + " | closes " + closing);
            List<String> canUpdate = csv(settings.get("publish.can-update", ""));
            Checked c = new Checked(v, s, p.getOpeningDate(), closing,
                    posts.findByPublicationIdOrderByIdAsc(id).stream().map(PublicationPost::getChannel).toList());
            Map<String, PostPreview> built = build(c).stream().collect(Collectors.toMap(PostPreview::channel, b -> b));
            List<Job> out = new ArrayList<>();
            for (PublicationPost post : posts.findByPublicationIdOrderByIdAsc(id)) {
                PostPreview b = built.get(post.getChannel());
                if (post.isLive()) {
                    boolean can = canUpdate.contains(post.getChannel());
                    PublicationPost copy = new PublicationPost();
                    copy.setTitle(b.title());
                    copy.setContent(b.content());
                    out.add(new Job(post.getId(), post.getChannel(), true, can, post.getStatus() == PostStatus.SIMULATED ? Mode.SIMULATED
                            : mode(post.getChannel(), integrations.findByCode(post.getChannel()).orElse(null)), post.getExternalId(),
                            target(post.getChannel()), message(p, copy)));
                } else if (RETRYABLE.contains(post.getStatus())) {
                    // Not on the channel yet: the next retry sends the new text.
                    post.setTitle(b.title());
                    post.setContent(b.content());
                    event(id, post, EventAction.UPDATE, EventOutcome.SKIPPED, "Not posted yet; the new text will be sent on retry", null);
                }
            }
            return out;
        });
        for (Job j : Objects.requireNonNull(jobs)) {
            EventOutcome outcome;
            String detail;
            boolean apply;
            if (!j.canUpdate()) {
                outcome = EventOutcome.MANUAL;
                detail = "The platform does not allow the system to edit posts; update or re-post it by hand";
                apply = false;
            } else if (j.mode() == Mode.SIMULATED) {
                outcome = EventOutcome.SIMULATED;
                detail = "Connector switched off: new text recorded, not sent";
                apply = true;
            } else if (j.mode() == Mode.NOT_CONFIGURED) {
                outcome = EventOutcome.FAILED;
                detail = "Channel endpoint or access token is not configured";
                apply = false;
            } else {
                try {
                    connector.update(j.target(), j.externalId(), j.message());
                    outcome = EventOutcome.SUCCESS;
                    detail = "Post updated";
                    apply = true;
                } catch (RuntimeException e) {
                    outcome = EventOutcome.FAILED;
                    detail = clip(String.valueOf(e.getMessage()), 1000);
                    apply = false;
                }
            }
            EventOutcome fo = outcome;
            String fd = detail;
            boolean fa = apply;
            tx.executeWithoutResult(st -> {
                PublicationPost post = posts.findById(j.postId()).orElseThrow();
                if (fa) {
                    post.setTitle(j.message().title());
                    post.setContent(j.message().content());
                    post.setUpdatedAtChannel(Instant.now());
                    post.setLastError(null);
                } else if (fo == EventOutcome.FAILED) {
                    post.setLastError("Update failed: " + fd);
                }
                event(id, post, EventAction.UPDATE, fo, fd, post.getPostUrl());
                audit.log(AuditAction.UPDATE, "PublicationPost", post.getId(), "UPDATE " + j.channel() + " for publication #" + id + ": " + fo + " — " + fd);
            });
        }
        return tx.execute(st -> view(publication(id), true));
    }

    public record WithdrawRequest(String reason) {
    }

    /**
     * Removes the posts where the platform allows it; elsewhere records that the Publisher must remove them by hand.
     * The vacancy goes back to OPEN (no applications) or CLOSED (applications received) once nothing is live.
     */
    public PublicationView withdraw(Long id, WithdrawRequest r) {
        record Job(Long postId, String channel, Mode mode, String externalId, ChannelConnector.Target target) {
        }
        List<Job> jobs = tx.execute(st -> {
            Publication p = publication(id);
            if (p.getStatus() == PublicationStatus.WITHDRAWN) throw ApiException.rule("WITHDRAWN", "The publication is already withdrawn");
            if (r == null || blank(r.reason())) throw ApiException.badRequest("Give the reason for withdrawing the publication");
            p.setWithdrawReason(clip(r.reason().trim(), 1000));
            List<String> canWithdraw = csv(settings.get("publish.can-withdraw", ""));
            List<Job> out = new ArrayList<>();
            for (PublicationPost post : posts.findByPublicationIdOrderByIdAsc(id)) {
                if (post.getStatus() == PostStatus.WITHDRAWN || post.getStatus() == PostStatus.WITHDRAW_MANUAL) continue;
                if (!post.isLive()) {
                    post.setStatus(PostStatus.WITHDRAWN);
                    event(id, post, EventAction.WITHDRAW, EventOutcome.SKIPPED, "Never posted; nothing to remove", null);
                } else if (!canWithdraw.contains(post.getChannel())) {
                    post.setStatus(PostStatus.WITHDRAW_MANUAL);
                    event(id, post, EventAction.WITHDRAW, EventOutcome.MANUAL, "The platform does not allow the system to remove posts; remove it by hand",
                            post.getPostUrl());
                } else {
                    out.add(new Job(post.getId(), post.getChannel(), post.getStatus() == PostStatus.SIMULATED ? Mode.SIMULATED
                            : mode(post.getChannel(), integrations.findByCode(post.getChannel()).orElse(null)), post.getExternalId(), target(post.getChannel())));
                }
            }
            return out;
        });
        for (Job j : Objects.requireNonNull(jobs)) {
            EventOutcome outcome;
            String detail;
            if (j.mode() == Mode.SIMULATED) {
                outcome = EventOutcome.SIMULATED;
                detail = "Connector switched off: recorded as withdrawn";
            } else if (j.mode() == Mode.NOT_CONFIGURED) {
                outcome = EventOutcome.FAILED;
                detail = "Channel endpoint or access token is not configured";
            } else {
                try {
                    connector.remove(j.target(), j.externalId());
                    outcome = EventOutcome.SUCCESS;
                    detail = "Post removed";
                } catch (RuntimeException e) {
                    outcome = EventOutcome.FAILED;
                    detail = clip(String.valueOf(e.getMessage()), 1000);
                }
            }
            EventOutcome fo = outcome;
            String fd = detail;
            tx.executeWithoutResult(st -> {
                PublicationPost post = posts.findById(j.postId()).orElseThrow();
                if (fo == EventOutcome.FAILED) post.setLastError("Withdrawal failed: " + fd);
                else post.setStatus(PostStatus.WITHDRAWN);
                event(id, post, EventAction.WITHDRAW, fo, fd, post.getPostUrl());
                audit.log(AuditAction.CANCEL, "PublicationPost", post.getId(), "WITHDRAW " + j.channel() + " for publication #" + id + ": " + fo + " — " + fd);
            });
        }
        return tx.execute(st -> {
            Publication p = publication(id);
            List<PublicationPost> list = posts.findByPublicationIdOrderByIdAsc(id);
            boolean stillLive = list.stream().anyMatch(PublicationPost::isLive);
            if (!stillLive) {
                PublicationStatus before = p.getStatus();
                p.setStatus(PublicationStatus.WITHDRAWN);
                p.setWithdrawnAt(Instant.now());
                p.setWithdrawnBy(CurrentUser.username());
                audit.log(AuditAction.CANCEL, ENTITY, id, "Publication #" + id + " withdrawn: " + p.getWithdrawReason(), before.name(), "WITHDRAWN");
                Vacancy v = recruitment.vacancy(p.getVacancyId());
                boolean otherActive = publications.findByVacancyIdOrderByIdDesc(v.getId()).stream()
                        .anyMatch(o -> !o.getId().equals(id) && o.getStatus() != PublicationStatus.WITHDRAWN);
                if (v.getStatus() == VacancyStatus.ADVERTISED && !otherActive) {
                    VacancyStatus to = recruitment.view(v).applicants() > 0 ? VacancyStatus.CLOSED : VacancyStatus.OPEN;
                    v.setStatus(to);
                    v.setStatusReason("Publication #" + id + " withdrawn: " + p.getWithdrawReason());
                    audit.log(AuditAction.UPDATE, "Vacancy", v.getId(), "Vacancy " + v.getReferenceNo() + " ADVERTISED → " + to + " (publication withdrawn)",
                            "ADVERTISED", to.name());
                }
            }
            return view(p, true);
        });
    }

    // ===================================================================== views

    public record PostView(Long id, String channel, String channelName, String title, String content, String status,
                           String externalId, String postUrl, int attempts, String lastError, Instant postedAt,
                           Instant lastAttemptAt, Instant updatedAtChannel, boolean canUpdate, boolean canWithdraw) {
    }

    public record EventView(Long id, String channel, String action, String outcome, String detail, String postUrl, String actor,
                            Instant occurredAt) {
    }

    public record PublicationView(Long id, Long vacancyId, String vacancyRef, String vacancyTitle, String vacancyStatus,
                                  Long sorId, String sorRef, LocalDate openingDate, LocalDate closingDate, String status,
                                  Instant confirmedAt, String confirmedBy, Instant withdrawnAt, String withdrawnBy,
                                  String withdrawReason, String updatedReason, List<PostView> posts, List<EventView> events) {
    }

    @Transactional(readOnly = true)
    public List<PublicationView> list(Long vacancyId, Long sorId) {
        List<Publication> rows = vacancyId != null ? publications.findByVacancyIdOrderByIdDesc(vacancyId)
                : sorId != null ? publications.findBySorIdOrderByIdDesc(sorId) : publications.findAllByOrderByIdDesc();
        return rows.stream().map(p -> view(p, false)).toList();
    }

    @Transactional(readOnly = true)
    public PublicationView get(Long id) {
        return view(publication(id), true);
    }

    private PublicationView view(Publication p, boolean withEvents) {
        Vacancy v = recruitment.vacancy(p.getVacancyId());
        Sor s = sorService.sor(p.getSorId());
        List<String> canUpdate = csv(settings.get("publish.can-update", ""));
        List<String> canWithdraw = csv(settings.get("publish.can-withdraw", ""));
        Map<String, String> names = integrations.findAll().stream().collect(Collectors.toMap(IntegrationConfig::getCode, IntegrationConfig::getName, (a, b) -> a));
        List<PostView> pv = posts.findByPublicationIdOrderByIdAsc(p.getId()).stream()
                .map(x -> new PostView(x.getId(), x.getChannel(), names.getOrDefault(x.getChannel(), x.getChannel()), x.getTitle(), x.getContent(),
                        x.getStatus().name(), x.getExternalId(), x.getPostUrl(), x.getAttempts(), x.getLastError(), x.getPostedAt(),
                        x.getLastAttemptAt(), x.getUpdatedAtChannel(), canUpdate.contains(x.getChannel()), canWithdraw.contains(x.getChannel())))
                .toList();
        List<EventView> ev = !withEvents ? List.of() : events.findByPublicationIdOrderByOccurredAtDescIdDesc(p.getId()).stream()
                .map(e -> new EventView(e.getId(), e.getChannel(), e.getAction().name(), e.getOutcome().name(), e.getDetail(), e.getPostUrl(),
                        e.getActor(), e.getOccurredAt()))
                .toList();
        return new PublicationView(p.getId(), v.getId(), v.getReferenceNo(), v.getTitle(), v.getStatus().name(), s.getId(),
                s.getSorNo() + " v" + s.getVersionNo(), p.getOpeningDate(), p.getClosingDate(), p.getStatus().name(), p.getConfirmedAt(),
                p.getConfirmedBy(), p.getWithdrawnAt(), p.getWithdrawnBy(), p.getWithdrawReason(), p.getUpdatedReason(), pv, ev);
    }

    // ===================================================================== public vacancy feed (applicant portal)

    public record PublicVacancy(String reference, String title, String unit, int posts, LocalDate openingDate, LocalDate closingDate,
                                String content, String link) {
    }

    /** Currently advertised vacancies with their published text, for the website / applicant portal to read. */
    @Transactional(readOnly = true)
    public List<PublicVacancy> publicVacancies() {
        LocalDate today = LocalDate.now();
        List<Publication> active = publications.findByStatusIn(EnumSet.of(PublicationStatus.PUBLISHED, PublicationStatus.PARTIAL));
        Map<Long, List<PublicationPost>> byPub = active.isEmpty() ? Map.of() : posts.findByPublicationIdIn(active.stream().map(Publication::getId).toList())
                .stream().collect(Collectors.groupingBy(PublicationPost::getPublicationId));
        List<PublicVacancy> out = new ArrayList<>();
        for (Publication p : active) {
            if (p.getClosingDate().isBefore(today) || p.getOpeningDate().isAfter(today)) continue;
            Vacancy v = recruitment.vacancy(p.getVacancyId());
            if (v.getStatus() != VacancyStatus.ADVERTISED) continue;
            List<PublicationPost> list = byPub.getOrDefault(p.getId(), List.of());
            Optional<PublicationPost> post = list.stream().filter(x -> x.isLive() && "APPLICANT_PORTAL".equals(x.getChannel())).findFirst()
                    .or(() -> list.stream().filter(x -> x.isLive() && "WEBSITE".equals(x.getChannel())).findFirst());
            if (post.isEmpty()) continue;
            RecruitmentService.VacancyView vv = recruitment.view(v);
            out.add(new PublicVacancy(v.getReferenceNo(), v.getTitle(), vv.orgUnitName(), (int) recruitment.remainingPosts(v), p.getOpeningDate(),
                    p.getClosingDate(), post.get().getContent(), post.get().getPostUrl()));
        }
        out.sort(Comparator.comparing(PublicVacancy::closingDate));
        return out;
    }

    // ===================================================================== helpers

    private ChannelConnector.Target target(String code) {
        String endpoint = integrations.findByCode(code).map(IntegrationConfig::getEndpointUrl).orElse(null);
        return new ChannelConnector.Target(code, endpoint == null ? null : endpoint.trim(), token(code),
                Duration.ofSeconds(Math.max(3, settings.getInt("publish.timeout-seconds", 20))));
    }

    private ChannelConnector.Message message(Publication p, PublicationPost post) {
        Vacancy v = recruitment.vacancy(p.getVacancyId());
        String base = settings.get("publish.public-base-url", "https://www.ciaboc.gov.lk");
        String link = (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/vacancies/"
                + URLEncoder.encode(v.getReferenceNo(), StandardCharsets.UTF_8);
        return new ChannelConnector.Message(v.getReferenceNo(), post.getTitle(), post.getContent(), p.getOpeningDate(), p.getClosingDate(), link);
    }

    private void event(Long publicationId, PublicationPost post, EventAction action, EventOutcome outcome, String detail, String url) {
        PublicationEvent e = new PublicationEvent();
        e.setPublicationId(publicationId);
        e.setPostId(post == null ? null : post.getId());
        e.setChannel(post == null ? null : post.getChannel());
        e.setAction(action);
        e.setOutcome(outcome);
        e.setDetail(clip(detail, 1000));
        e.setPostUrl(clip(url, 500));
        e.setActor(CurrentUser.username());
        e.setOccurredAt(Instant.now());
        events.save(e);
    }

    private Publication publication(Long id) {
        return publications.findById(id).orElseThrow(() -> ApiException.notFound("Publication", id));
    }

    private static String hash(Checked c, List<PostPreview> built) {
        StringBuilder sb = new StringBuilder().append(c.vacancy().getId()).append('|').append(c.sor().getId()).append('|')
                .append(c.opening()).append('|').append(c.closing());
        for (PostPreview p : built) sb.append('|').append(p.channel()).append('|').append(p.title()).append('|').append(p.content());
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Cuts the text to the channel limit, keeping the link at the end. */
    static String shorten(String content, String link, int max) {
        String body = link != null && content.endsWith(link) ? content.substring(0, content.length() - link.length()).strip() : content;
        String tail = link != null && content.endsWith(link) ? "… " + link : "…";
        int room = max - tail.codePointCount(0, tail.length());
        if (room <= 0) return clipCodePoints(content, max);
        return clipCodePoints(body, room).strip() + tail;
    }

    private static String clipCodePoints(String s, int max) {
        if (s.codePointCount(0, s.length()) <= max) return s;
        return s.substring(0, s.offsetByCodePoints(0, max));
    }

    private static String fill(String template, Map<String, String> values) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{\\{\\s*(\\w+)\\s*}}").matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(values.getOrDefault(m.group(1), "")));
        m.appendTail(sb);
        return sb.toString();
    }

    private static List<String> csv(String s) {
        if (blank(s)) return List.of();
        return Arrays.stream(s.split(",")).map(String::trim).filter(x -> !x.isEmpty()).map(String::toUpperCase).toList();
    }

    private static String clip(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static String nz(String s) {
        return s == null ? "—" : s;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
