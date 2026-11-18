package io.xlite.daemon.app.net.xrouter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Decoding of a reply payload: the node unwraps the coin daemon's JSON-RPC envelope, so the payload
 * is the bare result as text, and a failure is an object carrying {@code error}.
 */
class XRouterReplyTest {

    @Test
    void aBareNumberIsABlockCount() throws Exception {
        XRouterReply reply = XRouterReply.of("4110826");

        assertEquals(4110826, reply.asInt());
        assertFalse(reply.isError());
    }

    @Test
    void aBareHashIsReturnedVerbatim() throws Exception {
        String hash = "0000000000000000000123456789abcdef";

        assertEquals(hash, XRouterReply.of(hash).asString());
    }

    @Test
    void anAllDigitHashIsNotRenderedAsANumber() throws Exception {
        // A hash that happens to be all digits must not lose precision through a JSON number.
        String hash = "1234567890123456789012345678901234567890123456789012345678901234";

        assertEquals(hash, XRouterReply.of(hash).asString());
    }

    @Test
    void aJsonStringIsUnwrapped() throws Exception {
        assertEquals("abc", XRouterReply.of("\"abc\"").asString());
    }

    @Test
    void anObjectIsReturnedAsJson() throws Exception {
        assertEquals(
                1,
                XRouterReply.of("{\"height\":1}")
                        .asJson()
                        .getAsJsonObject()
                        .get("height")
                        .getAsInt());
    }

    @Test
    void anErrorEnvelopeIsAFailure() {
        XRouterReply reply = XRouterReply.of("{\"error\":\"No connector for BTC\",\"code\":1031}");

        assertTrue(reply.isError());
        assertEquals(1031, reply.errorCode());
        assertEquals("No connector for BTC", reply.errorMessage());
        assertThrows(XRouterException.class, reply::asInt);
        assertThrows(XRouterException.class, reply::asString);
        assertThrows(XRouterException.class, reply::asJson);
    }

    @Test
    void aNullResultIsNotAFailure() throws Exception {
        // A successful daemon call may legitimately return null; the node surfaces it as "null".
        XRouterReply reply = XRouterReply.of("null");

        assertFalse(reply.isError());
        assertEquals("null", reply.asString());
    }

    @Test
    void aNonNumericPayloadIsRejectedAsANumber() {
        assertThrows(XRouterException.class, () -> XRouterReply.of("not-a-number").asInt());
    }

    @Test
    void aNonJsonPayloadIsRejectedAsJson() {
        assertThrows(XRouterException.class, () -> XRouterReply.of("plain text").asJson());
    }

    @Test
    void aNullPayloadIsEmptyNotAFailure() throws Exception {
        XRouterReply reply = XRouterReply.of(null);

        assertFalse(reply.isError());
        assertEquals(null, reply.asString());
    }

    @Test
    void anEmptyPayloadIsNotSilentlyJsonNull() {
        // Gson turns "" into JsonNull, so a truncated reply would read as a real null result.
        // The node writes the literal text "null" when a result is genuinely null.
        XRouterReply reply = XRouterReply.of("");

        assertThrows(XRouterException.class, reply::asJson);
        assertThrows(XRouterException.class, reply::asInt);
    }
}
