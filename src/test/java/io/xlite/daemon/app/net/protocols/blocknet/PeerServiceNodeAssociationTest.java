package io.xlite.daemon.app.net.protocols.blocknet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.coinconfig.CoinConfigRegistry;
import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.discovery.ServiceNodePing;
import io.xlite.daemon.app.net.protocols.blocknet.messages.ServiceNodeMessage;
import io.xlite.daemon.app.net.xrouter.XRouterPacer;
import io.xlite.daemon.app.testing.CoinFixture;
import io.xlite.daemon.app.testing.Loopback;
import io.xlite.daemon.app.testing.TestHelper;
import io.xlite.daemon.app.util.XRouterConfiguration;

import org.bitcoinj.core.Context;
import org.bitcoinj.core.PeerAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The peer↔ping association: a connection records the service node whose signed ping it delivered.
 *
 * <p>A peer is only a socket address, so the ping is the one thing that names the node behind it.
 * Without this the daemon can discover a node but never reach it over p2p.
 */
class PeerServiceNodeAssociationTest extends TestHelper {

    private BlocknetNetworkParameters params;

    /** A real peer, since the association is peer state. */
    private static final class TestPeer extends BlocknetPeer {
        TestPeer(BlocknetNetworkParameters parameters) {
            super(parameters, new PeerAddress(parameters, Loopback.socket(41412)), null);
        }
    }

    @BeforeEach
    void loadConfiguration() {
        CoinConfigRegistry.loadForTest(
                Map.of(
                        "BLOCK",
                        CoinFixture.coin("BLOCK", "Blocknet")
                                .prefixes(26, 28, 154)
                                .fees(20L, 10_000L)
                                .port(41414)
                                .build()));
        CoinInstance coin = CoinInstance.getInstance(CoinTicker.BLOCKNET);
        assertNotNull(coin, "the configured coin is available");
        char[] password = getPassword().toCharArray();
        try {
            assertNull(coin.init(password, getMnemonic(), false), "the fixture wallet initialises");
        } finally {
            Arrays.fill(password, '\0');
        }
        Context.propagate(new Context(coin.getBlocknetNetworkParameters()));
        params = coin.getBlocknetNetworkParameters();
    }

    @AfterEach
    void release() {
        for (CoinInstance coin : CoinInstance.getCoinInstances()) {
            coin.deinit();
        }
        CoinInstance.getCoinInstances().clear();
        CoinConfigRegistry.resetForTest();
    }

    private TestPeer peer() {
        return new TestPeer(params);
    }

    private static ServiceNodePing ping(String host, int port, String... wallets) {
        return new ServiceNodePing(
                "02bb85fa7309090b0dd1eefc6335b9b73a3e0e16131bab8d73cc2349b1b53ed813",
                50,
                1794133781L,
                host,
                port,
                false,
                List.of(wallets),
                1,
                51);
    }

    @Test
    void aPeerHasNoServiceNodeUntilAPingArrives() {
        assertNull(peer().getServiceNode(), "a fresh peer knows of no service node");
    }

    @Test
    void theFirstPingNamesTheNodeAndLaterOnesDoNotRenameIt() {
        TestPeer peer = peer();

        peer.setServiceNode(ping("sn.test", 55744, "BLOCK"));
        peer.setServiceNode(ping("other.test", 1111, "DOGE"));

        ServiceNodePing recorded = peer.getServiceNode();
        assertNotNull(recorded, "the first ping was recorded");
        assertEquals("sn.test", recorded.host(), "the first host, not the later one");
        assertEquals(55744, recorded.port(), "the first port, not the later one");
        assertTrue(recorded.advertises("BLOCK"), "the first ping's wallet");
        assertFalse(recorded.advertises("DOGE"), "the later ping did not rename the node");
    }

    @Test
    void thePingCarriesTheEndpointsDiscoveryNeeds() {
        ServiceNodePing ping = ping("sn.test", 55744, "BLOCK", "SYS");
        assertTrue(ping.hasXRouterEndpoint(), "the ping advertises an XRouter endpoint");
        assertEquals(List.of("BLOCK", "SYS"), ping.wallets(), "both advertised wallets");
    }

    @Test
    void aServiceNodeMessageKeepsCommandAndPayload() {
        ServiceNodeMessage message = new ServiceNodeMessage(params, "snlp", new byte[] {1, 2, 3});
        assertEquals("snlp", message.getCommand(), "command");
        assertEquals(3, message.getPayload().length, "payload length");
    }

    @Test
    void aConfigReplyRecordsThePluginsTheNodeServes() {
        TestPeer peer = peer();
        org.json.JSONObject plugins = new org.json.JSONObject();
        plugins.put("adapter", "parameters=string,string\nfee=0\n");

        peer.parsePlugins(plugins);

        assertNotNull(
                peer.getPluginConfig("adapter"),
                "the config handshake must record the plugins it just parsed");
        assertEquals(
                2,
                peer.getPluginConfig("adapter").getParamTypes().size(),
                "the adapter's declared parameter types");
        assertEquals(1, peer.getPluginConfigurations().size(), "one plugin was recorded");
    }

    @Test
    void theAdvertisedSpacingAppliesToWalletCommandsAndToAPluginThatDeclaredNone() {
        TestPeer peer = peer();
        peer.setxRouterConfiguration(config("[Main]\nclientrequestlimit=50\n"));
        peer.parsePlugins(plugins("adapter", "parameters=string,string\nfee=0\n"));

        assertEquals(50, peer.xrouterLimitFor(walletKey("xrGetBlockCount")), "wallet commands");
        assertEquals(50, peer.xrouterLimitFor(pluginKey("adapter")), "a plugin that declared none");
    }

    @Test
    void aPluginThatDeclaredItsOwnSpacingKeepsItAndLeavesWalletCommandsOnMain() {
        TestPeer peer = peer();
        peer.setxRouterConfiguration(config("[Main]\nclientrequestlimit=50\n"));
        peer.parsePlugins(plugins("adapter", "parameters=string,string\nclientrequestlimit=200\n"));

        assertEquals(200, peer.xrouterLimitFor(pluginKey("adapter")), "the plugin's own spacing");
        assertEquals(
                50, peer.xrouterLimitFor(walletKey("xrGetBlockHash")), "wallet commands keep main");
    }

    @Test
    void aNodeThatPublishedNoSpacingIsNotPaced() {
        TestPeer peer = peer();
        peer.setxRouterConfiguration(config("[Main]\nwallets=BLOCK\n"));

        assertEquals(
                XRouterConfiguration.UNDECLARED_CLIENT_REQUEST_LIMIT,
                peer.xrouterLimitFor(walletKey("xrGetBlockCount")),
                "a node that published no spacing is left unpaced");
    }

    @Test
    void theConfigRequestUsesTheNodesOwnWindowWhateverItPublished() {
        TestPeer peer = peer();
        peer.setxRouterConfiguration(config("[Main]\nclientrequestlimit=50\n"));

        assertEquals(
                20_000,
                peer.xrouterLimitMillis(new XRouterPacer.Key("xrGetConfig", null)),
                "the node scores a second config request inside 10s as misbehaviour");
    }

    @Test
    void everyPublishedWindowIsSpacedWithMarginBecauseTheNodeMeasuresArrival() {
        TestPeer peer = peer();
        peer.setxRouterConfiguration(config("[Main]\nclientrequestlimit=50\n"));

        assertEquals(
                100,
                peer.xrouterLimitMillis(walletKey("xrGetBlockCount")),
                "spacing at exactly the node's window still lands inside it");
    }

    private static XRouterConfiguration config(String text) {
        XRouterConfiguration config = new XRouterConfiguration(text);
        config.parseConfig();
        return config;
    }

    private static org.json.JSONObject plugins(String name, String body) {
        org.json.JSONObject plugins = new org.json.JSONObject();
        plugins.put(name, body);
        return plugins;
    }

    private static XRouterPacer.Key walletKey(String command) {
        return new XRouterPacer.Key("BLOCK::" + command, null);
    }

    private static XRouterPacer.Key pluginKey(String name) {
        return new XRouterPacer.Key("xrs::" + name, name);
    }
}
