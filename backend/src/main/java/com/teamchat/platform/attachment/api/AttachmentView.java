package com.teamchat.platform.attachment.api;

import java.util.UUID;

/** A file on a message, as clients see it. The file itself is behind {@code GET /api/attachments/{id}}. */
public record AttachmentView(UUID id, String fileName, String contentType, long sizeBytes) {
}
