package io.xlite.daemon.app.net.xrouter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;
import io.xlite.daemon.app.util.XRouterConfiguration;

import org.junit.jupiter.api.Test;

import java.util.OptionalDouble;

/**
 * The fee resolution follows the service node's own schedule, so two nodes can charge differently
 * for the same call and neither is assumed. The precedence is the node's own ({@code
 * XRouterSettings::commandFee}): for {@code xrService} a plugin's declared fee wins, else {@code
 * Main.fee}; for a chain command {@code Main.fee}, then {@code <command>.fee}, then {@code
 * <service>.fee}, then {@code <service>::<command>.fee}.
 *
 * <p>These assertions are on the parsed schedule alone: a paid command would reach the Blocknet
 * wallet, which only exists when Blocknet is the active coin, so that path is not exercised here.
 */
class XRouterFeeUtilsTest {

    private static BlocknetPeer peerWith(XRouterConfiguration config) {
        BlocknetPeer peer = mock(BlocknetPeer.class);
        when(peer.getxRouterConfiguration()).thenReturn(config);
        return peer;
    }

    private static BlocknetPeer peerWithPlugins(String config, String pluginName, String plugin) {
        BlocknetPeer peer = peerWith(parsed(config));
        XRouterConfiguration.XRouterPluginConfiguration pluginConfig =
                new XRouterConfiguration.XRouterPluginConfiguration(pluginName, plugin);
        pluginConfig.parsePluginConfig();
        when(peer.getPluginConfig(pluginName)).thenReturn(pluginConfig);
        return peer;
    }

    private static XRouterConfiguration parsed(String config) {
        XRouterConfiguration parsed = new XRouterConfiguration(config);
        parsed.parseConfig();
        return parsed;
    }

    private static double feeFor(String config, String command, String service) {
        XRouterConfiguration parsed = parsed(config);
        return XRouterFeeUtils.resolveFee(peerWith(parsed), parsed, command, service);
    }

    @Test
    void aCommandWithNoSectionAndNoMainFeeIsFree() {
        assertEquals(
                0.0,
                feeFor("[Main]\nhost=sn.example.org\n", "xrGetBlockCount", "BLOCK"),
                "a node that declares no fee charges nothing");
    }

    @Test
    void aCommandSectionSetsItsOwnFee() {
        assertEquals(
                0.001,
                feeFor(
                        "[Main]\nhost=sn.example.org\n\n[xrGetBlockCount]\nfee=0.001\n",
                        "xrGetBlockCount",
                        "BLOCK"),
                "the command section's fee is used");
    }

    @Test
    void theServiceSectionOverridesTheCommandSection() {
        assertEquals(
                0.01,
                feeFor(
                        """
                        [Main]
                        host=sn.example.org

                        [xrGetBlockCount]
                        fee=0.001

                        [BLOCK]
                        fee=0.01
                        """,
                        "xrGetBlockCount",
                        "BLOCK"),
                "the coin section outranks the bare command section");
    }

    @Test
    void theServiceQualifiedSectionWinsOverAll() {
        assertEquals(
                0.05,
                feeFor(
                        """
                        [Main]
                        host=sn.example.org

                        [xrGetBlockCount]
                        fee=0.001

                        [BLOCK]
                        fee=0.01

                        [BLOCK::xrGetBlockCount]
                        fee=0.05
                        """,
                        "xrGetBlockCount",
                        "BLOCK"),
                "the fully qualified section is the most specific");
    }

    @Test
    void mainFeeAppliesWhenNoCommandSectionExists() {
        assertEquals(
                0.02,
                feeFor("[Main]\nhost=sn.example.org\nfee=0.02\n", "xrGetBlockCount", "BLOCK"),
                "the main fee is the fallback");
    }

    @Test
    void aPluginDeclaredFeeWinsForAServiceCall() {
        BlocknetPeer peer =
                peerWithPlugins("[Main]\nhost=sn.example.org\nfee=0.02\n", "adapter", "fee=0.5\n");
        XRouterConfiguration config = peer.getxRouterConfiguration();

        assertEquals(
                0.5,
                XRouterFeeUtils.resolveFee(peer, config, "xrService", "adapter"),
                "the plugin's own fee outranks the main fee");
    }

    @Test
    void aPluginWithoutItsOwnFeeFallsBackToMainFee() {
        BlocknetPeer peer =
                peerWithPlugins(
                        "[Main]\nhost=sn.example.org\nfee=0.02\n",
                        "adapter",
                        "parameters=string\n");
        XRouterConfiguration config = peer.getxRouterConfiguration();

        assertEquals(
                0.02,
                XRouterFeeUtils.resolveFee(peer, config, "xrService", "adapter"),
                "a plugin that declares no fee is charged the main fee");
    }

    @Test
    void aZeroFeeEntryIsFreeNotMissing() {
        assertEquals(
                "nohash;nofee",
                XRouterFeeUtils.getXRouterFeeTx(
                        peerWith(
                                parsed(
                                        """
                                        [Main]
                                        host=sn.example.org

                                        [xrGetBlockCount]
                                        fee=0
                                        """)),
                        "xrGetBlockCount",
                        "BLOCK"),
                "a declared fee of zero is free, not a missing entry");
    }

    @Test
    void aMissingCommandEntryIsFree() {
        assertEquals(
                "nohash;nofee",
                XRouterFeeUtils.getXRouterFeeTx(
                        peerWith(parsed("[Main]\nhost=sn.example.org\n")), "xrService", "adapter"),
                "a command with no entry is free");
    }

    @Test
    void aPeerWithoutConfigIsRefused() {
        assertThrows(
                NullPointerException.class,
                () -> XRouterFeeUtils.getXRouterFeeTx(peerWith(null), "xrGetBlockCount", "BLOCK"));
    }

    @Test
    void aPluginWithoutAFeeIsEmpty() {
        XRouterConfiguration.XRouterPluginConfiguration plugin =
                new XRouterConfiguration.XRouterPluginConfiguration(
                        "adapter", "parameters=string\n");
        plugin.parsePluginConfig();

        assertEquals(
                OptionalDouble.empty(), plugin.declaredFee(), "a plugin with no fee declares none");
    }

    @Test
    void aPluginWithAnUnparseableFeeIsEmptyNotZero() {
        XRouterConfiguration.XRouterPluginConfiguration plugin =
                new XRouterConfiguration.XRouterPluginConfiguration("adapter", "fee=abc\n");
        plugin.parsePluginConfig();

        assertEquals(
                OptionalDouble.empty(),
                plugin.declaredFee(),
                "an unparseable fee is no fee, not a zero one");
    }
}
