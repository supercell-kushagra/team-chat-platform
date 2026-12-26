package com.teamchat.platform.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ClientAddressTest {

    @Test
    void anIpv6NetworkCountsAsOneAddress() {
        String network = ClientAddress.network("2001:db8:1:2::1");
        assertThat(ClientAddress.network("2001:db8:1:2:ffff:ffff:ffff:ffff")).isEqualTo(network);
        assertThat(ClientAddress.network("2001:db8:1:3::1")).isNotEqualTo(network);
    }

    @Test
    void ipv4AddressesCountOneByOneHoweverWritten() {
        assertThat(ClientAddress.network("203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(ClientAddress.network("::ffff:203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(ClientAddress.network("203.0.113.8")).isNotEqualTo("203.0.113.7");
    }

    @Test
    void nonsenseIsStillLimitedAsItself() {
        assertThat(ClientAddress.network("not:an:address")).isEqualTo("not:an:address");
        assertThat(ClientAddress.network(null)).isEqualTo("null");
    }
}
