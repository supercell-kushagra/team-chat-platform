package com.teamchat.platform.attachment;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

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

    /** Before every file. */
    private static final RemovedFile START = new RemovedFile(new UUID(0, 0), null, Instant.EPOCH);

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

    /**
     * Every minute, so that the space of deleted files is soon free again. It is cheap: both questions
     * are answered from indexes that hold only what is waiting.
     */
    @Scheduled(fixedDelayString = "${chat.files.clean-up-interval:PT1M}",
            initialDelayString = "${chat.files.clean-up-interval:PT1M}")
    void run() {
        Instant now = clock.instant();
        attachments.markUnsentRemoved(now.minus(UNSENT_LIFETIME), now);
        int deleted = 0;
        List<String> refused = new ArrayList<>();
        Batch batch = new Batch(0, List.of(), START);
        while (batch.next() != null) {
            RemovedFile after = batch.next();
            batch = transaction.execute(status -> deleteBatch(after));
            deleted += batch.deleted();
            refused.addAll(batch.refused());
        }
        if (deleted > 0) {
            log.info("Deleted {} files that were never sent or whose message was deleted", deleted);
        }
        if (!refused.isEmpty()) {
            log.warn("The file store refused to delete {} files; trying again at the next run. The first: {}",
                    refused.size(), refused.getFirst());
        }
    }

    /** What one transaction did. {@code next}: continue after this file, or null if the run is over. */
    private record Batch(int deleted, List<String> refused, RemovedFile next) {
    }

    /**
     * The rows stay locked while their files are deleted, and the other instance skips locked rows, so
     * the two share the work.
     *
     * <p>A file the store refuses to delete keeps its row for the next run, and the walk goes on after it:
     * one bad file must not hold up the others for ever. When the store doesn't answer at all, the others
     * would fail too, each after a long wait, so the run ends.
     */
    private Batch deleteBatch(RemovedFile after) {
        List<RemovedFile> files = attachments.claimRemovedAfter(after.removedAt(), after.id(), BATCH);
        int deleted = 0;
        List<String> refused = new ArrayList<>();
        for (RemovedFile file : files) {
            try {
                store.delete(file.objectKey());
            } catch (FileStore.UnavailableException e) {
                if (!e.storeAnswered()) {
                    log.warn("Could not reach the file store; trying again at the next run: {}", e.getCause().toString());
                    return new Batch(deleted, refused, null);
                }
                refused.add(file.objectKey() + ": " + e.getCause());
                continue;
            }
            attachments.delete(file.id());
            deleted++;
        }
        return new Batch(deleted, refused, files.size() < BATCH ? null : files.getLast());
    }
}
