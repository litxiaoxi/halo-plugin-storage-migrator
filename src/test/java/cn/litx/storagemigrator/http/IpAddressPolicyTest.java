package cn.litx.storagemigrator.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import org.junit.jupiter.api.Test;

class IpAddressPolicyTest {

    private static InetAddress address(String literal) throws Exception {
        return InetAddress.getByName(literal);
    }

    @Test
    void rejectsForbiddenRangesByDefault() throws Exception {
        assertThat(IpAddressPolicy.isForbidden(address("127.0.0.1"), false)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("10.1.2.3"), false)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("172.16.0.5"), false)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("192.168.1.10"), false)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("169.254.169.254"), false)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("0.0.0.0"), false)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("224.0.0.1"), false)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("::1"), false)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("fc00::1"), false)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("fe80::1"), false)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("::ffff:10.0.0.1"), false)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("100.64.0.1"), false)).isTrue();
    }

    @Test
    void allowsPublicAddresses() throws Exception {
        assertThat(IpAddressPolicy.isForbidden(address("93.184.216.34"), false)).isFalse();
        assertThat(IpAddressPolicy.isForbidden(address("2606:2800:220:1:248:1893:25c8:1946"), false))
            .isFalse();
    }

    @Test
    void siteOriginExceptionAllowsLoopbackAndPrivate() throws Exception {
        assertThat(IpAddressPolicy.isForbidden(address("127.0.0.1"), true)).isFalse();
        assertThat(IpAddressPolicy.isForbidden(address("192.168.1.10"), true)).isFalse();
        // Link-local / metadata stays forbidden even for the site origin.
        assertThat(IpAddressPolicy.isForbidden(address("169.254.169.254"), true)).isTrue();
        assertThat(IpAddressPolicy.isForbidden(address("0.0.0.0"), true)).isTrue();
    }
}
