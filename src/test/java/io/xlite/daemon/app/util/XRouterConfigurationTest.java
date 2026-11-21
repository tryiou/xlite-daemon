package io.xlite.daemon.app.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.List;

class XRouterConfigurationTest {

    private static final String CONFIG =
            """
            [Main]
            host=sn.example.org
            port=42114
            tls=1
            wallets=BLOCK,LTC
            timeout=30
            blocklimit=120
            paymentaddress=sXu5Jxexample

            [xrService]
            fee=0.01

            [xrGetBlockCount]
            fee=0.0001
            """;

    @Test
    void readsTheMainSection() {
        XRouterConfiguration config = new XRouterConfiguration(CONFIG);

        config.parseConfig();

        assertEquals(List.of("BLOCK", "LTC"), config.getSupportedWallets(), "wallets");
        assertEquals(30, config.getTimeout(), "timeout");
        assertEquals(120, config.getBlockLimit(), "block limit");
        assertEquals("sXu5Jxexample", config.getFeeAddress(), "fee address");
        assertEquals("sn.example.org", config.getHost(), "host");
        assertEquals(42114, config.getPort(), "port");
        assertTrue(config.isTls(), "tls");
    }

    @Test
    void readsThePerCommandFees() {
        XRouterConfiguration config = new XRouterConfiguration(CONFIG);

        config.parseConfig();

        assertEquals(0.01, config.commandFee("xrService", "adapter"), "xrService fee");
        assertEquals(0.0001, config.commandFee("xrGetBlockCount", "BLOCK"), "command fee");
    }

    @Test
    void trimsHostAndWalletTokens() {
        XRouterConfiguration config =
                new XRouterConfiguration(
                        "[Main]\nhost= sn.example.org \nwallets=BLOCK, LTC ,\ntimeout=1\n");

        config.parseConfig();

        assertEquals("sn.example.org", config.getHost(), "the host is trimmed");
        assertEquals(
                List.of("BLOCK", "LTC"),
                config.getSupportedWallets(),
                "the wallet tokens are trimmed and the empty one dropped");
    }

    @Test
    void keepsPropertyEscapesInsideASection() {
        XRouterConfiguration config =
                new XRouterConfiguration(
                        "[Main]\nwallets=BLOCK\ntimeout=1\nblocklimit=2\npaymentaddress=a\\tb\n");

        config.parseConfig();

        assertEquals("a\tb", config.getFeeAddress(), "the escape stays literal inside the value");
    }

    @Test
    void leavesTheParsedCollectionsReadOnly() {
        XRouterConfiguration config = new XRouterConfiguration(CONFIG);
        config.parseConfig();

        assertThrows(
                UnsupportedOperationException.class, () -> config.getSupportedWallets().add("BTC"));
    }

    @Test
    void emptyConfigLeavesDefaults() {
        XRouterConfiguration config = new XRouterConfiguration("");

        config.parseConfig();

        assertTrue(config.getSupportedWallets().isEmpty(), "no wallets are declared");
        assertEquals(0.0, config.commandFee("xrGetBlockCount", "BLOCK"), "and no fee is charged");
    }

    @Test
    void readsTheSpacingTheNodePublished() {
        XRouterConfiguration config =
                new XRouterConfiguration(
                        """
                        [Main]
                        host=sn.example.org
                        wallets=BLOCK
                        port=55744
                        timeout=30
                        clientrequestlimit=50
                        """);

        config.parseConfig();

        assertEquals(50, config.getClientRequestLimit(), "the published spacing is read");
    }

    @Test
    void aNodeThatPublishedNoSpacingIsUndeclaredRatherThanZero() {
        XRouterConfiguration config =
                new XRouterConfiguration("[Main]\nwallets=BLOCK\ntimeout=30\n");

        config.parseConfig();

        assertEquals(
                XRouterConfiguration.UNDECLARED_CLIENT_REQUEST_LIMIT,
                config.getClientRequestLimit(),
                "absent must stay distinguishable from a node that published 0");
    }

    @Test
    void aPluginThatDeclaredItsOwnSpacingKeepsIt() {
        XRouterConfiguration.XRouterPluginConfiguration plugin =
                new XRouterConfiguration.XRouterPluginConfiguration(
                        "adapter", "parameters=string,string\nclientrequestlimit=200\n");

        plugin.parsePluginConfig();

        assertEquals(200, plugin.getClientRequestLimit(), "the plugin's own spacing outranks main");
    }

    @Test
    void aPluginThatDeclaredNoSpacingFallsBackToMain() {
        XRouterConfiguration.XRouterPluginConfiguration plugin =
                new XRouterConfiguration.XRouterPluginConfiguration(
                        "adapter", "parameters=string,string\nfee=0\n");

        plugin.parsePluginConfig();

        assertEquals(
                XRouterConfiguration.UNDECLARED_CLIENT_REQUEST_LIMIT,
                plugin.getClientRequestLimit(),
                "the node falls back to [Main] when the plugin file is silent");
    }
}
