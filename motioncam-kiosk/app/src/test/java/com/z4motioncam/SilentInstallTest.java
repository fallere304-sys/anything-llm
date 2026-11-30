package com.z4motioncam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SilentInstallTest {
    @Test
    public void onlyADeviceOwnerFromAndroid6() {
        assertTrue(SilentInstall.supported(23, true));
        assertTrue(SilentInstall.supported(27, true));
        assertFalse(SilentInstall.supported(22, true)); // 5.x asks for a person even from the owner
        assertFalse(SilentInstall.supported(21, true));
        assertFalse(SilentInstall.supported(27, false));
    }

    @Test
    public void successNeedsNoMessage() {
        assertNull(SilentInstall.failureText(SilentInstall.OK, "INSTALL_SUCCEEDED"));
    }

    @Test
    public void aDeviceThatWantsAPersonSaysSo() {
        assertTrue(SilentInstall.failureText(SilentInstall.NEEDS_PERSON, null).contains("端末の操作が必要"));
    }

    @Test
    public void otherFailuresKeepTheReason() {
        String t = SilentInstall.failureText(1, "INSTALL_FAILED_INSUFFICIENT_STORAGE");
        assertTrue(t, t.contains("失敗") && t.contains("INSUFFICIENT_STORAGE"));
        assertTrue(SilentInstall.failureText(4, null).contains("4"));
    }
}
