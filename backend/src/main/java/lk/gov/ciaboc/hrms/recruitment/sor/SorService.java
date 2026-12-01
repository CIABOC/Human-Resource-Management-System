package lk.gov.ciaboc.hrms.recruitment.sor;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.FontFactory;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.pdf.BaseFont;
import com.lowagie.text.pdf.PdfWriter;
import lk.gov.ciaboc.hrms.audit.AuditAction;
import lk.gov.ciaboc.hrms.audit.AuditService;
import lk.gov.ciaboc.hrms.common.ApiException;
import lk.gov.ciaboc.hrms.establishment.Designation;
import lk.gov.ciaboc.hrms.establishment.DesignationRepository;
import lk.gov.ciaboc.hrms.masterdata.SettingsService;
import lk.gov.ciaboc.hrms.recruitment.sor.SorEntities.SelectionMethod;
import lk.gov.ciaboc.hrms.recruitment.sor.SorEntities.Sor;
import lk.gov.ciaboc.hrms.recruitment.sor.SorEntities.SorStatus;
import lk.gov.ciaboc.hrms.recruitment.sor.SorEntities.SorTemplate;
import lk.gov.ciaboc.hrms.reports.ReportExporter;
import lk.gov.ciaboc.hrms.security.CurrentUser;
import lk.gov.ciaboc.hrms.workflow.WorkflowHandler;
import lk.gov.ciaboc.hrms.workflow.WorkflowInstance;
import lk.gov.ciaboc.hrms.workflow.WorkflowService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Scheme of Recruitment preparation (spec v2.1 REQ 8.1-8.3).
 * <ul>
 *   <li>8.1 a guided form captures the structured SOR fields; grade and salary code default from the designation;</li>
 *   <li>8.2 the entered data is laid out in the official template of each language (en / si / ta) for preview and PDF;</li>
 *   <li>8.3 drafts are versioned and approved through the SOR_APPROVAL workflow; an approved version is locked and is
 *   changed only by a new version with a reason. Approving a new version supersedes the previous approved one.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class SorService implements WorkflowHandler {
    public static final String PROCESS = "SOR_APPROVAL";
    public static final String ENTITY = "SchemeOfRecruitment";
    public static final List<String> LANGUAGES = List.of("en", "si", "ta");
    /** Free-text fields that may carry a Sinhala / Tamil translation. */
    public static final List<String> TRANSLATABLE = List.of("title", "serviceReference", "educationalQualifications", "experience",
            "ageReference", "competencies", "selectionDetails", "otherConditions");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*(\\w+)\\s*}}");
    private static final Pattern SOR_NO = Pattern.compile("^[A-Za-z0-9/_-]{1,40}$");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy").withZone(ZoneId.of("Asia/Colombo"));
    private static final Set<SorStatus> EDITABLE = EnumSet.of(SorStatus.DRAFT, SorStatus.RETURNED);
    private static final Color NAVY = new Color(0x14, 0x21, 0x3D);

    private final SorRepository sors;
    private final SorTemplateRepository templates;
    private final SelectionMethodRepository methods;
    private final DesignationRepository designations;
    private final WorkflowService workflow;
    private final SettingsService settings;
    private final ReportExporter exporter;
    private final AuditService audit;
    private final ObjectMapper json;

    // ===================================================================== views

    public record SorRequest(Long designationId, String sorNo, String title, String grade, String salaryCode,
                             String serviceReference, String educationalQualifications, String experience, Integer ageMin,
                             Integer ageMax, String ageReference, String competencies, String selectionMethod,
                             String selectionDetails, String otherConditions, Map<String, Map<String, String>> translations) {
    }

    public record SorView(Long id, Long seriesId, String sorNo, int versionNo, Long designationId, String designationName,
                          String grade, String salaryCode, String title, String serviceReference,
                          String educationalQualifications, String experience, Integer ageMin, Integer ageMax,
                          String ageReference, String competencies, String selectionMethod, String selectionMethodName,
                          String selectionDetails, String otherConditions, Map<String, Map<String, String>> translations,
                          String status, boolean locked, boolean latest, String changeReason, Long workflowInstanceId,
                          Instant submittedAt, Instant approvedAt, String approvedBy, Instant createdAt, String createdBy,
                          Instant updatedAt, String updatedBy) {
    }

    public record VersionRequest(String reason) {
    }

    @Transactional(readOnly = true)
    public List<SorView> list(String status, Long designationId, boolean latestOnly) {
        List<Sor> all = sors.findAllByOrderBySorNoAscVersionNoDesc();
        Map<Long, Integer> latest = latestVersions(all);
        SorStatus st = parseStatus(status);
        Ctx c = ctx();
        return all.stream()
                .filter(s -> st == null || s.getStatus() == st)
                .filter(s -> designationId == null || designationId.equals(s.getDesignationId()))
                .filter(s -> !latestOnly || latest.get(s.getSeriesId()) == s.getVersionNo())
                .map(s -> view(s, c, latest.get(s.getSeriesId()) == s.getVersionNo()))
                .toList();
    }

    @Transactional(readOnly = true)
    public SorView get(Long id) {
        return view(sor(id));
    }

    @Transactional(readOnly = true)
    public List<SorView> versions(Long id) {
        Sor s = sor(id);
        List<Sor> series = sors.findBySeriesIdOrderByVersionNoDesc(s.getSeriesId());
        Ctx c = ctx();
        int top = series.isEmpty() ? s.getVersionNo() : series.get(0).getVersionNo();
        return series.stream().map(x -> view(x, c, x.getVersionNo() == top)).toList();
    }

    // ===================================================================== 8.1 guided form

    @Transactional
    public SorView create(SorRequest r) {
        Sor s = new Sor();
        String no = blank(r.sorNo()) ? nextSorNo() : r.sorNo().trim();
        if (!SOR_NO.matcher(no).matches()) throw ApiException.badRequest("SOR number may contain letters, digits, '/', '-' and '_' only");
        if (sors.existsBySorNo(no)) throw ApiException.conflict("SOR number " + no + " already exists");
        s.setSorNo(no);
        s.setVersionNo(1);
        s.setStatus(SorStatus.DRAFT);
        apply(s, r);
        sors.save(s);
        s.setSeriesId(s.getId());
        audit.log(AuditAction.CREATE, ENTITY, s.getId(), "SOR " + no + " v1 drafted: " + s.getTitle());
        return view(s);
    }

    @Transactional
    public SorView update(Long id, SorRequest r) {
        Sor s = sor(id);
        requireEditable(s);
        String before = describe(s);
        apply(s, r);
        audit.log(AuditAction.UPDATE, ENTITY, id, "SOR " + s.getSorNo() + " v" + s.getVersionNo() + " updated", before, describe(s));
        return view(s);
    }

    private void apply(Sor s, SorRequest r) {
        if (r.designationId() == null) throw ApiException.badRequest("Designation is required");
        Designation d = designations.findById(r.designationId()).filter(Designation::isActive)
                .orElseThrow(() -> ApiException.rule("INVALID_REFERENCE", "Designation is not active"));
        if (s.getVersionNo() > 1 && !d.getId().equals(s.getDesignationId()))
            throw ApiException.rule("SOR_DESIGNATION", "The designation of a later SOR version cannot be changed; prepare a new SOR");
        if (r.ageMin() != null && (r.ageMin() < 16 || r.ageMin() > 70)) throw ApiException.badRequest("Minimum age must be between 16 and 70");
        if (r.ageMax() != null && (r.ageMax() < 16 || r.ageMax() > 70)) throw ApiException.badRequest("Maximum age must be between 16 and 70");
        if (r.ageMin() != null && r.ageMax() != null && r.ageMax() < r.ageMin())
            throw ApiException.badRequest("Maximum age cannot be below the minimum age");
        if (!blank(r.selectionMethod())) {
            SelectionMethod m = methods.findByCode(r.selectionMethod().trim())
                    .orElseThrow(() -> ApiException.badRequest("Unknown selection method: " + r.selectionMethod()));
            if (!m.isActive() && !m.getCode().equals(s.getSelectionMethod()))
                throw ApiException.rule("INVALID_REFERENCE", "Selection method " + m.getCode() + " is not active");
        }
        s.setDesignationId(d.getId());
        // Auto-extracted from the designation unless entered (REQ 8.1, "automatically extract the relevant details").
        s.setTitle(limit(blank(r.title()) ? d.getName() : r.title().trim(), 300));
        s.setGrade(limit(blank(r.grade()) ? d.getGrade() : r.grade().trim(), 40));
        s.setSalaryCode(limit(blank(r.salaryCode()) ? d.getSalaryCode() : r.salaryCode().trim(), 40));
        s.setServiceReference(limit(trimToNull(r.serviceReference()), 500));
        s.setEducationalQualifications(trimToNull(r.educationalQualifications()));
        s.setExperience(trimToNull(r.experience()));
        s.setAgeMin(r.ageMin());
        s.setAgeMax(r.ageMax());
        s.setAgeReference(limit(trimToNull(r.ageReference()), 200));
        s.setCompetencies(trimToNull(r.competencies()));
        s.setSelectionMethod(blank(r.selectionMethod()) ? null : r.selectionMethod().trim());
        s.setSelectionDetails(trimToNull(r.selectionDetails()));
        s.setOtherConditions(trimToNull(r.otherConditions()));
        s.setTranslations(writeTranslations(r.translations()));
    }

    /** Fields that must be present before a SOR is sent for approval. */
    public List<String> missingFields(Sor s) {
        List<String> missing = new ArrayList<>();
        if (blank(s.getTitle())) missing.add("title");
        if (blank(s.getGrade())) missing.add("grade");
        if (blank(s.getSalaryCode())) missing.add("salary scale");
        if (blank(s.getEducationalQualifications())) missing.add("educational qualifications");
        if (blank(s.getExperience())) missing.add("experience");
        if (s.getAgeMin() == null || s.getAgeMax() == null) missing.add("age limits");
        if (blank(s.getAgeReference())) missing.add("date the age is reckoned");
        if (blank(s.getSelectionMethod())) missing.add("method of selection");
        return missing;
    }

    // ===================================================================== 8.3 versioning and approval

    @Transactional
    public SorView submit(Long id) {
        Sor s = sor(id);
        requireEditable(s);
        List<String> missing = missingFields(s);
        if (!missing.isEmpty()) throw ApiException.rule("SOR_INCOMPLETE", "Complete the SOR before submitting it: " + String.join(", ", missing));
        if (s.getVersionNo() > 1 && blank(s.getChangeReason()))
            throw ApiException.rule("REASON_REQUIRED", "A new SOR version needs a reason for the change");
        boolean resubmit = s.getStatus() == SorStatus.RETURNED && s.getWorkflowInstanceId() != null;
        s.setStatus(SorStatus.PENDING);
        s.setSubmittedAt(Instant.now());
        if (resubmit) {
            workflow.resubmit(s.getWorkflowInstanceId(), "SOR revised");
        } else {
            WorkflowInstance wi = workflow.start(PROCESS, ENTITY, s.getId(), "Scheme of Recruitment " + s.getSorNo() + " v"
                    + s.getVersionNo() + " — " + s.getTitle(), "/recruitment/sor/" + s.getId(), null);
            s.setWorkflowInstanceId(wi.getId());
        }
        audit.log(AuditAction.SUBMIT, ENTITY, id, "SOR " + s.getSorNo() + " v" + s.getVersionNo() + " submitted for approval");
        return view(s);
    }

    /** A change to an approved (locked) SOR is a new draft version that carries the reason (REQ 8.3). */
    @Transactional
    public SorView newVersion(Long id, String reason) {
        Sor src = sor(id);
        if (blank(reason)) throw ApiException.badRequest("Give the reason for changing the approved SOR");
        if (src.getStatus() != SorStatus.APPROVED)
            throw ApiException.rule("NOT_APPROVED", "A new version can be created only from the approved SOR; edit the draft instead");
        List<Sor> series = sors.findBySeriesIdOrderByVersionNoDesc(src.getSeriesId());
        series.stream().filter(x -> EDITABLE.contains(x.getStatus()) || x.getStatus() == SorStatus.PENDING).findFirst()
                .ifPresent(x -> {
                    throw ApiException.conflict("Version " + x.getVersionNo() + " of " + x.getSorNo() + " is already being prepared ("
                            + x.getStatus().name().toLowerCase() + ")");
                });
        Sor n = new Sor();
        n.setSeriesId(src.getSeriesId());
        n.setSorNo(src.getSorNo());
        n.setVersionNo(series.get(0).getVersionNo() + 1);
        n.setDesignationId(src.getDesignationId());
        n.setGrade(src.getGrade());
        n.setSalaryCode(src.getSalaryCode());
        n.setTitle(src.getTitle());
        n.setServiceReference(src.getServiceReference());
        n.setEducationalQualifications(src.getEducationalQualifications());
        n.setExperience(src.getExperience());
        n.setAgeMin(src.getAgeMin());
        n.setAgeMax(src.getAgeMax());
        n.setAgeReference(src.getAgeReference());
        n.setCompetencies(src.getCompetencies());
        n.setSelectionMethod(src.getSelectionMethod());
        n.setSelectionDetails(src.getSelectionDetails());
        n.setOtherConditions(src.getOtherConditions());
        n.setTranslations(src.getTranslations());
        n.setStatus(SorStatus.DRAFT);
        n.setChangeReason(limit(reason.trim(), 1000));
        sors.save(n);
        audit.log(AuditAction.CREATE, ENTITY, n.getId(), "SOR " + n.getSorNo() + " v" + n.getVersionNo() + " created from v"
                + src.getVersionNo() + ": " + n.getChangeReason());
        return view(n);
    }

    /** A draft that was never submitted can be discarded. */
    @Transactional
    public void discard(Long id) {
        Sor s = sor(id);
        if (s.getStatus() != SorStatus.DRAFT || s.getWorkflowInstanceId() != null)
            throw ApiException.rule("NOT_DISCARDABLE", "Only a draft that was never submitted can be discarded");
        if (sors.countVacanciesUsing(id) > 0) throw ApiException.rule("IN_USE", "The SOR is linked to a vacancy");
        sors.delete(s);
        audit.log(AuditAction.DELETE, ENTITY, id, "Draft SOR " + s.getSorNo() + " v" + s.getVersionNo() + " discarded");
    }

    @Override
    public String processCode() {
        return PROCESS;
    }

    @Override
    public void onApproved(WorkflowInstance wi) {
        Sor s = sor(wi.getEntityId());
        Instant now = Instant.now();
        for (Sor prev : sors.findBySeriesIdOrderByVersionNoDesc(s.getSeriesId())) {
            if (!prev.getId().equals(s.getId()) && prev.getStatus() == SorStatus.APPROVED) {
                prev.setStatus(SorStatus.SUPERSEDED);
                audit.log(AuditAction.UPDATE, ENTITY, prev.getId(), "SOR " + prev.getSorNo() + " v" + prev.getVersionNo()
                        + " superseded by v" + s.getVersionNo(), "APPROVED", "SUPERSEDED");
            }
        }
        s.setStatus(SorStatus.APPROVED);
        s.setLocked(true);
        s.setApprovedAt(now);
        s.setApprovedBy(CurrentUser.username());
        audit.log(AuditAction.APPROVE, ENTITY, s.getId(), "SOR " + s.getSorNo() + " v" + s.getVersionNo() + " approved and locked");
    }

    @Override
    public void onRejected(WorkflowInstance wi) {
        Sor s = sor(wi.getEntityId());
        s.setStatus(SorStatus.REJECTED);
    }

    @Override
    public void onReturned(WorkflowInstance wi) {
        sor(wi.getEntityId()).setStatus(SorStatus.RETURNED);
    }

    @Override
    public void onResubmitted(WorkflowInstance wi) {
        Sor s = sor(wi.getEntityId());
        if (s.getStatus() == SorStatus.PENDING) return; // already handled by submit()
        List<String> missing = missingFields(s);
        if (!missing.isEmpty()) throw ApiException.rule("SOR_INCOMPLETE", "Complete the SOR before resubmitting it: " + String.join(", ", missing));
        s.setStatus(SorStatus.PENDING);
        s.setSubmittedAt(Instant.now());
    }

    @Override
    public void onCancelled(WorkflowInstance wi) {
        Sor s = sor(wi.getEntityId());
        s.setStatus(SorStatus.DRAFT);
        s.setWorkflowInstanceId(null);
        s.setSubmittedAt(null);
    }

    @Override
    public Map<String, Object> summary(WorkflowInstance wi) {
        Sor s = sor(wi.getEntityId());
        Map<String, String> v = values(s, "en");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("SOR", s.getSorNo() + " version " + s.getVersionNo());
        if (s.getVersionNo() > 1) m.put("Reason for change", s.getChangeReason());
        m.put("Designation", v.get("designation"));
        m.put("Grade / salary code", v.get("grade") + " / " + v.get("salaryCode"));
        m.put("Service / circular reference", v.get("serviceReference"));
        m.put("Educational qualifications", v.get("qualifications"));
        m.put("Experience", v.get("experience"));
        m.put("Age limits", v.get("ageMin") + " – " + v.get("ageMax") + " years as at " + v.get("ageReference"));
        m.put("Competencies", v.get("competencies"));
        m.put("Method of selection", v.get("selectionMethod"));
        m.put("Translations", untranslated(s).isEmpty() ? "Sinhala and Tamil complete" : "Missing: " + String.join(", ", untranslated(s)));
        return m;
    }

    // ===================================================================== 8.2 official format

    public record Block(String kind, String text) {
    }

    public record RenderedSor(Long sorId, String sorNo, int versionNo, String language, String templateName, String status,
                              boolean approved, List<Block> blocks, String text, List<String> untranslated) {
    }

    @Transactional(readOnly = true)
    public RenderedSor render(Long id, String language) {
        return render(sor(id), language);
    }

    public RenderedSor render(Sor s, String language) {
        String lang = language(language);
        SorTemplate t = templates.findByLanguage(lang).filter(SorTemplate::isActive)
                .or(() -> templates.findByLanguage("en"))
                .orElseThrow(() -> ApiException.rule("NO_TEMPLATE", "No SOR template is configured"));
        String text = fill(t.getBody(), values(s, lang));
        List<Block> blocks = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            if (line.startsWith("# ")) blocks.add(new Block("heading", line.substring(2).trim()));
            else blocks.add(new Block("text", line));
        }
        List<String> missing = "en".equals(lang) ? List.of() : untranslated(s).stream()
                .filter(x -> x.startsWith(lang + ":")).map(x -> x.substring(3)).toList();
        return new RenderedSor(s.getId(), s.getSorNo(), s.getVersionNo(), lang, t.getName(), s.getStatus().name(),
                s.getStatus() == SorStatus.APPROVED || s.getStatus() == SorStatus.SUPERSEDED, blocks, text, missing);
    }

    /** Placeholder values of a SOR in one language; untranslated text falls back to English. Never blank ("—"). */
    public Map<String, String> values(Sor s, String language) {
        String lang = language(language);
        Map<String, String> tr = readTranslations(s.getTranslations()).getOrDefault(lang, Map.of());
        Designation d = designations.findById(s.getDesignationId()).orElse(null);
        SelectionMethod m = s.getSelectionMethod() == null ? null : methods.findByCode(s.getSelectionMethod()).orElse(null);
        Map<String, String> v = new LinkedHashMap<>();
        v.put("orgName", settings.get("org.name." + lang, settings.get("org.name", "Commission to Investigate Allegations of Bribery or Corruption")));
        v.put("sorNo", s.getSorNo());
        v.put("versionNo", String.valueOf(s.getVersionNo()));
        v.put("status", statusLabel(s.getStatus(), lang));
        v.put("title", pick(tr, "title", s.getTitle()));
        v.put("designation", d == null ? "—" : nz("si".equals(lang) ? or(d.getNameSi(), d.getName()) : "ta".equals(lang) ? or(d.getNameTa(), d.getName()) : d.getName()));
        v.put("grade", nz(s.getGrade()));
        v.put("salaryCode", nz(s.getSalaryCode()));
        v.put("serviceReference", pick(tr, "serviceReference", s.getServiceReference()));
        v.put("qualifications", pick(tr, "educationalQualifications", s.getEducationalQualifications()));
        v.put("experience", pick(tr, "experience", s.getExperience()));
        v.put("ageMin", s.getAgeMin() == null ? "—" : String.valueOf(s.getAgeMin()));
        v.put("ageMax", s.getAgeMax() == null ? "—" : String.valueOf(s.getAgeMax()));
        v.put("ageReference", pick(tr, "ageReference", s.getAgeReference()));
        v.put("competencies", pick(tr, "competencies", s.getCompetencies()));
        v.put("selectionMethod", m == null ? nz(s.getSelectionMethod()) : m.label(lang));
        v.put("selectionDetails", pick(tr, "selectionDetails", s.getSelectionDetails()));
        v.put("otherConditions", pick(tr, "otherConditions", s.getOtherConditions()));
        v.put("approvedOn", s.getApprovedAt() == null ? "—" : DATE.format(s.getApprovedAt()));
        return v;
    }

    /** "si:title", "ta:experience" ... for every translatable field that has English text but no translation. */
    public List<String> untranslated(Sor s) {
        Map<String, Map<String, String>> tr = readTranslations(s.getTranslations());
        Map<String, String> en = englishTexts(s);
        List<String> out = new ArrayList<>();
        for (String lang : List.of("si", "ta")) {
            Map<String, String> l = tr.getOrDefault(lang, Map.of());
            for (String f : TRANSLATABLE) if (!blank(en.get(f)) && blank(l.get(f))) out.add(lang + ":" + f);
        }
        return out;
    }

    @Transactional(readOnly = true)
    public byte[] pdf(Long id, String language) {
        Sor s = sor(id);
        RenderedSor r = render(s, language);
        BaseFont bf = exporter.font();
        if (bf == null && !"en".equals(r.language()))
            throw ApiException.rule("NO_UNICODE_FONT", "A Sinhala/Tamil PDF needs a Unicode font installed at fonts/report-font.ttf on the server. "
                    + "Use Print from the preview to save it as PDF from the browser instead.");
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Document doc = new Document(PageSize.A4, 56, 56, 56, 56);
            PdfWriter.getInstance(doc, out);
            doc.open();
            com.lowagie.text.Font head = bf != null ? new com.lowagie.text.Font(bf, 12, com.lowagie.text.Font.BOLD, NAVY)
                    : FontFactory.getFont(FontFactory.HELVETICA_BOLD, 12, NAVY);
            com.lowagie.text.Font body = bf != null ? new com.lowagie.text.Font(bf, 10.5f) : FontFactory.getFont(FontFactory.HELVETICA, 10.5f);
            com.lowagie.text.Font warn = bf != null ? new com.lowagie.text.Font(bf, 9, com.lowagie.text.Font.BOLD, Color.RED)
                    : FontFactory.getFont(FontFactory.HELVETICA_BOLD, 9, Color.RED);
            if (!r.approved()) {
                Paragraph p = new Paragraph("DRAFT — NOT APPROVED (" + r.status() + ")", warn);
                p.setAlignment(Element.ALIGN_RIGHT);
                doc.add(p);
            }
            boolean first = true;
            for (Block b : r.blocks()) {
                Paragraph p = new Paragraph(b.text().isEmpty() ? " " : b.text(), "heading".equals(b.kind()) ? head : body);
                if ("heading".equals(b.kind())) {
                    p.setSpacingBefore(first ? 0 : 8);
                    if (first) p.setAlignment(Element.ALIGN_CENTER);
                }
                first = false;
                doc.add(p);
            }
            doc.close();
            audit.log(AuditAction.EXPORT, ENTITY, id, "SOR " + s.getSorNo() + " v" + s.getVersionNo() + " PDF (" + r.language() + ")");
            return out.toByteArray();
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("SOR PDF failed", e);
        }
    }

    // ===================================================================== templates and reference data

    public record TemplateRequest(String name, String body, Boolean active) {
    }

    @Transactional(readOnly = true)
    public List<SorTemplate> templates() {
        return templates.findAllByOrderByLanguageAsc();
    }

    @Transactional
    public SorTemplate updateTemplate(Long id, TemplateRequest r) {
        SorTemplate t = templates.findById(id).orElseThrow(() -> ApiException.notFound("SOR template", id));
        if (blank(r.name())) throw ApiException.badRequest("Name is required");
        if (blank(r.body())) throw ApiException.badRequest("Template text is required");
        Matcher m = PLACEHOLDER.matcher(r.body());
        Set<String> known = values(sample(), "en").keySet();
        while (m.find()) {
            if (!known.contains(m.group(1))) throw ApiException.badRequest("Unknown placeholder {{" + m.group(1) + "}}");
        }
        String before = t.getBody();
        t.setName(limit(r.name().trim(), 200));
        t.setBody(r.body());
        if (r.active() != null) {
            if (!r.active() && "en".equals(t.getLanguage())) throw ApiException.rule("EN_REQUIRED", "The English template cannot be deactivated");
            t.setActive(r.active());
        }
        audit.log(AuditAction.CONFIG_CHANGE, "SorTemplate", id, "SOR template (" + t.getLanguage() + ") changed", before, t.getBody());
        return t;
    }

    public List<String> placeholders() {
        return List.copyOf(values(sample(), "en").keySet());
    }

    @Transactional(readOnly = true)
    public List<SelectionMethod> selectionMethods() {
        return methods.findAllByOrderBySortOrderAscCodeAsc();
    }

    // ===================================================================== helpers

    public Sor sor(Long id) {
        return sors.findById(id).orElseThrow(() -> ApiException.notFound("SOR", id));
    }

    private void requireEditable(Sor s) {
        if (s.isLocked() || !EDITABLE.contains(s.getStatus()))
            throw ApiException.rule("SOR_LOCKED", "SOR " + s.getSorNo() + " v" + s.getVersionNo() + " is " + s.getStatus().name().toLowerCase()
                    + (s.getStatus() == SorStatus.APPROVED ? " and locked; create a new version with a reason to change it" : " and cannot be edited"));
    }

    private record Ctx(Map<Long, Designation> designations, Map<String, SelectionMethod> methods) {
    }

    private Ctx ctx() {
        return new Ctx(designations.findAll().stream().collect(Collectors.toMap(Designation::getId, d -> d)),
                methods.findAll().stream().collect(Collectors.toMap(SelectionMethod::getCode, m -> m)));
    }

    public SorView view(Sor s) {
        Optional<Sor> top = sors.findFirstBySeriesIdOrderByVersionNoDesc(s.getSeriesId());
        return view(s, ctx(), top.map(t -> t.getId().equals(s.getId())).orElse(true));
    }

    private SorView view(Sor s, Ctx c, boolean latest) {
        Designation d = c.designations().get(s.getDesignationId());
        SelectionMethod m = s.getSelectionMethod() == null ? null : c.methods().get(s.getSelectionMethod());
        return new SorView(s.getId(), s.getSeriesId(), s.getSorNo(), s.getVersionNo(), s.getDesignationId(), d == null ? null : d.getName(),
                s.getGrade(), s.getSalaryCode(), s.getTitle(), s.getServiceReference(), s.getEducationalQualifications(),
                s.getExperience(), s.getAgeMin(), s.getAgeMax(), s.getAgeReference(), s.getCompetencies(), s.getSelectionMethod(),
                m == null ? null : m.getNameEn(), s.getSelectionDetails(), s.getOtherConditions(), readTranslations(s.getTranslations()),
                s.getStatus().name(), s.isLocked(), latest, s.getChangeReason(), s.getWorkflowInstanceId(), s.getSubmittedAt(),
                s.getApprovedAt(), s.getApprovedBy(), s.getCreatedAt(), s.getCreatedBy(), s.getUpdatedAt(), s.getUpdatedBy());
    }

    private static Map<Long, Integer> latestVersions(List<Sor> all) {
        Map<Long, Integer> m = new HashMap<>();
        for (Sor s : all) m.merge(s.getSeriesId(), s.getVersionNo(), Math::max);
        return m;
    }

    private String nextSorNo() {
        int year = LocalDate.now().getYear();
        long n = sors.count() + 1;
        String no;
        do {
            no = String.format("SOR-%d-%03d", year, n++);
        } while (sors.existsBySorNo(no));
        return no;
    }

    private String writeTranslations(Map<String, Map<String, String>> in) {
        if (in == null) return null;
        Map<String, Map<String, String>> clean = new TreeMap<>();
        in.forEach((lang, fields) -> {
            if (!"si".equals(lang) && !"ta".equals(lang)) throw ApiException.badRequest("Translations are kept for Sinhala (si) and Tamil (ta) only");
            if (fields == null) return;
            Map<String, String> f = new TreeMap<>();
            fields.forEach((k, v) -> {
                if (!TRANSLATABLE.contains(k)) throw ApiException.badRequest("Field '" + k + "' is not translatable");
                if (!blank(v)) f.put(k, v.trim());
            });
            if (!f.isEmpty()) clean.put(lang, f);
        });
        if (clean.isEmpty()) return null;
        try {
            return json.writeValueAsString(clean);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Map<String, String>> readTranslations(String raw) {
        if (blank(raw)) return Map.of();
        try {
            return json.readValue(raw, new TypeReference<>() {
            });
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Map<String, String> englishTexts(Sor s) {
        Map<String, String> m = new HashMap<>();
        m.put("title", s.getTitle());
        m.put("serviceReference", s.getServiceReference());
        m.put("educationalQualifications", s.getEducationalQualifications());
        m.put("experience", s.getExperience());
        m.put("ageReference", s.getAgeReference());
        m.put("competencies", s.getCompetencies());
        m.put("selectionDetails", s.getSelectionDetails());
        m.put("otherConditions", s.getOtherConditions());
        return m;
    }

    private static Sor sample() {
        Sor s = new Sor();
        s.setSorNo("SOR");
        s.setVersionNo(1);
        s.setDesignationId(-1L);
        s.setTitle("");
        return s;
    }

    static String fill(String template, Map<String, String> values) {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(values.getOrDefault(m.group(1), m.group(0))));
        m.appendTail(sb);
        return sb.toString();
    }

    private static String statusLabel(SorStatus st, String lang) {
        if ("si".equals(lang)) return switch (st) {
            case APPROVED -> "අනුමතයි";
            case SUPERSEDED -> "ප්‍රතිස්ථාපිතයි";
            case PENDING -> "අනුමැතිය අපේක්ෂිතයි";
            default -> "කෙටුම්පත";
        };
        if ("ta".equals(lang)) return switch (st) {
            case APPROVED -> "அங்கீகரிக்கப்பட்டது";
            case SUPERSEDED -> "மாற்றீடு செய்யப்பட்டது";
            case PENDING -> "அங்கீகாரத்திற்காக";
            default -> "வரைவு";
        };
        return switch (st) {
            case APPROVED -> "Approved";
            case SUPERSEDED -> "Superseded";
            case PENDING -> "Pending approval";
            case RETURNED -> "Returned for correction";
            case REJECTED -> "Rejected";
            default -> "Draft";
        };
    }

    private static String language(String l) {
        String x = l == null ? "en" : l.trim().toLowerCase();
        if (!LANGUAGES.contains(x)) throw ApiException.badRequest("Language must be en, si or ta");
        return x;
    }

    private static SorStatus parseStatus(String s) {
        if (blank(s)) return null;
        try {
            return SorStatus.valueOf(s.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("Unknown SOR status: " + s);
        }
    }

    private static String describe(Sor s) {
        return s.getTitle() + " | des " + s.getDesignationId() + " | " + s.getGrade() + " | " + s.getSalaryCode() + " | age "
                + s.getAgeMin() + "-" + s.getAgeMax() + " | " + s.getSelectionMethod() + " | quals " + len(s.getEducationalQualifications())
                + " chars | exp " + len(s.getExperience()) + " chars";
    }

    private static int len(String s) {
        return s == null ? 0 : s.length();
    }

    private static String pick(Map<String, String> tr, String key, String en) {
        String t = tr.get(key);
        return nz(blank(t) ? en : t);
    }

    private static String or(String a, String b) {
        return blank(a) ? b : a;
    }

    private static String nz(String s) {
        return blank(s) ? "—" : s;
    }

    static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String trimToNull(String s) {
        return blank(s) ? null : s.trim();
    }

    private static String limit(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
