package io.xlite.daemon.app.net.protocols.blocknet.messages;

import org.bitcoinj.core.Message;
import org.bitcoinj.core.NetworkParameters;

import java.io.IOException;
import java.io.OutputStream;

/** A raw Blocknet command whose payload is parsed by the discovery layer. */
public final class ServiceNodeMessage extends Message {

    private final String command;
    private final byte[] payload;

    public ServiceNodeMessage(NetworkParameters params, String command, byte[] payload) {
        super(params);
        this.command = command;
        this.payload = payload.clone();
    }

    public String getCommand() {
        return command;
    }

    public byte[] getPayload() {
        return payload.clone();
    }

    @Override
    protected void parse() {
        // The payload is already held; discovery parses it.
    }

    @Override
    protected void bitcoinSerializeToStream(OutputStream stream) throws IOException {
        stream.write(payload);
    }
}
