package lk.gov.ciaboc.hrms.recruitment.publish;

import lk.gov.ciaboc.hrms.recruitment.publish.PublishEntities.*;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

interface PublicationRepository extends JpaRepository<Publication, Long> {
    List<Publication> findAllByOrderByIdDesc();

    List<Publication> findByVacancyIdOrderByIdDesc(Long vacancyId);

    List<Publication> findBySorIdOrderByIdDesc(Long sorId);

    List<Publication> findByStatusIn(Collection<PublicationStatus> statuses);
}

interface PublicationPostRepository extends JpaRepository<PublicationPost, Long> {
    List<PublicationPost> findByPublicationIdOrderByIdAsc(Long publicationId);

    List<PublicationPost> findByPublicationIdIn(Collection<Long> publicationIds);
}

interface PublicationEventRepository extends JpaRepository<PublicationEvent, Long> {
    List<PublicationEvent> findByPublicationIdOrderByOccurredAtDescIdDesc(Long publicationId);
}
