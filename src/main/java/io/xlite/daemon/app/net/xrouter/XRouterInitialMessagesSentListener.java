package io.xlite.daemon.app.net.xrouter;

import io.xlite.daemon.app.net.CoinInstance;

@FunctionalInterface
public interface XRouterInitialMessagesSentListener {

    void initialMessagesSent(CoinInstance instance);
}
