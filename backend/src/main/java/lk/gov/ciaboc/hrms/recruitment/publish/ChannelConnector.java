package lk.gov.ciaboc.hrms.recruitment.publish;

import java.time.Duration;
import java.time.LocalDate;

/**
 * Sends a post to one external channel (REQ 8.4). Implementations throw {@link ChannelException} with a readable
 * message when the channel refuses or cannot be reached; the caller records it as a failed attempt that can be retried.
 */
public interface ChannelConnector {

    /** Where and how to post: endpoint from integration_config, token from the secrets vault / environment. */
    record Target(String channel, String endpoint, String token, Duration timeout) {
    }

    /** Post content built from the SOR. */
    record Message(String reference, String title, String content, LocalDate openingDate, LocalDate closingDate, String link) {
    }

    /** What the channel returned: its own id for the post and the public link. */
    record Result(String externalId, String postUrl) {
    }

    Result post(Target target, Message message);

    /** Replaces the text of a live post. Only called for channels listed in publish.can-update. */
    Result update(Target target, String externalId, Message message);

    /** Removes a live post. Only called for channels listed in publish.can-withdraw. */
    void remove(Target target, String externalId);

    class ChannelException extends RuntimeException {
        public ChannelException(String message) {
            super(message);
        }

        public ChannelException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
