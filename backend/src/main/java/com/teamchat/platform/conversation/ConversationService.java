package com.teamchat.platform.conversation;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.teamchat.platform.common.web.BadRequestException;
import com.teamchat.platform.common.web.ConflictException;
import com.teamchat.platform.common.web.ForbiddenException;
import com.teamchat.platform.common.web.NotFoundException;
import com.teamchat.platform.conversation.ConversationRepository.ConversationRow;
import com.teamchat.platform.conversation.api.ConversationKind;
import com.teamchat.platform.conversation.api.UnreadCounts;
import com.teamchat.platform.identity.api.UserDirectory;
import com.teamchat.platform.identity.api.UserSummary;
import com.teamchat.platform.realtime.api.FrameTypes;
import com.teamchat.platform.realtime.api.LiveEvents;
import com.teamchat.platform.workspace.api.WorkspaceMembership;
import com.teamchat.platform.workspace.api.WorkspaceRole;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Channels and direct messages (PRD 3.3, 3.4).
 *
 * <p>Every action that gives someone access (create, join, add, open a DM) first takes a shared lock
 * on the workspace membership rows involved ({@link WorkspaceMembership#lockRoleOf}). If the person is
 * being removed at that moment, one of the two transactions waits for the other, so a removed member
 * can't slip into a channel.
 */
@Service
class ConversationService {

    static final String GENERAL = "general";
    private static final Pattern CHANNEL_NAME = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,39}$");

    /** A conversation as the requesting user sees it. */
    record ConversationView(UUID id, UUID workspaceId, ConversationKind kind, String name,
                            boolean privateChannel, boolean defaultChannel, boolean archived, boolean joined,
                            long lastMessageSeq, Long lastReadSeq, UserSummary otherUser, Long memberCount,
                            Integer unreadCount) {
    }

    private final ConversationRepository conversations;
    private final WorkspaceMembership workspaces;
    private final UserDirectory users;
    private final UnreadCounts unreadCounts;
    private final LiveEvents live;
    private final Clock clock;

    ConversationService(ConversationRepository conversations, WorkspaceMembership workspaces,
                        UserDirectory users, UnreadCounts unreadCounts, LiveEvents live, Clock clock) {
        this.unreadCounts = unreadCounts;
        this.live = live;
        this.conversations = conversations;
        this.workspaces = workspaces;
        this.users = users;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void createGeneralChannel(UUID workspaceId, UUID ownerId, Instant now) {
        UUID id = UUID.randomUUID();
        conversations.insertChannel(id, workspaceId, GENERAL, false, true, ownerId, now);
        conversations.addMember(id, ownerId, now);
    }

    /** Owner only (PRD 2). The creator joins the new channel. */
    @Transactional
    ConversationView createChannel(UUID workspaceId, UUID actorId, String rawName, boolean isPrivate) {
        WorkspaceRole role = workspaces.lockRoleOf(workspaceId, actorId).orElseThrow(ConversationService::workspaceNotFound);
        if (role != WorkspaceRole.OWNER) {
            throw new ForbiddenException("Only the workspace owner can create channels");
        }
        String name = normalizeChannelName(rawName);
        Instant now = clock.instant();
        UUID id = UUID.randomUUID();
        if (!conversations.insertChannel(id, workspaceId, name, isPrivate, false, actorId, now)) {
            throw new ConflictException("A channel named #" + name + " already exists");
        }
        conversations.addMember(id, actorId, now);
        return view(conversations.find(id).orElseThrow(), actorId);
    }

    static String normalizeChannelName(String raw) {
        String name = raw.strip().toLowerCase(Locale.ROOT);
        if (name.startsWith("#")) {
            name = name.substring(1);
        }
        if (!CHANNEL_NAME.matcher(name).matches()) {
            throw new BadRequestException(
                    "Channel names are 1-40 characters: lower-case letters, digits, '-' and '_', starting with a letter or digit");
        }
        return name;
    }

    /**
     * The sidebar: every channel and DM of the workspace the user is in, with unread counts.
     *
     * <p>REPEATABLE READ: {@code lastMessageSeq} and the counts come from one snapshot. The client adds
     * live messages numbered above {@code lastMessageSeq} to the count. Under READ COMMITTED a message
     * committed between the two queries would already be in the count and then be added again.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    List<ConversationView> sidebar(UUID workspaceId, UUID userId) {
        requireWorkspaceMember(workspaceId, userId);
        var rows = conversations.findMemberships(workspaceId, userId);
        Map<UUID, UserSummary> names = users.findByIds(rows.stream()
                .map(r -> r.conversation())
                .filter(c -> c.kind() == ConversationKind.DM)
                .map(c -> c.otherDmUser(userId))
                .toList());
        Map<UUID, Integer> unread = unreadCounts.countUnread(userId, rows.stream()
                .collect(Collectors.toMap(r -> r.conversation().id(), r -> r.lastReadSeq())));
        List<ConversationView> result = new ArrayList<>();
        for (var row : rows) {
            ConversationRow c = row.conversation();
            UserSummary other = c.kind() == ConversationKind.DM ? names.get(c.otherDmUser(userId)) : null;
            result.add(new ConversationView(c.id(), c.workspaceId(), c.kind(), c.name(), c.isPrivate(),
                    c.isDefault(), c.archivedAt() != null, true, c.lastMessageSeq(), row.lastReadSeq(), other, null,
                    unread.getOrDefault(c.id(), 0)));
        }
        return result;
    }

    /** "Browse channels": public channels and the private ones the user is in. */
    @Transactional(readOnly = true)
    List<ConversationView> browseChannels(UUID workspaceId, UUID userId) {
        requireWorkspaceMember(workspaceId, userId);
        return conversations.findVisibleChannels(workspaceId, userId).stream()
                .map(r -> {
                    ConversationRow c = r.conversation();
                    return new ConversationView(c.id(), c.workspaceId(), c.kind(), c.name(), c.isPrivate(),
                            c.isDefault(), c.archivedAt() != null, r.joined(), c.lastMessageSeq(), null, null,
                            r.memberCount(), null);
                })
                .toList();
    }

    @Transactional(readOnly = true)
    ConversationView get(UUID conversationId, UUID userId) {
        return view(requireVisible(conversationId, userId), userId);
    }

    @Transactional(readOnly = true)
    List<UserSummary> members(UUID conversationId, UUID userId) {
        ConversationRow c = requireVisible(conversationId, userId);
        List<UUID> ids = conversations.findMemberIds(c.id());
        Map<UUID, UserSummary> names = users.findByIds(ids);
        return ids.stream().map(names::get).filter(java.util.Objects::nonNull).toList();
    }

    /** Join a public channel. Joining twice is harmless. Private channels and DMs can't be joined. */
    @Transactional
    ConversationView join(UUID conversationId, UUID userId) {
        ConversationRow c = conversations.find(conversationId).orElseThrow(ConversationAccessService::notFound);
        workspaces.lockRoleOf(c.workspaceId(), userId).orElseThrow(ConversationAccessService::notFound);
        if (!c.isPublicChannel() && !conversations.isMember(c.id(), userId)) {
            throw ConversationAccessService.notFound();
        }
        conversations.addMember(c.id(), userId, clock.instant());
        return view(c, userId);
    }

    /** Leave a channel. #general and DMs can't be left. Leaving twice is harmless. */
    @Transactional
    void leave(UUID conversationId, UUID userId) {
        ConversationRow c = requireVisible(conversationId, userId);
        if (c.kind() == ConversationKind.DM) {
            throw new BadRequestException("Direct messages can't be left");
        }
        if (c.isDefault()) {
            throw new BadRequestException("Everyone stays in #" + GENERAL);
        }
        conversations.removeMember(c.id(), userId);
    }

    /**
     * Adds a workspace member to a channel. Allowed for anyone already in the channel, so members of
     * a private channel can bring others in (PRD 3.3).
     */
    @Transactional
    void addMember(UUID conversationId, UUID actorId, UUID newMemberId) {
        ConversationRow c = conversations.find(conversationId).orElseThrow(ConversationAccessService::notFound);
        if (!conversations.isMember(c.id(), actorId)) {
            throw refusal(c, actorId);
        }
        if (c.kind() == ConversationKind.DM) {
            throw new BadRequestException("People can't be added to a direct message");
        }
        if (c.archivedAt() != null) {
            throw new ConflictException("This channel is archived and read-only");
        }
        workspaces.lockRoleOf(c.workspaceId(), newMemberId)
                .orElseThrow(() -> new NotFoundException("Member not found"));
        conversations.addMember(c.id(), newMemberId, clock.instant());
    }

    /** Owner only. Archived channels are read-only but still readable. Archiving twice is harmless. */
    @Transactional
    ConversationView archive(UUID conversationId, UUID actorId) {
        ConversationRow c = requireVisible(conversationId, actorId);
        if (workspaces.roleOf(c.workspaceId(), actorId).orElse(null) != WorkspaceRole.OWNER) {
            throw new ForbiddenException("Only the workspace owner can archive channels");
        }
        if (c.kind() == ConversationKind.DM) {
            throw new BadRequestException("Direct messages can't be archived");
        }
        if (c.isDefault()) {
            throw new BadRequestException("#" + GENERAL + " can't be archived");
        }
        // Takes the conversation row lock, so it waits for any send in progress, and every send
        // after it sees the archive (ConversationAccess.lockForWriting).
        conversations.archive(c.id(), clock.instant());
        return view(conversations.find(c.id()).orElseThrow(), actorId);
    }

    /**
     * Opens the DM between two members, creating it the first time. Opening it again (or twice at
     * once) returns the same conversation (PRD 3.4).
     */
    @Transactional
    ConversationView openDm(UUID workspaceId, UUID actorId, UUID otherUserId) {
        if (actorId.equals(otherUserId)) {
            throw new BadRequestException("Choose someone else to message");
        }
        workspaces.lockRoleOf(workspaceId, actorId).orElseThrow(ConversationService::workspaceNotFound);
        workspaces.lockRoleOf(workspaceId, otherUserId).orElseThrow(() -> new NotFoundException("Member not found"));
        UUID low = lower(actorId, otherUserId);
        UUID high = low.equals(actorId) ? otherUserId : actorId;
        Instant now = clock.instant();
        UUID id = conversations.findOrCreateDm(workspaceId, low, high, actorId, now);
        // A member who was removed and later re-invited gets their old DM back.
        conversations.addMember(id, low, now);
        conversations.addMember(id, high, now);
        return view(conversations.find(id).orElseThrow(), actorId);
    }

    /**
     * The lower of two UUIDs in PostgreSQL's order. PostgreSQL compares UUIDs byte by byte, unsigned;
     * Java's {@link UUID#compareTo} compares two signed longs and can disagree. The canonical string
     * form is the bytes in hex, in order, so comparing strings gives PostgreSQL's order, which the
     * {@code dm_user_low < dm_user_high} CHECK depends on.
     */
    static UUID lower(UUID a, UUID b) {
        return a.toString().compareTo(b.toString()) <= 0 ? a : b;
    }

    /**
     * Marks the conversation read up to message {@code seq} and tells the user's other tabs (PRD 3.7).
     * Returns the resulting position, which is further on if another tab got there first. A number
     * beyond the last message is cut to it, or messages not sent yet would count as read.
     */
    @Transactional
    long markRead(UUID conversationId, UUID userId, long seq) {
        ConversationRow c = conversations.find(conversationId).orElseThrow(ConversationAccessService::notFound);
        boolean moved = conversations.advanceReadPosition(c.id(), userId, Math.min(seq, c.lastMessageSeq()));
        long position = conversations.findLastReadSeq(c.id(), userId).orElseThrow(() -> refusal(c, userId));
        if (moved) {
            live.publishAfterCommit(c.workspaceId(), List.of(userId), FrameTypes.READ_UPDATED,
                    Map.of("conversationId", c.id(), "lastReadSeq", position));
        }
        return position;
    }

    private ConversationRow requireVisible(UUID conversationId, UUID userId) {
        ConversationRow c = conversations.find(conversationId).orElseThrow(ConversationAccessService::notFound);
        if (conversations.isMember(c.id(), userId)) {
            return c;
        }
        if (c.isPublicChannel() && workspaces.roleOf(c.workspaceId(), userId).isPresent()) {
            return c;
        }
        throw ConversationAccessService.notFound();
    }

    private RuntimeException refusal(ConversationRow c, UUID userId) {
        if (c.isPublicChannel() && workspaces.roleOf(c.workspaceId(), userId).isPresent()) {
            return new ForbiddenException("Join this channel first");
        }
        return ConversationAccessService.notFound();
    }

    private void requireWorkspaceMember(UUID workspaceId, UUID userId) {
        workspaces.roleOf(workspaceId, userId).orElseThrow(ConversationService::workspaceNotFound);
    }

    private ConversationView view(ConversationRow c, UUID userId) {
        Optional<Long> lastRead = conversations.findLastReadSeq(c.id(), userId);
        UserSummary other = null;
        if (c.kind() == ConversationKind.DM) {
            UUID otherId = c.otherDmUser(userId);
            other = users.findByIds(List.of(otherId)).get(otherId);
        }
        return new ConversationView(c.id(), c.workspaceId(), c.kind(), c.name(), c.isPrivate(), c.isDefault(),
                c.archivedAt() != null, lastRead.isPresent(), c.lastMessageSeq(), lastRead.orElse(null), other, null, null);
    }

    static NotFoundException workspaceNotFound() {
        return new NotFoundException("Workspace not found");
    }
}
