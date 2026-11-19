package io.xlite.daemon.app.net.protocols.blocknet;

import io.xlite.daemon.app.net.xrouter.XRouterMessageSerializer;

import org.bitcoinj.core.NetworkParameters;

public abstract class BlocknetParameters extends NetworkParameters {

    public abstract XRouterMessageSerializer getXRouterMessageSerializer(boolean parseRetain);

    @Override
    public abstract BlocknetSerializer getSerializer(boolean parseRetain);
}
