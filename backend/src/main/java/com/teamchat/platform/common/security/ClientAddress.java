package com.teamchat.platform.common.security;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;

/** Subjects for the limits on people who aren't signed in yet. */
public final class ClientAddress {

    private ClientAddress() {
    }

    /**
     * What counts as one address. For IPv6 that is the first 64 bits: a home connection or a rented
     * server gets a whole /64, so counting single addresses would let one machine use a new one for
     * every attempt.
     */
    public static String network(String address) {
        if (address == null || !address.contains(":")) {
            return String.valueOf(address);
        }
        try {
            // With a colon in it this is only ever parsed, never looked up in DNS.
            InetAddress parsed = InetAddress.getByName(address);
            return parsed instanceof Inet6Address
                    ? HexFormat.of().formatHex(Arrays.copyOf(parsed.getAddress(), 8)) + "/64"
                    : parsed.getHostAddress(); // an IPv4 address written as IPv6
        } catch (UnknownHostException e) {
            return address;
        }
    }

    /** Hashed, so that no email or IP addresses are stored in Redis. */
    public static String subject(String... parts) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(String.join("|", parts).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java platform has SHA-256
        }
    }
}
