package com.z4motioncam;

import java.io.IOException;

/**
 * The camera wants the kiosk PIN for switching monitoring: {@code pin_required} (401), {@code pin_wrong}
 * (401) or {@code pin_locked} (429, after repeated wrong PINs). The screen asks the person for it.
 */
final class PinException extends IOException {
    final String code;
    final int http;

    PinException(String code, int http) {
        super(code);
        this.code = code;
        this.http = http;
    }

    /** From the camera's answer (401 / 429 with {@code {"ok":false,"error":"pin_..."}}). */
    static PinException fromAnswer(int status, String body) {
        String code = status == 429 ? "pin_locked" : "pin_required";
        for (String c : new String[] {"pin_required", "pin_wrong", "pin_locked"}) {
            if (body != null && body.contains("\"" + c + "\"")) code = c;
        }
        return new PinException(code, code.equals("pin_locked") ? 429 : 401);
    }

    /** From {@link HttpServer.Backend#checkMonitoringPin}: 1 = needed, 2 = wrong, 3 = locked. */
    static PinException fromGate(int gate) {
        return gate == 1 ? new PinException("pin_required", 401) : gate == 2 ? new PinException("pin_wrong", 401)
                : new PinException("pin_locked", 429);
    }
}
