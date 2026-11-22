package io.xlite.daemon.app.console;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/** The password holder hands out copies and keeps its own secret wipeable. */
class ArgMenuCredentialsTest {

    @Test
    void theHolderOwnsItsOwnCopy() {
        char[] supplied = "secret".toCharArray();
        ArgMenu.Credentials credentials = new ArgMenu.Credentials(1, supplied);

        assertArrayEquals(supplied, credentials.password(), "the copy has the same password");
        assertNotSame(supplied, credentials.password(), "but is not the caller's array");

        supplied[0] = 'X';
        assertArrayEquals(
                "secret".toCharArray(), credentials.password(), "later edits cannot reach it");
    }

    @Test
    void eachCallGetsAnIndependentCopy() {
        ArgMenu.Credentials credentials = new ArgMenu.Credentials(1, "secret".toCharArray());

        char[] first = credentials.password();
        first[0] = 'X';
        assertArrayEquals(
                "secret".toCharArray(),
                credentials.password(),
                "callers cannot edit the held secret");
    }

    @Test
    void clearWipesTheHeldSecret() {
        ArgMenu.Credentials credentials = new ArgMenu.Credentials(1, "secret".toCharArray());

        credentials.clear();
        assertArrayEquals(new char[6], credentials.password(), "every character is zeroed");
        assertEquals(1, credentials.selection(), "and the selection is untouched");
    }

    @Test
    void nullPasswordIsPreserved() {
        ArgMenu.Credentials credentials = new ArgMenu.Credentials(2, null);

        assertNull(credentials.password(), "a null password stays null");
        credentials.clear();
        assertNull(credentials.password(), "and clearing is safe on null");
    }
}
