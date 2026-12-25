package com.teamchat.platform.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.teamchat.platform.attachment.AttachmentRepository.AttachmentRow;
import com.teamchat.platform.attachment.api.AttachmentView;
import com.teamchat.platform.attachment.api.MessageAttachments;
import com.teamchat.platform.common.web.BadRequestException;
import com.teamchat.platform.common.web.ConflictException;
import com.teamchat.platform.common.web.ForbiddenException;
import com.teamchat.platform.common.web.NotFoundException;
import com.teamchat.platform.conversation.api.ConversationAccess;
import com.teamchat.platform.workspace.api.WorkspaceMembership;

import org.springframework.http.ContentDisposition;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

/** Uploading files, sending them with messages, and handing out download links (PRD 3.8). */
@Service
class AttachmentService implements MessageAttachments {

    static final long MAX_BYTES = 5 * 1024 * 1024;
    private static final int MAX_NAME_LENGTH = 200;

    /** Not one of the accepted types: HTTP 415. */
    static class UnsupportedFileException extends RuntimeException {
        UnsupportedFileException() {
            super("Only PNG, JPEG, WebP and GIF images and PDF files can be attached");
        }
    }

    /** Over {@link #MAX_BYTES}: HTTP 413. */
    static class FileTooLargeException extends RuntimeException {
        FileTooLargeException() {
            super("A file can be at most 5 MB");
        }
    }

    private final AttachmentRepository attachments;
    private final ConversationAccess conversations;
    private final WorkspaceMembership workspaces;
    private final FileStore store;
    private final TransactionTemplate transaction;
    private final DataSize limit;
    private final Clock clock;

    AttachmentService(AttachmentRepository attachments, ConversationAccess conversations,
                      WorkspaceMembership workspaces, FileStore store, FileStoreProperties properties,
                      TransactionTemplate transaction, Clock clock) {
        this.attachments = attachments;
        this.conversations = conversations;
        this.workspaces = workspaces;
        this.store = store;
        this.limit = properties.workspaceLimit();
        this.transaction = transaction;
        this.clock = clock;
    }

    /**
     * Checks the file and stores it, not yet on any message.
     *
     * <p>Deliberately not one transaction: storing 5 MB takes time, and a transaction would hold a
     * database connection meanwhile. Instead the row is committed first, then the file is stored. If
     * the app stops in between, the row is an upload that was never sent, and the clean-up handles it.
     * The other way round would leave a file that nothing in the database knows about.
     *
     * <p>The row also reserves the file's space, so uploads running at the same time can't together go
     * over the workspace's limit.
     */
    AttachmentView upload(UUID conversationId, UUID userId, MultipartFile file) {
        var conversation = conversations.requireMember(conversationId, userId);
        conversation.requireNotArchived();
        if (workspaces.isDemo(conversation.workspaceId())) {
            throw new ForbiddenException("Files can't be attached in a demo workspace");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new FileTooLargeException();
        }
        if (file.isEmpty()) {
            throw new BadRequestException("The file is empty");
        }
        FileType type = FileType.detect(header(file)).orElseThrow(UnsupportedFileException::new);

        UUID id = UUID.randomUUID();
        AttachmentRow row = new AttachmentRow(id, userId, conversation.workspaceId(), conversationId, null, conversationId + "/" + id,
                cleanName(file.getOriginalFilename()), type.contentType, file.getSize());
        transaction.executeWithoutResult(status -> {
            attachments.lockStorage(row.workspaceId());
            if (attachments.storedBytes(row.workspaceId()) + row.sizeBytes() > limit.toBytes()) {
                throw new ConflictException("This workspace has used its " + limit.toMegabytes()
                        + " MB for files. Delete messages with files to make room, then wait a minute");
            }
            attachments.insert(row, clock.instant());
        });
        try {
            store.put(row.objectKey(), row.contentType(), row.sizeBytes(), file);
        } catch (FileStore.UnavailableException e) {
            attachments.markRemoved(id, clock.instant());
            throw e;
        }
        return view(row);
    }

    /**
     * Its uploader took it out of the message before sending. Without this it would hold its space for
     * an hour. A file that was sent goes only with its message.
     */
    void discard(UUID attachmentId, UUID userId) {
        if (!attachments.markUnsentRemoved(attachmentId, userId, clock.instant())) {
            throw notFound();
        }
    }

    private static byte[] header(MultipartFile file) {
        try (InputStream in = file.getInputStream()) {
            return in.readNBytes(FileType.HEADER_LENGTH);
        } catch (IOException e) {
            throw new BadRequestException("The file could not be read");
        }
    }

    /** Only ever shown as text and used as the download's name; the store never sees it as a path. */
    static String cleanName(String original) {
        String name = original == null ? "" : original;
        name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        // Control characters, and the invisible ones that can make "gpj.exe" read as "exe.jpg".
        name = name.replaceAll("[\\p{Cntrl}\\p{Cf}]", "").strip();
        if (name.codePointCount(0, name.length()) > MAX_NAME_LENGTH) {
            // Keep the end: it has the extension.
            name = name.substring(name.offsetByCodePoints(name.length(), -MAX_NAME_LENGTH));
        }
        return name.isEmpty() ? "file" : name;
    }

    /**
     * A five-minute link to the file, for someone who may read it now. Everyone else gets the same 404,
     * whether the file exists or not.
     */
    @Transactional(readOnly = true)
    public URI link(UUID attachmentId, UUID userId, URI siteOrigin) {
        AttachmentRow file = attachments.findAvailable(attachmentId).orElseThrow(AttachmentService::notFound);
        // Not sent yet: nobody else has seen it.
        if (file.messageId() == null && !file.uploaderId().equals(userId)) {
            throw notFound();
        }
        try {
            conversations.requireMember(file.conversationId(), userId);
        } catch (NotFoundException | ForbiddenException e) {
            throw notFound();
        }
        // A PDF is saved, never opened on our own site, where a script inside it would run as us.
        var disposition = file.contentType().equals(FileType.PDF.contentType)
                ? ContentDisposition.attachment() : ContentDisposition.inline();
        return store.link(siteOrigin, file.objectKey(), file.contentType(),
                disposition.filename(file.fileName(), StandardCharsets.UTF_8).build());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<AttachmentView> attach(UUID conversationId, UUID senderId, UUID messageId, List<UUID> attachmentIds) {
        if (attachmentIds.size() > MAX_PER_MESSAGE) {
            throw new BadRequestException("A message can have at most " + MAX_PER_MESSAGE + " files");
        }
        List<AttachmentView> attached = new ArrayList<>();
        for (UUID id : attachmentIds) {
            attached.add(attachments.attach(id, senderId, conversationId, messageId, attached.size())
                    .map(AttachmentService::view)
                    .orElseThrow(() -> new BadRequestException("A file is no longer available. Attach it again")));
        }
        return attached;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, List<AttachmentView>> ofMessages(Collection<UUID> messageIds) {
        Map<UUID, List<AttachmentView>> byMessage = new LinkedHashMap<>();
        if (!messageIds.isEmpty()) {
            for (AttachmentRow row : attachments.findForMessages(messageIds)) {
                byMessage.computeIfAbsent(row.messageId(), m -> new ArrayList<>()).add(view(row));
            }
        }
        return byMessage;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void removeFrom(UUID messageId) {
        attachments.markRemovedFromMessage(messageId, clock.instant());
    }

    private static AttachmentView view(AttachmentRow row) {
        return new AttachmentView(row.id(), row.fileName(), row.contentType(), row.sizeBytes());
    }

    private static NotFoundException notFound() {
        return new NotFoundException("File not found");
    }
}
