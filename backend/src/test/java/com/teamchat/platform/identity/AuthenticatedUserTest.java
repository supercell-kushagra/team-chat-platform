package com.teamchat.platform.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ObjectInputStream;
import java.util.Base64;
import java.util.UUID;

import com.teamchat.platform.identity.api.AuthenticatedUser;

import org.junit.jupiter.api.Test;

class AuthenticatedUserTest {

    /** As stored in a session before the {@code demo} field existed. */
    private static final String OLD_SESSION = "rO0ABXNyADRjb20udGVhbWNoYXQucGxhdGZvcm0uaWRlbnRpdHkuYXBpLkF1dGhlbnRpY2F0ZWRVc2VyAAAAAAAAAAECAANM"
            + "AAtkaXNwbGF5TmFtZXQAEkxqYXZhL2xhbmcvU3RyaW5nO0wABWVtYWlscQB+AAFMAAJpZHQAEExqYXZhL3V0aWwvVVVJRDt4"
            + "cHQABEFzaGF0ABBhc2hhQGV4YW1wbGUuY29tc3IADmphdmEudXRpbC5VVUlEvJkD95hthS8CAAJKAAxsZWFzdFNpZ0JpdHNK"
            + "AAttb3N0U2lnQml0c3hwtC0AwE/JZP9vlhn/i4ZAEQ==";

    @Test
    void aSessionStoredByAnOlderVersionStillWorks() throws Exception {
        try (var in = new ObjectInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(OLD_SESSION)))) {
            assertThat(in.readObject()).isEqualTo(new AuthenticatedUser(
                    UUID.fromString("6f9619ff-8b86-4011-b42d-00c04fc964ff"), "asha@example.com", "Asha", false));
        }
    }
}
