package com.teamchat.platform.attachment.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** What the messaging module needs from attachments. All calls join the caller's transaction. */
public interface MessageAttachments {

    /** PRD 3.8. Also enforced by the database. */
    int MAX_PER_MESSAGE = 4;

    /**
     * Gives uploaded files to a message that is being sent, in this order. Each must have been uploaded
     * by the sender to this conversation, not be on another message, and not have expired.
     *
     * @throws com.teamchat.platform.common.web.BadRequestException if one can't be used; nothing is
     *         attached, because the caller's transaction rolls back
     */
    List<AttachmentView> attach(UUID conversationId, UUID senderId, UUID messageId, List<UUID> attachmentIds);

    /** The files of each message, in order. Messages without files are absent. */
    Map<UUID, List<AttachmentView>> ofMessages(Collection<UUID> messageIds);

    /**
     * The message was deleted. Its files can't be opened from the moment this commits; the files
     * themselves are deleted by the clean-up job.
     */
    void removeFrom(UUID messageId);
}
