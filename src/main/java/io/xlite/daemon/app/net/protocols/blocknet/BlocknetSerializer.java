package io.xlite.daemon.app.net.protocols.blocknet;

import com.subgraph.orchid.encoders.Hex;

import io.xlite.daemon.app.net.protocols.blocknet.messages.ServiceNodeMessage;
import io.xlite.daemon.app.net.protocols.blocknet.messages.VersionMessageImpl;
import io.xlite.daemon.app.net.xrouter.XRouterMessage;

import org.bitcoinj.core.AddressMessage;
import org.bitcoinj.core.AlertMessage;
import org.bitcoinj.core.BitcoinSerializer;
import org.bitcoinj.core.Block;
import org.bitcoinj.core.BloomFilter;
import org.bitcoinj.core.FilteredBlock;
import org.bitcoinj.core.GetAddrMessage;
import org.bitcoinj.core.GetBlocksMessage;
import org.bitcoinj.core.GetDataMessage;
import org.bitcoinj.core.GetHeadersMessage;
import org.bitcoinj.core.GetUTXOsMessage;
import org.bitcoinj.core.HeadersMessage;
import org.bitcoinj.core.InventoryMessage;
import org.bitcoinj.core.MemoryPoolMessage;
import org.bitcoinj.core.Message;
import org.bitcoinj.core.NetworkParameters;
import org.bitcoinj.core.NotFoundMessage;
import org.bitcoinj.core.Ping;
import org.bitcoinj.core.Pong;
import org.bitcoinj.core.ProtocolException;
import org.bitcoinj.core.RejectMessage;
import org.bitcoinj.core.Transaction;
import org.bitcoinj.core.UTXOsMessage;
import org.bitcoinj.core.VersionAck;
import org.bitcoinj.core.VersionMessage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Set;
import java.util.logging.LogManager;
import java.util.logging.Logger;

public final class BlocknetSerializer extends BitcoinSerializer {
    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private BlocknetParameters params;
    private boolean parseRetain;

    private static final HashMap<Class<? extends Message>, String> MESSAGE_NAMES = new HashMap<>();

    static {
        MESSAGE_NAMES.put(VersionMessage.class, "version");
        MESSAGE_NAMES.put(VersionMessageImpl.class, "version");
        MESSAGE_NAMES.put(InventoryMessage.class, "inv");
        MESSAGE_NAMES.put(Block.class, "block");
        MESSAGE_NAMES.put(GetDataMessage.class, "getdata");
        MESSAGE_NAMES.put(Transaction.class, "tx");
        MESSAGE_NAMES.put(AddressMessage.class, "addr");
        MESSAGE_NAMES.put(Ping.class, "ping");
        MESSAGE_NAMES.put(Pong.class, "pong");
        MESSAGE_NAMES.put(VersionAck.class, "verack");
        MESSAGE_NAMES.put(GetBlocksMessage.class, "getblocks");
        MESSAGE_NAMES.put(GetHeadersMessage.class, "getheaders");
        MESSAGE_NAMES.put(GetAddrMessage.class, "getaddr");
        MESSAGE_NAMES.put(HeadersMessage.class, "headers");
        MESSAGE_NAMES.put(BloomFilter.class, "filterload");
        MESSAGE_NAMES.put(FilteredBlock.class, "merkleblock");
        MESSAGE_NAMES.put(NotFoundMessage.class, "notfound");
        MESSAGE_NAMES.put(MemoryPoolMessage.class, "mempool");
        MESSAGE_NAMES.put(RejectMessage.class, "reject");
        MESSAGE_NAMES.put(GetUTXOsMessage.class, "getutxos");
        MESSAGE_NAMES.put(UTXOsMessage.class, "utxos");
    }

    public BlocknetSerializer(NetworkParameters params, boolean parseRetain) {
        super(params, parseRetain);

        if (!(params instanceof BlocknetParameters)) {
            throw new IllegalArgumentException("Invalid network parameters for Blocknet.");
        }

        this.params = (BlocknetParameters) params;
        this.parseRetain = parseRetain;
    }

    @Override
    public BlocknetPacketHeader deserializeHeader(ByteBuffer in) throws ProtocolException {
        // in.position(0);
        // seekPastMagicBytes(in);
        return new BlocknetPacketHeader(in);
    }

    @Override
    public Message deserializePayload(BitcoinSerializer.BitcoinPacketHeader header, ByteBuffer in)
            throws ProtocolException, BufferUnderflowException {
        if (!(header instanceof BlocknetPacketHeader blocknetPacketHeader)) {
            throw new ProtocolException("Expected a Blocknet packet header");
        }

        byte[] payloadBytes = new byte[blocknetPacketHeader.getLength()];
        in.get(payloadBytes, 0, payloadBytes.length);

        if (!BlocknetUtils.verifyChecksum(blocknetPacketHeader, payloadBytes)) {
            throw new ProtocolException("Checksum failed to verify.");
        }

        int length = blocknetPacketHeader.getLength();
        String command = blocknetPacketHeader.getCommand().toLowerCase(Locale.ROOT);
        if ("snr".equals(command) || "snp".equals(command) || "snlp".equals(command)) {
            return new ServiceNodeMessage(params, command, payloadBytes);
        }
        Deserialized result = deserializeControl(command, payloadBytes, length);
        if (!result.handled()) {
            result = deserializeChainData(command, payloadBytes, length);
        }
        if (!result.handled()) {
            result = deserializeRequests(command, payloadBytes, length);
        }
        if (!result.handled()) {
            result = deserializeIgnored(command);
        }
        if (result.handled()) {
            return result.message();
        }
        LOGGER.finer(
                "[blocknet-serializer] Warning: This serializer does not model "
                        + blocknetPacketHeader.getCommand()
                        + " packets (yet); retaining the raw payload.");
        return new ServiceNodeMessage(params, blocknetPacketHeader.getCommand(), payloadBytes);
    }

    /** Whether a command was recognised, and the message it produced (null when ignored). */
    private record Deserialized(boolean handled, Message message) {

        static Deserialized handled(Message message) {
            return new Deserialized(true, message);
        }

        static Deserialized ignored() {
            return new Deserialized(true, null);
        }

        static Deserialized unhandled() {
            return new Deserialized(false, null);
        }
    }

    private Deserialized deserializeControl(String command, byte[] payload, int length)
            throws ProtocolException {
        switch (command) {
            case "version":
                return Deserialized.handled(new VersionMessage(params, payload));
            case "inv":
                // Inventory messages are ignored.
                return Deserialized.ignored();
            case "addr":
                return Deserialized.handled(makeAddressMessage(payload, length));
            case "alert":
                return Deserialized.handled(new AlertMessage(params, payload));
            case "ping":
                return Deserialized.handled(new Ping(params, payload));
            case "pong":
                return Deserialized.handled(new Pong(params, payload));
            case "verack":
                return Deserialized.handled(new VersionAck(params, payload));
            case "reject":
                return Deserialized.handled(new RejectMessage(params, payload));
            case "mempool":
                return Deserialized.handled(new MemoryPoolMessage());
            default:
                return Deserialized.unhandled();
        }
    }

    private Deserialized deserializeChainData(String command, byte[] payload, int length)
            throws ProtocolException {
        switch (command) {
            case "xrouter":
                LOGGER.finer("[blocknet-serializer] Received XRouter packet");
                return Deserialized.handled(new XRouterMessage(payload));
            case "block":
                return Deserialized.handled(new Block(params, payload, 0, this, length));
            case "merkleblock":
                return Deserialized.handled(new FilteredBlock(params, payload));
            case "tx":
                return Deserialized.handled(
                        new Transaction(params, payload, 0, null, this, length, null));
            case "headers":
                return Deserialized.handled(new HeadersMessage(params, payload));
            default:
                return Deserialized.unhandled();
        }
    }

    private Deserialized deserializeRequests(String command, byte[] payload, int length)
            throws ProtocolException {
        switch (command) {
            case "getdata":
                return Deserialized.handled(new GetDataMessage(params, payload, this, length));
            case "getblocks":
                return Deserialized.handled(new GetBlocksMessage(params, payload));
            case "getheaders":
                return Deserialized.handled(new GetHeadersMessage(params, payload));
            case "filterload":
                return Deserialized.handled(new BloomFilter(params, payload));
            case "notfound":
                return Deserialized.handled(new NotFoundMessage(params, payload));
            case "utxos":
                return Deserialized.handled(new UTXOsMessage(params, payload));
            case "getutxos":
                return Deserialized.handled(new GetUTXOsMessage(params, payload));
            default:
                return Deserialized.unhandled();
        }
    }

    /** Packet types this serializer recognises but does not model yet. */
    private static final Set<String> IGNORED_COMMANDS =
            Set.of(
                    "snl",
                    "getsporks",
                    "ssc",
                    "mnget",
                    "xbridge",
                    "dseg",
                    "sendheaders",
                    "feefilter",
                    "getaddr",
                    "sendcmpct",
                    "cmpctblock",
                    "blocktxn",
                    "getblocktxn",
                    "wtxidrelay",
                    "addrv2");

    private static Deserialized deserializeIgnored(String command) {
        return IGNORED_COMMANDS.contains(command)
                ? Deserialized.ignored()
                : Deserialized.unhandled();
    }

    @Override
    public Message deserialize(ByteBuffer in) throws ProtocolException {
        // in.position(0);
        seekPastMagicBytes(in);
        BlocknetPacketHeader header = new BlocknetPacketHeader(in);

        return deserializePayload(header, in);
    }

    @Override
    public boolean isParseRetainMode() {
        return parseRetain;
    }

    @Override
    public AddressMessage makeAddressMessage(byte[] payloadBytes, int length)
            throws ProtocolException, UnsupportedOperationException {
        return null;
    }

    @Override
    public Message makeAlertMessage(byte[] payloadBytes)
            throws ProtocolException, UnsupportedOperationException {
        return new AlertMessage(params, payloadBytes);
    }

    @Override
    public Block makeBlock(byte[] payloadBytes, int offset, int length)
            throws ProtocolException, UnsupportedOperationException {
        return new Block(params, payloadBytes, offset, this, length);
    }

    @Override
    public Message makeBloomFilter(byte[] payloadBytes)
            throws ProtocolException, UnsupportedOperationException {
        return new BloomFilter(params, payloadBytes);
    }

    @Override
    public FilteredBlock makeFilteredBlock(byte[] payloadBytes)
            throws ProtocolException, UnsupportedOperationException {
        return new FilteredBlock(params, payloadBytes);
    }

    @Override
    public InventoryMessage makeInventoryMessage(byte[] payloadBytes, int length)
            throws ProtocolException, UnsupportedOperationException {
        return new InventoryMessage(params, payloadBytes, this, length);
    }

    @Override
    public Transaction makeTransaction(byte[] payloadBytes, int offset, int length, byte[] hash)
            throws ProtocolException, UnsupportedOperationException {
        return new Transaction(params, payloadBytes, offset, null, this, length, hash);
    }

    @Override
    public void seekPastMagicBytes(ByteBuffer in) throws BufferUnderflowException {
        BlocknetUtils.seekPastMagicBytes(in, params);
    }

    @Override
    public void serialize(String name, byte[] message, OutputStream out)
            throws IOException, UnsupportedOperationException {
        byte[] header = BlocknetUtils.getHeader(name, (int) params.getPacketMagic(), message);

        out.write(header);
        out.write(message);

        LOGGER.finer(
                "[blocknet-serializer] Serialized "
                        + name
                        + " message. Bytes: "
                        + new String(Hex.encode(header), StandardCharsets.UTF_8)
                        + new String(Hex.encode(message), StandardCharsets.UTF_8));
    }

    @Override
    public void serialize(Message message, OutputStream out) throws IOException {
        if (message instanceof XRouterMessage) {
            params.getXRouterMessageSerializer(parseRetain).serialize(message, out);
        } else {
            String name = MESSAGE_NAMES.get(message.getClass());
            if (name == null) {
                LOGGER.finer(
                        "[blocknet-serializer] ERROR: BlocknetSerializer cannot serialize "
                                + message.getClass().getSimpleName()
                                + " (yet)!");
                return;
            }
            serialize(name, message.bitcoinSerialize(), out);
        }
    }
}
