package io.xlite.daemon.app.net.protocols.blocknet.listeners;

import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;

@FunctionalInterface
public interface BlocknetPeerDisconnectedEventListener {

    void onPeerDisconnected(BlocknetPeer peer, int peerCount);
}
