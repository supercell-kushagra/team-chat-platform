package com.teamchat.platform.realtime.api;

/** The {@code type} of each server-to-client frame. Recorded with the frame formats in the handbook. */
public final class FrameTypes {

    /**
     * Sent once, as soon as the connection is registered. Only from then on is every event for this
     * user delivered to it, so the client must not fetch catch-up before this frame. Fetching on the
     * socket's "open" instead races: the snapshot could be taken before registration, and an event
     * committed in between would be missed both ways.
     */
    public static final String READY = "ready";

    /** A message was sent, edited or deleted. {@code data} is the message, with its change number. */
    public static final String MESSAGE = "message";

    /** The receiving user was removed from the workspace. The client leaves it. */
    public static final String WORKSPACE_REMOVED = "workspace.removed";

    /**
     * This instance lost its Redis subscription and has it back. Events published meanwhile are
     * gone, so the client catches up from PostgreSQL, as after a reconnect.
     */
    public static final String RESYNC = "resync";

    private FrameTypes() {
    }
}
