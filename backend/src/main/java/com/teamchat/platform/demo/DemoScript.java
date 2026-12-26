package com.teamchat.platform.demo;

import static com.teamchat.platform.demo.DemoScript.Person.ARJUN;
import static com.teamchat.platform.demo.DemoScript.Person.MEERA;
import static com.teamchat.platform.demo.DemoScript.Person.PRIYA;
import static com.teamchat.platform.demo.DemoScript.Place.BIRTHDAY;
import static com.teamchat.platform.demo.DemoScript.Place.DIRECT;
import static com.teamchat.platform.demo.DemoScript.Place.GENERAL;
import static com.teamchat.platform.demo.DemoScript.Place.LAUNCH;

import java.time.Duration;
import java.util.List;

/**
 * Everything the sample team says: a small company the day before it launches Kettle, an app that orders
 * tea for the whole office. Company, app and people are invented.
 */
final class DemoScript {

    static final String WORKSPACE_NAME = "Kettle (sample team)";

    /** The names are stored in {@code demo_person}. */
    enum Person {
        VISITOR("Guest"),
        /** The first choice for a second browser: he isn't in {@link Place#BIRTHDAY}, and can't see it. */
        ARJUN("Arjun"),
        MEERA("Meera"),
        PRIYA("Priya");

        static final List<Person> TEAMMATES = List.of(ARJUN, MEERA, PRIYA);

        final String displayName;

        Person(String displayName) {
            this.displayName = displayName;
        }
    }

    enum Place {
        GENERAL,
        LAUNCH,
        /** A private channel that one teammate must not know about. */
        BIRTHDAY,
        /** The visitor's direct messages with Meera. */
        DIRECT
    }

    static final String LAUNCH_CHANNEL = "launch";
    static final String BIRTHDAY_CHANNEL = "arjun-birthday";

    /** @param after how long after the start of the demo; negative in the history */
    record Line(Duration after, Person who, Place where, String text) {
    }

    /**
     * What was said before the visitor came, in order. All of it within three hours, because the page
     * shows the time of a message but not its date. Nobody says "good morning": it may be evening.
     */
    static final List<Line> HISTORY = List.of(
            ago(168, MEERA, GENERAL, "Hello everyone! One day to go until we launch Kettle 🎉"),
            ago(166, ARJUN, GENERAL, "All tests pass and I slept well. I'm not used to either."),
            ago(163, PRIYA, GENERAL, "The new tea illustrations are in. The steam finally looks like steam."),
            ago(151, MEERA, GENERAL, "Lovely! The checklist for tomorrow is in #launch. Please keep it up to date there."),
            ago(140, MEERA, LAUNCH, """
                    For tomorrow:
                    1. Order page
                    2. Test payment
                    3. Welcome email
                    4. Press the big red button"""),
            ago(138, ARJUN, LAUNCH, "1 is done. It even works when two people order the last samosa at the same moment."),
            ago(131, PRIYA, LAUNCH, "3 is done too. The welcome email now fits on a small phone."),
            ago(122, ARJUN, GENERAL, "चाय पीने कौन चल रहा है? ☕"),
            ago(121, PRIYA, GENERAL, "Me! Two minutes."),
            ago(96, ARJUN, LAUNCH, "2 is done. I bought 40 cups of tea from myself."),
            ago(94, MEERA, LAUNCH, "बहुत बढ़िया! And who is drinking them?"),
            ago(93, ARJUN, LAUNCH, "I was hoping you'd ask."),
            ago(88, PRIYA, BIRTHDAY, "This channel is private, and Arjun isn't in it. He can't even see that it exists."),
            ago(86, MEERA, BIRTHDAY, "Perfect. His birthday is right after the launch. Chocolate cake?"),
            ago(85, PRIYA, BIRTHDAY, "Chocolate. With a candle in the shape of a semicolon."),
            ago(64, MEERA, GENERAL, "Someone new joins our workspace today. Please say hello when they arrive!"),
            ago(47, PRIYA, GENERAL, "Also new: the office plant is now called Earl Grey. Please give him water, not tea."),
            ago(58, MEERA, DIRECT, "Hi, and welcome! I made you the owner of this workspace. So you can create "
                    + "channels, add people to them, and archive them when they're done."),
            ago(38, PRIYA, LAUNCH, "Can someone check the text on the start page? I wrote \"Tea at the push of a button\"."),
            ago(35, MEERA, LAUNCH, "Short, and true. I like it."),
            ago(22, ARJUN, LAUNCH, "The load test is running. So far the server is calmer than I am."));

    /** How many of the last messages in {@link Place#LAUNCH} the visitor hasn't read, to begin with. */
    static final int UNREAD_IN_LAUNCH = 3;

    /** What the team says once the visitor is there. */
    static final List<Line> OPENING = List.of(
            in(5, MEERA, GENERAL, "Welcome! 👋 This is your own sample workspace. Nobody else can see it, and "
                    + "the three of us are only a script. Write something, and one of us will answer."),
            in(14, MEERA, DIRECT, "This is a direct message: only you and I can read it. A number next to a name "
                    + "on the left means there is something you haven't read yet."),
            in(26, ARJUN, LAUNCH, "The load test is done. No errors, and only one cold cup of tea."));

    /** What they answer, in this order: things to try, then small talk. */
    private static final List<String> THINGS_TO_TRY = List.of(
            "Got it! Nobody had to reload the page for that. Now point at your message and choose Edit: "
                    + "the new text appears for everyone at once.",
            "Try Search, at the top left. Looking for \"samosa\" should find something.",
            "Write something here, then quickly open another channel. When the answer comes, a number appears "
                    + "next to this conversation on the left.",
            "Do you want to talk to somebody real? With the link at the top of this page, a second browser can "
                    + "join as one of us.",
            "Turn off your Wi-Fi, write something, and turn it on again a few seconds later. Your message is "
                    + "sent as soon as you're back.",
            "You can also create a channel, under \"Browse channels\". A private one is only visible to the "
                    + "people you add.",
            "Delete a message, and its text is really gone, not just hidden. Search won't find it any more either.",
            "That was everything I know. I'm only a small script, but I'm a good listener.");

    private static final List<String> SMALL_TALK = List.of(
            "Noted!",
            "Sounds good to me.",
            "Ha, fair point.",
            "Let me finish this cup of tea and think about it.",
            "👍",
            "I'll ask Earl Grey. He is a very patient plant.");

    private DemoScript() {
    }

    /** The answer to the visitor's message number {@code n}, from 0. */
    static String answer(int n) {
        return n < THINGS_TO_TRY.size()
                ? THINGS_TO_TRY.get(n)
                : SMALL_TALK.get((n - THINGS_TO_TRY.size()) % SMALL_TALK.size());
    }

    private static Line ago(int minutes, Person who, Place where, String text) {
        return new Line(Duration.ofMinutes(-minutes), who, where, text);
    }

    private static Line in(int seconds, Person who, Place where, String text) {
        return new Line(Duration.ofSeconds(seconds), who, where, text);
    }
}
