package com.erick.spotifycarro;

import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Base64;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

final class Spotify {
    static final String CLIENT = "68e0a3b6f08547088086fc558e3acea5";
    static final String REDIRECT = "spotifycarro://callback";
    static final String SCOPES = "user-read-playback-state user-read-currently-playing user-modify-playback-state user-library-read user-library-modify playlist-read-private playlist-read-collaborative playlist-modify-private playlist-modify-public";
    private final SharedPreferences p;
    Spotify(SharedPreferences p) { this.p = p; }

    static final class Res {
        final int code; final String body;
        Res(int c, String b) { code = c; body = b; }
        boolean ok() { return code >= 200 && code < 300; }
    }

    boolean loggedIn() { return p.getString("refresh", null) != null; }

    private static String random() {
        byte[] b = new byte[48];
        new SecureRandom().nextBytes(b);
        return b64(b);
    }
    private static String b64(byte[] b) {
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    Uri loginUri() throws Exception {
        String v = random(), s = random();
        p.edit().putString("verifier", v).putString("state", s).commit();
        String c = b64(MessageDigest.getInstance("SHA-256").digest(v.getBytes(StandardCharsets.US_ASCII)));
        return Uri.parse("https://accounts.spotify.com/authorize").buildUpon()
            .appendQueryParameter("client_id", CLIENT)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", REDIRECT)
            .appendQueryParameter("scope", SCOPES)
            .appendQueryParameter("state", s)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("code_challenge", c).build();
    }

    void finishLogin(Uri u) throws Exception {
        String state = p.getString("state", null);
        if (state == null || !state.equals(u.getQueryParameter("state"))) throw new IOException("Login inválido, tente de novo");
        String code = u.getQueryParameter("code");
        if (code == null) throw new IOException("Login cancelado");
        token(new Uri.Builder().appendQueryParameter("grant_type", "authorization_code")
            .appendQueryParameter("code", code).appendQueryParameter("redirect_uri", REDIRECT)
            .appendQueryParameter("client_id", CLIENT)
            .appendQueryParameter("code_verifier", p.getString("verifier", "")));
    }

    private void token(Uri.Builder form) throws Exception {
        Res r = http("POST", "https://accounts.spotify.com/api/token", null,
            "application/x-www-form-urlencoded", form.build().getEncodedQuery());
        if (!r.ok()) {
            if (r.code == 400 && r.body.contains("invalid_grant")) p.edit().remove("refresh").remove("access").commit();
            throw new IOException("Falha no login (" + r.code + ")");
        }
        JSONObject j = new JSONObject(r.body);
        SharedPreferences.Editor e = p.edit().putString("access", j.getString("access_token"))
            .putLong("expires", System.currentTimeMillis() + (j.getLong("expires_in") - 60) * 1000);
        if (j.has("refresh_token")) e.putString("refresh", j.getString("refresh_token"));
        e.commit();
    }

    Res api(String method, String path, String json) throws Exception {
        synchronized (this) {
            if (System.currentTimeMillis() > p.getLong("expires", 0))
                token(new Uri.Builder().appendQueryParameter("grant_type", "refresh_token")
                    .appendQueryParameter("refresh_token", p.getString("refresh", ""))
                    .appendQueryParameter("client_id", CLIENT));
        }
        Res r = http(method, "https://api.spotify.com/v1" + path, p.getString("access", ""), "application/json", json);
        if (r.code == 401) p.edit().putLong("expires", 0).commit();
        return r;
    }

    private static Res http(String method, String url, String bearer, String type, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000); c.setReadTimeout(8000);
        c.setRequestMethod(method);
        if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
        if (!method.equals("GET") && (body != null || !method.equals("DELETE"))) {
            byte[] b = (body == null ? "" : body).getBytes(StandardCharsets.UTF_8);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", type);
            c.setFixedLengthStreamingMode(b.length);
            try (OutputStream o = c.getOutputStream()) { o.write(b); }
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) try (InputStream i = in) {
            byte[] buf = new byte[4096]; int n;
            while ((n = i.read(buf)) > 0) out.write(buf, 0, n);
        }
        return new Res(code, out.toString("UTF-8"));
    }
}
