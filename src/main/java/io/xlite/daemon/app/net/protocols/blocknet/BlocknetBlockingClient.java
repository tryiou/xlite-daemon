package io.xlite.daemon.app.net.protocols.blocknet;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;

import org.bitcoinj.core.Context;
import org.bitcoinj.net.MessageWriteTarget;
import org.bitcoinj.net.StreamConnection;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.Set;
import java.util.logging.LogManager;
import java.util.logging.Logger;

import javax.annotation.Nullable;
import javax.net.SocketFactory;

public final class BlocknetBlockingClient implements MessageWriteTarget {
    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private static final int BUFFER_SIZE_LOWER_BOUND = 4096;
    private static final int BUFFER_SIZE_UPPER_BOUND = 65536;

    private Socket socket;
    private volatile boolean closeRequested = false;
    private SettableFuture<SocketAddress> connectFuture;

    public BlocknetBlockingClient(
            SocketAddress serverAddress,
            StreamConnection connection,
            int connectTimeoutMillis,
            SocketFactory socketFactory,
            @Nullable Set<BlocknetBlockingClient> clientSet)
            throws IOException {
        connectFuture = SettableFuture.create();

        connection.setWriteTarget(this);
        socket = socketFactory.createSocket();
        final Context context = Context.get();
        Thread t =
                new Thread(() -> {
                    Context.propagate(context);
                    if (clientSet != null) {
                        clientSet.add(this);
                    }
                    try {
                        socket.connect(serverAddress, connectTimeoutMillis);
                        connection.connectionOpened();
                        connectFuture.set(serverAddress);
                        InputStream stream = socket.getInputStream();
                        runReadLoop(stream, connection);
                    } catch (Exception e) {
                        if (!closeRequested) {
                            LOGGER.warning(() ->
                                    "[blocknet] Error opening/reading connection with "
                                            + serverAddress.toString()
                                            + ", "
                                            + e.getMessage());
                            connectFuture.setException(e);
                        }
                    } finally {
                        try {
                            if (!socket.isClosed()) {
                                socket.close();
                            }
                        } catch (IOException e1) {
                            // At this point there isn't much we can do, and we can probably assume
                            // the channel is closed
                        }
                        if (clientSet != null) {
                            clientSet.remove(this);
                        }
                        connection.connectionClosed();
                    }
                });
        t.setName("Blocknet network thread - " + serverAddress);
        t.setDaemon(true);
        t.start();
    }

    private static void runReadLoop(InputStream inputStream, StreamConnection connection)
            throws Exception {
        ByteBuffer dbuf =
                ByteBuffer.allocateDirect(
                        Math.min(
                                Math.max(connection.getMaxMessageSize(), BUFFER_SIZE_LOWER_BOUND),
                                BUFFER_SIZE_UPPER_BOUND));
        byte[] readBuff = new byte[dbuf.capacity()];

        while (true) {
            int read = inputStream.read(readBuff, 0, dbuf.remaining());
            if (read == -1) {
                return;
            }
            if (read == 0) {
                continue;
            }
            dbuf.put(readBuff, 0, read);

            dbuf.flip();

            int bytesConsumed = connection.receiveBytes(dbuf);
            if (bytesConsumed < 0 || bytesConsumed > dbuf.limit()) {
                throw new IllegalStateException(
                        "Invalid byte count from message parser: " + bytesConsumed);
            }
            dbuf.position(bytesConsumed);
            dbuf.compact();
        }
    }

    @Override
    public void closeConnection() {
        closeRequested = true;
        Socket current = socket;
        if (current == null) {
            return;
        }
        try {
            current.close();
        } catch (IOException e) {
            LOGGER.warning(() -> "[blocknet] Error closing socket: " + e.getMessage());
        }
    }

    @Override
    public synchronized ListenableFuture<?> writeBytes(byte[] bytes) throws IOException {
        Socket current = socket;
        if (current == null) {
            throw new IOException("connection is not open");
        }
        try {
            OutputStream out = current.getOutputStream();
            out.write(bytes);
            out.flush();
            return Futures.immediateFuture(null);
        } catch (IOException e) {
            LOGGER.warning(() -> "[blocknet] Error writing bytes to socket: " + e.getMessage());
            closeConnection();
            throw e;
        }
    }

    public SettableFuture<SocketAddress> getConnectFuture() {
        return connectFuture;
    }
}
