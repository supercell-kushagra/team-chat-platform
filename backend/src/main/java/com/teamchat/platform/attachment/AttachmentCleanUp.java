package com.teamchat.platform.attachment;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import com.teamchat.platform.attachment.AttachmentRepository.RemovedFile;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes files nobody can reach any more: uploads never sent, and files of deleted messages
 * (ARCHITECTURE §10, §11). Both instances run it.
 *
 * <p>Two steps, each safe to repeat. First, uploads left unsent for an hour are marked as removed, and
 * that is committed: from then on they can't be sent. Only then are files deleted. Deleting the file in
 * the same transaction as the mark would be wrong: if that transaction rolled back, the upload would be
 * sendable again but its file gone.
 */
@Component
class AttachmentCleanUp {

    static final Duration UNSENT_LIFETIME = Duration.ofHours(1);
    static final int BATCH = 20;

    private static final Logger log = LoggerFactory.getLogger(AttachmentCleanUp.class);

    private final AttachmentRepository attachments;
    private final FileStore store;
    private final TransactionTemplate transaction;
    private final Clock clock;

    AttachmentCleanUp(AttachmentRepository attachments, FileStore store, TransactionTemplate transaction, Clock clock) {
        this.attachments = attachments;
        this.store = store;
        this.transaction = transaction;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${chat.files.clean-up-interval:PT15M}",
            initialDelayString = "${chat.files.clean-up-interval:PT15M}")
    void run() {
        Instant now = clock.instant();
        attachments.markUnsentRemoved(now.minus(UNSENT_LIFETIME), now);
        int deleted = 0;
        int batch;
        do {
            batch = transaction.execute(status -> deleteBatch());
            deleted += batch;
        } while (batch == BATCH);
        if (deleted > 0) {
            log.info("Deleted {} files that were never sent or whose message was deleted", deleted);
        }
    }

    /**
     * The rows stay locked while their files are deleted, and the other instance skips locked rows, so
     * the two share the work. Returns how many were deleted; less than a full batch ends the run.
     */
    private int deleteBatch() {
        List<RemovedFile> files = attachments.claimRemoved(BATCH);
        int deleted = 0;
        for (RemovedFile file : files) {
            try {
                store.delete(file.objectKey());
            } catch (FileStore.UnavailableException e) {
                // The rows of the files not deleted stay, so the next run tries them again.
                log.warn("Could not delete a file; trying again at the next run: {}", e.getCause().toString());
                return deleted;
            }
            attachments.delete(file.id());
            deleted++;
        }
        return deleted;
    }
}
