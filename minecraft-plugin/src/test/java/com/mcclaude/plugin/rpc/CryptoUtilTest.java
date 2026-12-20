package com.mcclaude.plugin.rpc;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class CryptoUtilTest {
    // Shared with the Python and TypeScript tests. The fixed IV is for this fixture only.
    private static final String FRAME = "AAECAwQFBgcICQoL7KIlZULQpksbAyMYH+fizpm5+twEdLFY";
    private final CryptoUtil crypto = new CryptoUtil("mcclaude-interop-☃");

    @Test
    void acceptsV2InBothWireFormats() {
        assertEquals("RPC test", crypto.decryptString(FRAME));
        assertArrayEquals(new byte[]{0, -1}, crypto.decryptRaw(crypto.encryptRaw(new byte[]{0, -1})));
        assertEquals("☃", crypto.decryptString(crypto.encrypt("☃")));
    }

    @Test
    void rejectsTamperedFrames() {
        byte[] frame = Base64.getDecoder().decode(FRAME);
        frame[frame.length - 1] ^= 1;
        assertThrows(RuntimeException.class, () -> crypto.decryptRaw(frame));
    }
}
