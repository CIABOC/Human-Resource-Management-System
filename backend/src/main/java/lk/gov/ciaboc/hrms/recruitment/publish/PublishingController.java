package lk.gov.ciaboc.hrms.recruitment.publish;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Publishing API (spec v2.1 REQ 8.4-8.7). Only the Publisher role (SOR_PUBLISH) can preview, publish, retry, update or
 * withdraw; recruitment staff can see what was published and the per-channel results.
 */
@RestController
@RequiredArgsConstructor
public class PublishingController {
    private static final String READ = "hasAnyAuthority('REC_VIEW','SOR_MANAGE','SOR_PUBLISH')";
    private final PublishingService service;

    @GetMapping("/api/recruitment/publishing/channels")
    @PreAuthorize(READ)
    public List<PublishingService.ChannelInfo> channels() {
        return service.channels();
    }

    @PostMapping("/api/recruitment/publishing/preview")
    @PreAuthorize("hasAuthority('SOR_PUBLISH')")
    public PublishingService.PublishPreview preview(@RequestBody PublishingService.PublishRequest r) {
        return service.preview(r);
    }

    @PostMapping("/api/recruitment/publishing")
    @PreAuthorize("hasAuthority('SOR_PUBLISH')")
    public PublishingService.PublicationView publish(@RequestBody PublishingService.PublishRequest r) {
        return service.publish(r);
    }

    @GetMapping("/api/recruitment/publishing")
    @PreAuthorize(READ)
    public List<PublishingService.PublicationView> list(@RequestParam(required = false) Long vacancyId,
                                                        @RequestParam(required = false) Long sorId) {
        return service.list(vacancyId, sorId);
    }

    @GetMapping("/api/recruitment/publishing/{id}")
    @PreAuthorize(READ)
    public PublishingService.PublicationView get(@PathVariable Long id) {
        return service.get(id);
    }

    @PostMapping("/api/recruitment/publishing/{id}/retry")
    @PreAuthorize("hasAuthority('SOR_PUBLISH')")
    public PublishingService.PublicationView retry(@PathVariable Long id) {
        return service.retry(id);
    }

    @PostMapping("/api/recruitment/publishing/{id}/update")
    @PreAuthorize("hasAuthority('SOR_PUBLISH')")
    public PublishingService.PublicationView update(@PathVariable Long id, @RequestBody PublishingService.UpdateRequest r) {
        return service.update(id, r);
    }

    @PostMapping("/api/recruitment/publishing/{id}/withdraw")
    @PreAuthorize("hasAuthority('SOR_PUBLISH')")
    public PublishingService.PublicationView withdraw(@PathVariable Long id, @RequestBody PublishingService.WithdrawRequest r) {
        return service.withdraw(id, r);
    }

    /** Advertised vacancies for the website / applicant portal (no sign-in; /api/public/** is open). */
    @GetMapping("/api/public/vacancies")
    public List<PublishingService.PublicVacancy> publicVacancies() {
        return service.publicVacancies();
    }
}
