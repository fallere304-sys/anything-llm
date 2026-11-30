package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Timer;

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
    public void anOlderCameraThatStillAsksForAPinIsReportedAsSuch() throws Exception {
        // Version 1.17 cameras asked over the network too; the viewer must still pass that on.
        final ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        Thread camera = new Thread() {
            @Override
            public void run() {
                try {
                    Socket s = server.accept();
                    InputStream in = s.getInputStream();
                    StringBuilder head = new StringBuilder();
                    while (head.indexOf("\r\n\r\n") < 0) {
                        int c = in.read();
                        if (c < 0) break;
                        head.append((char) c);
                    }
                    for (int i = 0; i < "on=false".length(); i++) in.read();
                    String body = "{\"ok\":false,\"error\":\"pin_required\"}";
                    s.getOutputStream().write(("HTTP/1.0 401 Unauthorized\r\nContent-Length: " + body.length()
                            + "\r\n\r\n" + body).getBytes("US-ASCII"));
                    s.close();
                } catch (IOException ignored) {
                    // the assertion below fails
                }
            }
        };
        camera.start();
        Timer timer = new Timer(true);
        try {
            new RemoteLink("127.0.0.1", server.getLocalPort(), timer, true).setMonitoring(false, "");
            fail("expected PinException");
        } catch (PinException e) {
            assertEquals("pin_required", e.code);
        } finally {
            timer.cancel();
            server.close();
        }
    }
}
