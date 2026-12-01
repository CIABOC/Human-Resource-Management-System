package lk.gov.ciaboc.hrms.recruitment.publish;

import jakarta.persistence.*;
import lk.gov.ciaboc.hrms.common.BaseEntity;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.time.LocalDate;

/** Publication of an approved SOR / vacancy to the official channels (spec v2.1 REQ 8.4-8.7). */
public final class PublishEntities {
    private PublishEntities() {
    }

    public enum PublicationStatus {PUBLISHED, PARTIAL, FAILED, WITHDRAWN}

    /**
     * POSTED = accepted by the live channel; SIMULATED = channel connector switched off, recorded only;
     * WITHDRAW_MANUAL = the platform does not allow removal by the system, the Publisher must remove it by hand.
     */
    public enum PostStatus {PENDING, POSTED, SIMULATED, FAILED, WITHDRAWN, WITHDRAW_MANUAL}

    public enum EventAction {PUBLISH, RETRY, UPDATE, WITHDRAW}

    public enum EventOutcome {SUCCESS, SIMULATED, FAILED, MANUAL, SKIPPED}

    @Getter
    @Setter
    @Entity(name = "RecPublication")
    @Table(name = "rec_publication")
    public static class Publication extends BaseEntity {
        @Column(name = "vacancy_id", nullable = false)
        private Long vacancyId;
        @Column(name = "sor_id", nullable = false)
        private Long sorId;
        @Column(name = "opening_date", nullable = false)
        private LocalDate openingDate;
        @Column(name = "closing_date", nullable = false)
        private LocalDate closingDate;
        @Enumerated(EnumType.STRING)
        @Column(nullable = false, length = 20)
        private PublicationStatus status;
        @Column(name = "confirmed_at", nullable = false)
        private Instant confirmedAt;
        @Column(name = "confirmed_by", nullable = false, length = 100)
        private String confirmedBy;
        @Column(name = "withdrawn_at")
        private Instant withdrawnAt;
        @Column(name = "withdrawn_by", length = 100)
        private String withdrawnBy;
        @Column(name = "withdraw_reason", length = 1000)
        private String withdrawReason;
        @Column(name = "updated_reason", length = 1000)
        private String updatedReason;
    }

    @Getter
    @Setter
    @Entity(name = "RecPublicationPost")
    @Table(name = "rec_publication_post")
    public static class PublicationPost extends BaseEntity {
        @Column(name = "publication_id", nullable = false)
        private Long publicationId;
        @Column(nullable = false, length = 30)
        private String channel;
        @Column(nullable = false, length = 300)
        private String title;
        @Column(nullable = false, columnDefinition = "text")
        private String content;
        @Enumerated(EnumType.STRING)
        @Column(nullable = false, length = 20)
        private PostStatus status = PostStatus.PENDING;
        @Column(name = "external_id", length = 200)
        private String externalId;
        @Column(name = "post_url", length = 500)
        private String postUrl;
        @Column(nullable = false)
        private int attempts;
        @Column(name = "last_error", length = 1000)
        private String lastError;
        @Column(name = "posted_at")
        private Instant postedAt;
        @Column(name = "last_attempt_at")
        private Instant lastAttemptAt;
        @Column(name = "updated_at_channel")
        private Instant updatedAtChannel;

        public boolean isLive() {
            return status == PostStatus.POSTED || status == PostStatus.SIMULATED;
        }
    }

    @Getter
    @Setter
    @Entity(name = "RecPublicationEvent")
    @Table(name = "rec_publication_event")
    public static class PublicationEvent extends BaseEntity {
        @Column(name = "publication_id", nullable = false)
        private Long publicationId;
        @Column(name = "post_id")
        private Long postId;
        @Column(length = 30)
        private String channel;
        @Enumerated(EnumType.STRING)
        @Column(nullable = false, length = 20)
        private EventAction action;
        @Enumerated(EnumType.STRING)
        @Column(nullable = false, length = 20)
        private EventOutcome outcome;
        @Column(length = 1000)
        private String detail;
        @Column(name = "post_url", length = 500)
        private String postUrl;
        @Column(nullable = false, length = 100)
        private String actor;
        @Column(name = "occurred_at", nullable = false)
        private Instant occurredAt;
    }
}
