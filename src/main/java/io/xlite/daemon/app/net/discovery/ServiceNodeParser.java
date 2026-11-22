package io.xlite.daemon.app.net.discovery;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.subgraph.orchid.encoders.Hex;

import io.xlite.daemon.app.util.XRouterConfiguration;

import org.bitcoinj.core.ECKey;
import org.bitcoinj.core.Sha256Hash;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * Parses the service-node {@code snr}/{@code snp}/{@code snlp} payloads.
 *
 * <p>The ping is signed by the service node's own key. Discovery accepts only a ping whose outer
 * signature recovers the outer public key, so an unauthenticated peer cannot inject a node record.
 */
public final class ServiceNodeParser {

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private static final int HASH_LENGTH = 32;
    private static final int CPUBKEY_LENGTH = 33;
    private static final int PAYMENT_ADDRESS_LENGTH = 20;
    private static final int COLLATERAL_ENTRY_LENGTH = HASH_LENGTH + 4;

    /** Consensus cap on collateral UTXOs per service node ({@code snMaxCollateralCount}). */
    private static final int MAX_COLLATERAL = 10;

    private ServiceNodeParser() {}

    /** Parses and verifies one ping. Throws when the payload is truncated or unsigned. */
    public static ServiceNodePing parse(byte[] payload) {
        Reader reader = new Reader(payload);

        byte[] outerPubkey = reader.readCompressedPubKey();
        reader.readUint32();
        reader.readBytes(HASH_LENGTH);
        long pingTime = reader.readUint32();
        String configJson = reader.readVarString();

        byte[] innerPubkey = reader.readCompressedPubKey();
        int tier = reader.readUint8();
        reader.readBytes(PAYMENT_ADDRESS_LENGTH);
        long collateralCount = reader.readVarInt();
        if (collateralCount > MAX_COLLATERAL) {
            throw new IllegalArgumentException(
                    "collateral count " + collateralCount + " too large");
        }
        reader.readBytes((int) collateralCount * COLLATERAL_ENTRY_LENGTH);
        reader.readInt32();
        reader.readBytes(HASH_LENGTH);
        reader.readVarBytes();

        int signedLength = reader.position();
        byte[] signature = reader.readVarBytes();

        if (!Arrays.equals(outerPubkey, innerPubkey)) {
            throw new IllegalArgumentException("ping public keys do not match");
        }
        if (!verify(payload, signedLength, outerPubkey, signature)) {
            throw new IllegalArgumentException("ping signature does not match its public key");
        }

        NodeConfig config = nodeConfig(configJson);
        XRouterConfiguration xrouter = config.xrouter();
        return new ServiceNodePing(
                new String(Hex.encode(outerPubkey), StandardCharsets.US_ASCII),
                tier,
                pingTime,
                xrouter.getHost(),
                xrouter.getPort(),
                xrouter.isTls(),
                xrouter.getSupportedWallets(),
                config.pluginCount(),
                config.xrouterVersion());
    }

    /** The advertised facts discovery reads from a ping's JSON config. */
    private record NodeConfig(XRouterConfiguration xrouter, int pluginCount, int xrouterVersion) {}

    private static NodeConfig nodeConfig(String configJson) {
        XRouterConfiguration xrouter = new XRouterConfiguration("");
        int pluginCount = 0;
        int xrouterVersion;
        try {
            JsonElement root = JsonParser.parseString(configJson);
            if (!root.isJsonObject()) {
                return new NodeConfig(xrouter, 0, 0);
            }
            JsonObject rootObject = root.getAsJsonObject();
            xrouterVersion = version(rootObject);
            JsonElement xrouterElement = rootObject.get("xrouter");
            if (xrouterElement == null || !xrouterElement.isJsonObject()) {
                return new NodeConfig(xrouter, 0, xrouterVersion);
            }
            JsonObject xrouterObject = xrouterElement.getAsJsonObject();
            JsonElement plugins = xrouterObject.get("plugins");
            if (plugins != null && plugins.isJsonObject()) {
                pluginCount = plugins.getAsJsonObject().size();
            }
            JsonElement configElement = xrouterObject.get("config");
            if (configElement != null && configElement.isJsonPrimitive()) {
                xrouter = new XRouterConfiguration(configElement.getAsString());
                xrouter.parseConfig();
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "[discovery] unreadable service-node config", e);
            return new NodeConfig(new XRouterConfiguration(""), 0, 0);
        }
        return new NodeConfig(xrouter, pluginCount, xrouterVersion);
    }

    /** The XRouter protocol version the node announced, or 0 when it announced none. */
    private static int version(JsonObject root) {
        JsonElement element = root.get("xrouterversion");
        return element != null && element.isJsonPrimitive() ? element.getAsInt() : 0;
    }

    private static boolean verify(
            byte[] payload, int signedLength, byte[] pubkey, byte[] signature) {
        if (signature.length != 65) {
            return false;
        }
        int header = signature[0] & 0xFF;
        if (header < 27 || header > 34) {
            return false;
        }
        boolean compressed = header >= 31;
        int recoveryId = header - (compressed ? 31 : 27);
        BigInteger r = new BigInteger(1, Arrays.copyOfRange(signature, 1, 33));
        BigInteger s = new BigInteger(1, Arrays.copyOfRange(signature, 33, 65));
        byte[] hash = Sha256Hash.hashTwice(Arrays.copyOfRange(payload, 0, signedLength));
        ECKey recovered =
                ECKey.recoverFromSignature(
                        recoveryId,
                        new ECKey.ECDSASignature(r, s),
                        Sha256Hash.wrap(hash),
                        compressed);
        return recovered != null && Arrays.equals(recovered.getPubKey(), pubkey);
    }

    /** Bounded little-endian reader for the service-node wire format. */
    private static final class Reader {
        private final byte[] data;
        private int position;

        Reader(byte[] data) {
            this.data = data.clone();
        }

        int position() {
            return position;
        }

        int readUint8() {
            return readBytes(1)[0] & 0xFF;
        }

        long readUint32() {
            byte[] bytes = readBytes(4);
            return (bytes[0] & 0xFFL)
                    | ((bytes[1] & 0xFFL) << 8)
                    | ((bytes[2] & 0xFFL) << 16)
                    | ((bytes[3] & 0xFFL) << 24);
        }

        int readInt32() {
            return (int) readUint32();
        }

        byte[] readCompressedPubKey() {
            long length = readVarInt();
            if (length != CPUBKEY_LENGTH) {
                throw new IllegalArgumentException("unexpected public-key length " + length);
            }
            return readBytes(CPUBKEY_LENGTH);
        }

        byte[] readVarBytes() {
            long length = readVarInt();
            if (length < 0 || length > data.length - position) {
                throw new IllegalArgumentException("truncated variable-length field");
            }
            return readBytes((int) length);
        }

        String readVarString() {
            return new String(readVarBytes(), StandardCharsets.UTF_8);
        }

        long readVarInt() {
            int first = readUint8();
            if (first < 0xFD) {
                return first;
            }
            if (first == 0xFD) {
                byte[] bytes = readBytes(2);
                return (bytes[0] & 0xFFL) | ((bytes[1] & 0xFFL) << 8);
            }
            if (first == 0xFE) {
                return readUint32();
            }
            long value = 0;
            byte[] bytes = readBytes(8);
            for (int i = 0; i < 8; i++) {
                value |= (bytes[i] & 0xFFL) << (8 * i);
            }
            return value;
        }

        byte[] readBytes(int length) {
            if (length < 0 || position + length > data.length) {
                throw new IllegalArgumentException("truncated service-node payload");
            }
            byte[] out = Arrays.copyOfRange(data, position, position + length);
            position += length;
            return out;
        }
    }
}
