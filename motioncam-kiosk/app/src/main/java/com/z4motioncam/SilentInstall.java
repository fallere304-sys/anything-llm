package com.z4motioncam;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Installs an already verified update without the confirmation screen. Android allows this to the
 * device owner only, and only from 6.0 (5.x has no such exception and answers "ask the person"), so an update can be applied from a browser with nobody at the device. Success
 * replaces (kills) this app, so only failures come back to {@link #ACTION}.
 */
final class SilentInstall {
    static final String ACTION = "com.z4motioncam.INSTALL_RESULT";
    /** {@link PackageInstaller#STATUS_SUCCESS} and the "ask the person" answer. */
    static final int OK = 0;
    static final int NEEDS_PERSON = -1;

    private SilentInstall() {}

    static boolean supported(int sdk, boolean deviceOwner) {
        return deviceOwner && sdk >= 23;
    }

    static void install(Context c, File apk) throws IOException {
        PackageInstaller installer = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(c.getPackageName()); // refuses any other package
        int id = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(id);
        boolean committed = false;
        try {
            InputStream in = new FileInputStream(apk);
            try {
                OutputStream out = session.openWrite("update.apk", 0, apk.length());
                try {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    session.fsync(out);
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            PendingIntent result = PendingIntent.getBroadcast(c, id,
                    new Intent(ACTION).setPackage(c.getPackageName()), PendingIntent.FLAG_UPDATE_CURRENT);
            session.commit(result.getIntentSender());
            committed = true;
        } finally {
            if (!committed) session.abandon();
            session.close();
        }
    }

    /** What to record for the person; null when it worked. */
    static String failureText(int status, String detail) {
        if (status == OK) return null;
        if (status == NEEDS_PERSON) {
            return "この端末では確認画面なしの導入ができません（端末の操作が必要です）";
        }
        return "更新の導入に失敗しました（" + status + (detail == null || detail.isEmpty() ? "" : ": " + detail) + "）";
    }
}
