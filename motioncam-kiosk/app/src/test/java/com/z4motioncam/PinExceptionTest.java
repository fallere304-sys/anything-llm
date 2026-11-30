package com.z4motioncam;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class PinExceptionTest {
    @Test
    public void cameraAnswersMapToTheThreeReasons() {
        assertEquals("pin_required", PinException.fromAnswer(401, "{\"ok\":false,\"error\":\"pin_required\"}").code);
        assertEquals("pin_wrong", PinException.fromAnswer(401, "{\"ok\":false,\"error\":\"pin_wrong\"}").code);
        PinException locked = PinException.fromAnswer(429, "{\"ok\":false,\"error\":\"pin_locked\"}");
        assertEquals("pin_locked", locked.code);
        assertEquals(429, locked.http);
        assertEquals("pin_locked", PinException.fromAnswer(429, "").code);
        assertEquals("pin_required", PinException.fromAnswer(401, "garbage").code);
        assertEquals(401, PinException.fromAnswer(401, "garbage").http);
    }

    @Test
    public void kioskGateCodesMapToTheSameReasons() {
        assertEquals("pin_required", PinException.fromGate(1).code);
        assertEquals("pin_wrong", PinException.fromGate(2).code);
        assertEquals("pin_locked", PinException.fromGate(3).code);
        assertEquals(429, PinException.fromGate(3).http);
        assertEquals(401, PinException.fromGate(2).http);
    }
}
