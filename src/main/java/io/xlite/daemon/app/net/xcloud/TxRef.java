package io.xlite.daemon.app.net.xcloud;

/**
 * One entry of the provider's history: the transaction and the height it was mined at (0=mempool).
 */
record TxRef(String txid, int height) {}
