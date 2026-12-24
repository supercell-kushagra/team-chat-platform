package com.teamchat.platform.conversation.api;

/** The numbers given to a new message: its display position and its change number (ARCHITECTURE §5). */
public record MessageNumbers(long seq, long changeSeq) {
}
