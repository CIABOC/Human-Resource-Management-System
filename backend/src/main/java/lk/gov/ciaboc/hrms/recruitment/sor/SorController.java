package lk.gov.ciaboc.hrms.recruitment.sor;

import lk.gov.ciaboc.hrms.recruitment.sor.SorEntities.SelectionMethod;
import lk.gov.ciaboc.hrms.recruitment.sor.SorEntities.SorTemplate;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Scheme of Recruitment API (spec v2.1 REQ 8.1-8.3). Reading is open to recruitment staff and the Publisher; preparing
 * a SOR needs SOR_MANAGE. Approval goes through the SOR_APPROVAL workflow (approvals inbox), never through this API.
 */
@RestController
@RequestMapping("/api/recruitment/sor")
@RequiredArgsConstructor
public class SorController {
    private static final String READ = "hasAnyAuthority('REC_VIEW','SOR_MANAGE','SOR_PUBLISH')";
    private final SorService service;

    @GetMapping
    @PreAuthorize(READ)
    public List<SorService.SorView> list(@RequestParam(required = false) String status,
                                         @RequestParam(required = false) Long designationId,
                                         @RequestParam(defaultValue = "false") boolean latestOnly) {
        return service.list(status, designationId, latestOnly);
    }

    @GetMapping("/{id}")
    @PreAuthorize(READ)
    public SorService.SorView get(@PathVariable Long id) {
        return service.get(id);
    }

    @GetMapping("/{id}/versions")
    @PreAuthorize(READ)
    public List<SorService.SorView> versions(@PathVariable Long id) {
        return service.versions(id);
    }

    @PostMapping
    @PreAuthorize("hasAuthority('SOR_MANAGE')")
    public SorService.SorView create(@RequestBody SorService.SorRequest r) {
        return service.create(r);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('SOR_MANAGE')")
    public SorService.SorView update(@PathVariable Long id, @RequestBody SorService.SorRequest r) {
        return service.update(id, r);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('SOR_MANAGE')")
    public void discard(@PathVariable Long id) {
        service.discard(id);
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasAuthority('SOR_MANAGE')")
    public SorService.SorView submit(@PathVariable Long id) {
        return service.submit(id);
    }

    @PostMapping("/{id}/versions")
    @PreAuthorize("hasAuthority('SOR_MANAGE')")
    public SorService.SorView newVersion(@PathVariable Long id, @RequestBody SorService.VersionRequest r) {
        return service.newVersion(id, r.reason());
    }

    @GetMapping("/{id}/render")
    @PreAuthorize(READ)
    public SorService.RenderedSor render(@PathVariable Long id, @RequestParam(defaultValue = "en") String lang) {
        return service.render(id, lang);
    }

    @GetMapping("/{id}/pdf")
    @PreAuthorize(READ)
    public ResponseEntity<byte[]> pdf(@PathVariable Long id, @RequestParam(defaultValue = "en") String lang) {
        byte[] body = service.pdf(id, lang);
        SorService.SorView s = service.get(id);
        String name = (s.sorNo() + "-v" + s.versionNo() + "-" + lang + ".pdf").replaceAll("[^A-Za-z0-9._-]", "_");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(body);
    }

    @GetMapping("/templates")
    @PreAuthorize(READ)
    public List<SorTemplate> templates() {
        return service.templates();
    }

    @GetMapping("/templates/placeholders")
    @PreAuthorize(READ)
    public List<String> placeholders() {
        return service.placeholders();
    }

    @PutMapping("/templates/{id}")
    @PreAuthorize("hasAuthority('SOR_MANAGE')")
    public SorTemplate updateTemplate(@PathVariable Long id, @RequestBody SorService.TemplateRequest r) {
        return service.updateTemplate(id, r);
    }

    @GetMapping("/selection-methods")
    @PreAuthorize(READ)
    public List<SelectionMethod> selectionMethods() {
        return service.selectionMethods();
    }
}
