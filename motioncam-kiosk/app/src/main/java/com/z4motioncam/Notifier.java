package com.z4motioncam;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

/**
 * Sends a warning to the owner's Google Apps Script (gas-notify/Code.gs), which mails it to the
 * script's own account. The device holds no mail password and cannot choose the recipient.
 */
final class Notifier {
    private Notifier() {}

    static boolean validUrl(String url) {
        return url != null && url.matches("https://script\\.google\\.com/(a/macros/[A-Za-z0-9.-]+|macros)/s/[A-Za-z0-9_-]+/exec");
    }

    static String form(String secret, String subject, String body) {
        return "secret=" + enc(secret) + "&subject=" + enc(subject) + "&body=" + enc(body);
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Apps Script runs doPost and then answers with a redirect to its output, so 302 means done;
     * the redirect is not followed.
     */
    static void send(String url, String secret, String subject, String body, SSLSocketFactory tls) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            if (tls != null && c instanceof HttpsURLConnection) ((HttpsURLConnection) c).setSSLSocketFactory(tls);
            c.setConnectTimeout(20_000);
            c.setReadTimeout(30_000);
            c.setInstanceFollowRedirects(false);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
            OutputStream out = c.getOutputStream();
            try {
                out.write(form(secret, subject, body).getBytes("US-ASCII"));
            } finally {
                out.close();
            }
            int code = c.getResponseCode();
            if (code != 200 && code != 302) throw new IOException("HTTP " + code);
        } finally {
            c.disconnect();
        }
    }
}
