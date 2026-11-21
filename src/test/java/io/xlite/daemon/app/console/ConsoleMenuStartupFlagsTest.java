package io.xlite.daemon.app.console;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.net.CoinSelection;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.discovery.DiscoveryService;
import io.xlite.daemon.app.net.xcloud.XCloudTransport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Startup flags are a pre-pass over the whole command line.
 *
 * <p>They used to be handled while walking the wallet actions, so the first {@code --password}
 * ended processing and any flag after it was silently ignored. The pre-pass must consume provider
 * and configuration flags wherever they appear and leave only the wallet actions for the later
 * pass.
 */
class ConsoleMenuStartupFlagsTest {

    @BeforeEach
    void resetTransport() {
        XCloudTransport.useP2p(false);
    }

    @AfterEach
    void resetDiscoveryState() {
        DiscoveryService.getInstance().setFixedProviders(List.of());
        CoinSelection.selectAll();
        XCloudTransport.useP2p(false);
    }

    @Test
    void startupFlagAfterPasswordIsConsumedBeforeWalletActions() {
        ConsoleMenu menu =
                new ConsoleMenu(
                        new String[] {
                            "--password",
                            "test-password",
                            "--blockchain-configuration-files",
                            "/nonexistent/configs"
                        });

        List<String> walletArguments = menu.applyStartupFlags();

        assertEquals(
                List.of("--password", "test-password"),
                walletArguments,
                "the flag and its value must not leak into the wallet actions");
        assertFalse(
                walletArguments.contains("--blockchain-configuration-files"),
                "the flag was never applied");
        assertFalse(
                walletArguments.contains("/nonexistent/configs"),
                "the flag value was never applied");
    }

    @Test
    void startupFlagBeforePasswordIsHandledTheSameWay() {
        ConsoleMenu menu =
                new ConsoleMenu(
                        new String[] {
                            "--blockchain-configuration-files",
                            "/nonexistent/configs",
                            "--password",
                            "test-password"
                        });

        assertEquals(
                List.of("--password", "test-password"),
                menu.applyStartupFlags(),
                "the flag is consumed and the wallet arguments are left alone");
    }

    @Test
    void providerAndCoinFlagsAreConsumedAndApplied() {
        ConsoleMenu menu =
                new ConsoleMenu(
                        new String[] {
                            "--provider",
                            "127.0.0.1:55744",
                            "--provider",
                            "http://127.0.0.1:55745/",
                            "--coins",
                            "BLOCK",
                            "--password",
                            "test-password"
                        });

        List<String> walletArguments = menu.applyStartupFlags();

        assertEquals(
                List.of("--password", "test-password"),
                walletArguments,
                "the coin flags are consumed, nothing is passed on");
        assertTrue(
                DiscoveryService.getInstance().hasFixedProviders(),
                "the provider flag was applied");
        assertEquals(
                2,
                DiscoveryService.getInstance().providersFor("BLOCK").size(),
                "both provider URLs are recorded");
        assertTrue(CoinSelection.isSelected(CoinTicker.BLOCKNET), "the coins flag selects BLOCK");
        assertFalse(
                CoinSelection.isSelected(CoinTicker.BITCOIN), "and leaves the other coins alone");
    }

    @Test
    void discoveryFlagsAreConsumedBeforeWalletActions() {
        ConsoleMenu menu =
                new ConsoleMenu(
                        new String[] {
                            "--addnode",
                            "127.0.0.1:41412",
                            "--noseed",
                            "--password",
                            "test-password"
                        });

        assertEquals(
                List.of("--password", "test-password"),
                menu.applyStartupFlags(),
                "the discovery flags are consumed alongside the provider ones");
    }

    @Test
    void theP2pFlagIsConsumedAndSelectsTheP2pTransport() {
        ConsoleMenu menu =
                new ConsoleMenu(new String[] {"--xcloud-p2p", "--password", "test-password"});

        List<String> walletArguments = menu.applyStartupFlags();

        assertEquals(
                List.of("--password", "test-password"),
                walletArguments,
                "the p2p flag is consumed");
        assertTrue(XCloudTransport.isP2p(), "the flag must reach the transport");
    }
}
