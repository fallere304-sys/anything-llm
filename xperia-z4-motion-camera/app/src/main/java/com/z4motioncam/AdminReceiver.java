package com.z4motioncam;

import android.app.admin.DeviceAdminReceiver;

/**
 * The entry point for device ownership: {@code adb shell dpm set-device-owner com.z4motioncam/.AdminReceiver}.
 * Nothing happens here; the kiosk is switched on from the app (see {@link Kiosk}) after a PIN is set.
 */
public class AdminReceiver extends DeviceAdminReceiver {
}
