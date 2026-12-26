package com.teamchat.platform.demo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.teamchat.platform.common.security.LinkTokens;
import com.teamchat.platform.common.web.ConflictException;
import com.teamchat.platform.common.web.ForbiddenException;
import com.teamchat.platform.common.web.NotFoundException;
import com.teamchat.platform.conversation.api.ConversationAccess;
import com.teamchat.platform.conversation.api.ConversationSetup;
import com.teamchat.platform.demo.DemoRepository.DemoEvent;
import com.teamchat.platform.demo.DemoRepository.DemoRow;
import com.teamchat.platform.demo.DemoScript.Line;
import com.teamchat.platform.demo.DemoScript.Person;
import com.teamchat.platform.demo.DemoScript.Place;
import com.teamchat.platform.identity.api.DemoAccounts;
import com.teamchat.platform.messaging.api.ScriptedMessages;
import com.teamchat.platform.messaging.api.ScriptedMessages.PastMessage;
import com.teamchat.platform.workspace.api.DemoWorkspaces;
import com.teamchat.platform.workspace.api.WorkspaceMembership;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Demos (PRD 3.10, ARCHITECTURE §19): starting one, joining it from a second browser, and planning what
 * the sample teammates answer. {@link DemoActivity} then does it, and {@link DemoCleanUp} deletes demos
 * whose time is up.
 */
@Service
class DemoService {

    static final Duration LIFETIME = Duration.ofHours(24);
    static final int MAX_ANSWERS = 30;

    /** From the visitor's message to the answer. The teammate is typing for the last part of it. */
    static final Duration ANSWER_AFTER = Duration.ofSeconds(4);
    static final Duration TYPING_FOR = Duration.ofSeconds(3);

    /** A demo, as told to someone in it. {@code visitor}: they started it, and can invite a second browser. */
    record DemoView(UUID workspaceId, Instant endsAt, boolean visitor) {
    }

    /** Which account this browser is to be signed in with. */
    record Entry(UUID userId, DemoView demo) {
    }

    /** The token is returned only here, once. The database keeps only its hash. */
    record JoinLink(String token, String teammate) {
    }

    private final DemoRepository demos;
    private final DemoAccounts accounts;
    private final DemoWorkspaces workspaces;
    private final WorkspaceMembership membership;
    private final ConversationSetup setup;
    private final ConversationAccess conversations;
    private final ScriptedMessages messages;
    private final Clock clock;
    private final long maxAtOnce;

    DemoService(DemoRepository demos, DemoAccounts accounts, DemoWorkspaces workspaces, WorkspaceMembership membership,
                ConversationSetup setup, ConversationAccess conversations, ScriptedMessages messages, Clock clock,
                @Value("${chat.demo.max-at-once:200}") long maxAtOnce) {
        this.demos = demos;
        this.accounts = accounts;
        this.workspaces = workspaces;
        this.membership = membership;
        this.setup = setup;
        this.conversations = conversations;
        this.messages = messages;
        this.clock = clock;
        this.maxAtOnce = maxAtOnce;
    }

    /**
     * Creates a visitor's whole sample workspace, all of it or nothing.
     *
     * <p>The limit is checked twice. The first check saves the work when there is no room anyway. The
     * second one counts: it runs under a lock, so of several visitors who start at the same moment only as
     * many get through as there is room for. The lock comes last, so that they wait for each other only
     * for the few statements after it.
     */
    @Transactional
    Entry start() {
        requireRoom();
        Instant now = clock.instant();
        Map<Person, UUID> people = new EnumMap<>(Person.class);
        for (Person person : Person.values()) {
            people.put(person, accounts.create(person.displayName));
        }
        UUID visitor = people.get(Person.VISITOR);
        UUID workspaceId = workspaces.create(visitor, DemoScript.WORKSPACE_NAME);
        for (Person teammate : Person.TEAMMATES) {
            workspaces.addMember(workspaceId, people.get(teammate));
        }
        Map<Place, UUID> places = createPlaces(workspaceId, people);
        writeHistory(people, places, now);

        demos.lockStarting();
        requireRoom();
        Instant endsAt = now.plus(LIFETIME);
        demos.insert(workspaceId, endsAt);
        people.forEach((person, userId) -> demos.insertPerson(workspaceId, person, userId));
        for (Line line : DemoScript.OPENING) {
            plan(workspaceId, places.get(line.where()), people.get(line.who()), now.plus(line.after()), line.text());
        }
        return new Entry(visitor, new DemoView(workspaceId, endsAt, true));
    }

    private void requireRoom() {
        if (demos.count() >= maxAtOnce) {
            throw new ConflictException("Too many people are trying the demo right now. Please come back later");
        }
    }

    private Map<Place, UUID> createPlaces(UUID workspaceId, Map<Person, UUID> people) {
        UUID visitor = people.get(Person.VISITOR);
        UUID launch = setup.createChannel(workspaceId, visitor, DemoScript.LAUNCH_CHANNEL, false);
        UUID birthday = setup.createChannel(workspaceId, visitor, DemoScript.BIRTHDAY_CHANNEL, true);
        for (Person teammate : Person.TEAMMATES) {
            setup.addMember(launch, visitor, people.get(teammate));
            if (teammate != Person.ARJUN) {
                setup.addMember(birthday, visitor, people.get(teammate));
            }
        }
        return Map.of(
                Place.GENERAL, setup.generalChannel(workspaceId),
                Place.LAUNCH, launch,
                Place.BIRTHDAY, birthday,
                Place.DIRECT, setup.openDm(workspaceId, visitor, people.get(Person.MEERA)));
    }

    /** The visitor has read everything but the last messages in one channel, and the direct message. */
    private void writeHistory(Map<Person, UUID> people, Map<Place, UUID> places, Instant now) {
        for (Place place : Place.values()) {
            List<PastMessage> history = DemoScript.HISTORY.stream()
                    .filter(line -> line.where() == place)
                    .map(line -> new PastMessage(people.get(line.who()), now.plus(line.after()), line.text()))
                    .toList();
            long last = messages.importHistory(places.get(place), history);
            long read = switch (place) {
                case GENERAL, BIRTHDAY -> last;
                case LAUNCH -> last - DemoScript.UNREAD_IN_LAUNCH;
                case DIRECT -> 0;
            };
            conversations.markReadUpTo(places.get(place), people.get(Person.VISITOR), read);
        }
    }

    /** The demo this person is in. Empty if they are in none, or if the visitor has removed them from it. */
    @Transactional(readOnly = true)
    Optional<DemoView> find(UUID userId) {
        return demos.findOf(userId)
                .filter(demo -> membership.roleOf(demo.workspaceId(), userId).isPresent())
                .map(demo -> view(demo, isVisitor(demo, userId)));
    }

    /**
     * Creates the link that lets a second browser join as a teammate. It works until the demo ends, any
     * number of times, or until the visitor creates another one.
     */
    @Transactional
    JoinLink createJoinLink(UUID userId) {
        DemoRow demo = demos.lockOf(userId).orElseThrow(() -> new NotFoundException("This demo has ended"));
        if (!isVisitor(demo, userId)) {
            throw new ForbiddenException("Only the person who started the demo can do this");
        }
        Person teammate = secondBrowser(demo).orElseThrow(
                () -> new ConflictException("There is nobody left to join as: all teammates were removed"));
        String token = LinkTokens.newToken();
        demos.setJoinToken(demo.workspaceId(), LinkTokens.hash(token));
        return new JoinLink(token, teammate.displayName);
    }

    /** From now on two people are chatting, so the teammates say nothing more by themselves. */
    @Transactional
    Entry join(String token) {
        Instant now = clock.instant();
        // Unknown, replaced and ended all look the same from outside.
        DemoRow demo = demos.lockByJoinToken(LinkTokens.hash(token), now).orElseThrow(DemoService::invalidLink);
        Person teammate = secondBrowser(demo).orElseThrow(DemoService::invalidLink);
        demos.setJoined(demo.workspaceId(), now);
        demos.deleteEventsOf(demo.workspaceId());
        return new Entry(demos.people(demo.workspaceId()).get(teammate), view(demo, false));
    }

    /** The first teammate the visitor hasn't removed. */
    private Optional<Person> secondBrowser(DemoRow demo) {
        Map<Person, UUID> people = demos.people(demo.workspaceId());
        return Person.TEAMMATES.stream()
                .filter(teammate -> membership.roleOf(demo.workspaceId(), people.get(teammate)).isPresent())
                .findFirst();
    }

    /**
     * Plans a teammate's answer to a message in a demo, if a teammate can read it. Several messages in a
     * row get one answer, and after {@link #MAX_ANSWERS} there are no more. (The sender is the visitor: a
     * teammate's account is only in use once the script is over.)
     *
     * <p>The lock on the demo's row makes the messages of one demo take turns here, so the counter and
     * "is an answer planned already?" are right even if two of them arrive at once.
     */
    @Transactional
    void answer(UUID senderId, UUID conversationId) {
        DemoRow demo = demos.lockOf(senderId).orElse(null);
        if (demo == null || demo.scriptOver() || demo.answers() >= MAX_ANSWERS) {
            return;
        }
        Instant answerAt = clock.instant().plus(ANSWER_AFTER);
        if (demos.hasMessageDueBy(demo.workspaceId(), conversationId, answerAt)) {
            return;
        }
        Collection<UUID> readers = conversations.memberIds(conversationId);
        Map<Person, UUID> people = demos.people(demo.workspaceId());
        List<UUID> teammates = Person.TEAMMATES.stream().map(people::get).filter(readers::contains).toList();
        if (teammates.isEmpty()) {
            return;
        }
        UUID teammate = teammates.get(demo.answers() % teammates.size());
        plan(demo.workspaceId(), conversationId, teammate, answerAt, DemoScript.answer(demo.answers()));
        demos.countAnswer(demo.workspaceId());
    }

    /** The teammate posts this text at that time, after typing for a while. */
    private void plan(UUID workspaceId, UUID conversationId, UUID teammate, Instant at, String text) {
        demos.insertEvent(new DemoEvent(UUID.randomUUID(), workspaceId, at.minus(TYPING_FOR), teammate, conversationId, null));
        demos.insertEvent(new DemoEvent(UUID.randomUUID(), workspaceId, at, teammate, conversationId, text));
    }

    private boolean isVisitor(DemoRow demo, UUID userId) {
        return userId.equals(demos.people(demo.workspaceId()).get(Person.VISITOR));
    }

    private static DemoView view(DemoRow demo, boolean visitor) {
        return new DemoView(demo.workspaceId(), demo.endsAt(), visitor);
    }

    private static NotFoundException invalidLink() {
        return new NotFoundException("This link is invalid, or the demo has ended");
    }
}
