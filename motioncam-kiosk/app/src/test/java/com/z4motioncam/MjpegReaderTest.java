package com.z4motioncam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.junit.Test;

public class MjpegReaderTest {
    private static byte[] part(byte[] jpeg) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpeg.length + "\r\n\r\n").getBytes());
        b.write(jpeg);
        b.write("\r\n".getBytes());
        return b.toByteArray();
    }

    @Test
    public void readsConsecutiveFrames() throws IOException {
        byte[] f1 = {(byte) 0xFF, (byte) 0xD8, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
        byte[] f2 = new byte[5000];
        f2[0] = (byte) 0xFF;
        ByteArrayOutputStream s = new ByteArrayOutputStream();
        s.write(part(f1));
        s.write(part(f2));
        MjpegReader r = new MjpegReader(new ByteArrayInputStream(s.toByteArray()));
        assertArrayEquals(f1, r.next());
        assertArrayEquals(f2, r.next());
        assertNull(r.next());
    }

    @Test
    public void headerCaseAndLfOnlyLinesAreTolerated() throws IOException {
        byte[] f = {9, 8, 7};
        byte[] in = ("--frame\ncontent-length: 3\n\n").getBytes();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(in);
        b.write(f);
        assertArrayEquals(f, new MjpegReader(new ByteArrayInputStream(b.toByteArray())).next());
    }

    @Test
    public void truncatedFrameEndsTheStream() throws IOException {
        byte[] p = part(new byte[100]);
        byte[] cut = new byte[60];
        System.arraycopy(p, 0, cut, 0, 60);
        assertNull(new MjpegReader(new ByteArrayInputStream(cut)).next());
    }

    @Test
    public void absurdLengthsAreRefused() {
        for (String len : new String[] {"0", "99999999999", "-5", "abc"}) {
            try {
                new MjpegReader(new ByteArrayInputStream(("--frame\r\nContent-Length: " + len + "\r\n\r\nxxx").getBytes())).next();
                fail("accepted " + len);
            } catch (IOException expected) {
                assertEquals(true, expected.getMessage().length() > 0);
            }
        }
    }
}
