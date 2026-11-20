package io.xlite.daemon.app.net.xrouter;

import com.google.common.base.Preconditions;
import com.subgraph.orchid.encoders.Hex;

import io.xlite.daemon.app.coinconfig.CoinConfigRegistry;
import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTickerUtils;
import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;
import io.xlite.daemon.app.util.Sats;
import io.xlite.daemon.app.util.XRouterConfiguration;
import io.xlite.daemon.app.wallet.WalletHelper;

import org.bitcoinj.core.Coin;
import org.bitcoinj.core.LegacyAddress;
import org.bitcoinj.core.NetworkParameters;
import org.bitcoinj.core.Transaction;
import org.bitcoinj.core.TransactionOutput;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.logging.LogManager;
import java.util.logging.Logger;

public final class XRouterFeeUtils {
    private XRouterFeeUtils() {}

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    /** Change above this many whole coins is split into three outputs. */
    private static final double CHANGE_SPLIT_THRESHOLD = 0.06;

    /** The fee transaction for one command, or {@code nohash;nofee} when the command is free. */
    public static String getXRouterFeeTx(
            BlocknetPeer blocknetPeer, String xRouterCommand, String service) {
        XRouterConfiguration xRouterConfig = blocknetPeer.getxRouterConfiguration();
        Preconditions.checkNotNull(xRouterConfig, "XRouter config was not received yet!");

        double configuredFee = resolveFee(blocknetPeer, xRouterConfig, xRouterCommand, service);
        if (configuredFee <= 0) {
            return "nohash;nofee";
        }

        CoinInstance blocknetCoin =
                CoinInstance.getInstance(CoinInstance.getActiveBlocknetNetwork());
        WalletHelper blocknetWalletHelper = blocknetCoin.getWalletHelper();
        NetworkParameters params = blocknetCoin.getNetworkParameters();

        // All XRouter fees settle in the active Blocknet network coin: convert with its own
        // BCF COIN factor, never a hardcoded constant.
        long feeCoinUnit =
                CoinConfigRegistry.get(CoinTickerUtils.tickerToString(blocknetCoin.getTicker()))
                        .coinFactor();
        Coin xRouterFeeAmt = Coin.valueOf(Sats.fromWholeCoins(configuredFee, feeCoinUnit));
        if (xRouterFeeAmt.value == 0) {
            return "nohash;nofee";
        }

        long networkFeeSats =
                Math.max(
                        WalletHelper.getFeePerByte(blocknetCoin.getNetworkParameters())
                                * (192 + 34),
                        WalletHelper.getMinTxFee(blocknetCoin.getNetworkParameters()));
        double networkFee = Sats.toWholeCoins(networkFeeSats, feeCoinUnit);
        double totalAvailable = blocknetWalletHelper.getSpendBalance(configuredFee + networkFee);

        FeeContext context =
                new FeeContext(
                        params,
                        blocknetWalletHelper,
                        xRouterConfig,
                        feeCoinUnit,
                        xRouterFeeAmt,
                        networkFeeSats,
                        totalAvailable - networkFee - configuredFee,
                        totalAvailable);
        Transaction xRouterFeeTx = buildFeeTransaction(context);

        String feetx =
                new String(Hex.encode(xRouterFeeTx.bitcoinSerialize()), StandardCharsets.UTF_8);
        LOGGER.finer("[xrouter-fee-utils] XRouter fee transaction string representation:");
        LOGGER.finer(() -> xRouterFeeTx.toString());
        LOGGER.finer(() -> "[xrouter-fee-utils] DEBUG: Feetx: " + feetx);
        return feetx;
    }

    /**
     * The fee the peer charges for one command, resolved exactly the way the node resolves it: a
     * plugin's own {@code fee} wins for {@code xrService}; otherwise {@code Main.fee}, then {@code
     * <command>.fee}, then {@code <service>.fee}, then {@code <service>::<command>.fee}. Each
     * service node sets its own schedule, so nothing here is assumed — every value comes from the
     * config that node sent.
     */
    static double resolveFee(
            BlocknetPeer blocknetPeer,
            XRouterConfiguration xRouterConfig,
            String command,
            String service) {
        if ("xrService".equals(command)) {
            XRouterConfiguration.XRouterPluginConfiguration plugin =
                    service == null ? null : blocknetPeer.getPluginConfig(service);
            OptionalDouble declared =
                    plugin == null ? OptionalDouble.empty() : plugin.declaredFee();
            return declared.orElseGet(xRouterConfig::mainFee);
        }
        return xRouterConfig.commandFee(command, service);
    }

    /** Everything the fee transaction is assembled from. */
    private record FeeContext(
            NetworkParameters params,
            WalletHelper wallet,
            XRouterConfiguration config,
            long coinUnit,
            Coin feeAmount,
            long networkFeeSats,
            double changeAmount,
            double totalAvailable) {}

    private static Transaction buildFeeTransaction(FeeContext context) {
        LegacyAddress xRouterPaymentAddress =
                LegacyAddress.fromBase58(context.params(), context.config().getFeeAddress());

        List<TransactionOutput> outputs = new ArrayList<>();
        outputs.add(
                new TransactionOutput(
                        context.params(), null, context.feeAmount(), xRouterPaymentAddress));
        addChangeOutputs(outputs, context);

        Transaction xRouterFeeTx =
                context.wallet()
                        .createRawTransactionWithAllUTXOs(outputs, context.totalAvailable());
        if (xRouterFeeTx == null) {
            // The builder reports failure by returning null, and it does so for a coin whose
            // transactions need an nTime this path cannot supply. Left unchecked that is a
            // NullPointerException here; naming it keeps the cause visible to whoever is wiring
            // XRouter fees up.
            throw new IllegalStateException(
                    "cannot build the XRouter fee transaction: the builder returned no "
                            + "transaction, meaning it could not select inputs to cover the fee "
                            + "or could not sign them. The reason is logged as a warning above.");
        }
        return xRouterFeeTx;
    }

    private static void addChangeOutputs(List<TransactionOutput> outputs, FeeContext context) {
        if (context.changeAmount() > CHANGE_SPLIT_THRESHOLD) {
            Coin third =
                    Coin.valueOf(
                            Sats.fromWholeCoins(context.changeAmount() / 3, context.coinUnit()));
            TransactionOutput thirdOutput =
                    new TransactionOutput(
                            context.params(), null, third, context.wallet().getChangeAddress());
            for (int i = 0; i < 3; i++) {
                outputs.add(thirdOutput);
            }
            return;
        }
        Coin change =
                Coin.valueOf(Sats.fromWholeCoins(context.totalAvailable(), context.coinUnit()))
                        .minus(Coin.valueOf(context.networkFeeSats()))
                        .minus(context.feeAmount());
        outputs.add(
                new TransactionOutput(
                        context.params(), null, change, context.wallet().getChangeAddress()));
    }
}
