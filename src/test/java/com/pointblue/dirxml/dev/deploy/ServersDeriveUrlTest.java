package com.pointblue.dirxml.dev.deploy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.Test;

/**
 * A server's LDAPS URL from its objects: the IP from the server object's TCP {@code networkAddress}
 * ({@code 9#<port><ip>}, bytes) and the port from its LDAP Server object.
 */
public class ServersDeriveUrlTest {

    private static final String SRV = "cn=srv2,ou=servers,o=system";

    /** {@code 9#} + NCP port 1524 (05 F4) + 192.168.231.201: every address byte above 127. */
    private static final byte[] ADDRESS = {'9', '#', 0x05, (byte) 0xF4, (byte) 192, (byte) 168, (byte) 231, (byte) 201};

    private static FakeVault vault(byte[] networkAddress) {
        FakeVault v = new FakeVault();
        Vault.Entry srv = new Vault.Entry(SRV);
        srv.attrs.put("objectClass", List.of("ncpServer".getBytes(StandardCharsets.UTF_8)));
        srv.attrs.put("networkAddress", List.of(networkAddress));
        v.seed(srv);
        Vault.Entry ls = new Vault.Entry("cn=LDAP Server - srv2,ou=servers,o=system");
        ls.attrs.put("objectClass", List.of("ldapServer".getBytes(StandardCharsets.UTF_8)));
        ls.attrs.put("ldapHostServer", List.of(SRV.getBytes(StandardCharsets.UTF_8)));
        ls.attrs.put("ldapInterfaces", List.of("ldap://:1389".getBytes(StandardCharsets.UTF_8), "ldaps://:1636".getBytes(StandardCharsets.UTF_8)));
        v.seed(ls);
        return v;
    }

    @Test
    public void anAddressWithBytesAbove127IsReadAsIs() {
        assertEquals("ldaps://192.168.231.201:1636", Servers.deriveUrl(vault(ADDRESS), SRV));
    }

    @Test
    public void anAddressThatWasReadAsTextGivesNoUrl() {
        // what a connection that is not told the attribute is binary hands back: U+FFFD for each lost byte
        byte[] mangled = new String(ADDRESS, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8);
        assertNull(Servers.deriveUrl(vault(mangled), SRV));
    }

    @Test
    public void theVaultReadsNetworkAddressAsBytes() {
        assertTrue(Vault.BINARY_ATTRS.stream().anyMatch("networkAddress"::equalsIgnoreCase));
    }
}
