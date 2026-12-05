package io.github.maxhayim.smarthome;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The server address, token and optional glance entity ids, in the app's own storage (backups are off). They
 * arrive typed on the TV, or as config.json pushed by install.sh, which is read once and deleted. The token is
 * kept encrypted, with the key in the Android Keystore.
 */
final class Config {
    private static final String TAG = "SmartHome";
    static final String PUSHED = "config.json";

    final String url;
    final String token;
    /** Entity ids for the glance header, in order; empty means auto-pick weather and fuel prices. */
    final List<String> glance;
    /** List rows to show, in this order within each section; empty means every supported entity. */
    final List<String> show;
    /** List rows to leave out: entity ids, or a prefix ending in '*' such as "scene.office_*". */
    final List<String> hide;
    /** Leave out rows Home Assistant reports as unavailable (and unknown, except scenes). */
    final boolean hideUnavailable;

    Config(String url, String token, List<String> glance) {
        this(url, token, glance, null, null, false);
    }

    Config(String url, String token, List<String> glance, List<String> show, List<String> hide, boolean hideUnavailable) {
        this.url = url;
        this.token = token;
        this.glance = Collections.unmodifiableList(glance == null ? Collections.emptyList() : glance);
        this.show = Collections.unmodifiableList(show == null ? Collections.emptyList() : show);
        this.hide = Collections.unmodifiableList(hide == null ? Collections.emptyList() : hide);
        this.hideUnavailable = hideUnavailable;
    }

    boolean complete() {
        return !url.isEmpty() && !token.isEmpty();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("server", Context.MODE_PRIVATE);
    }

    static Config load(Context c) {
        SharedPreferences p = prefs(c);
        return new Config(p.getString("url", ""), secret(p, "token"), readGlance(p.getString("glance", "")),
                readGlance(p.getString("show", "")), readGlance(p.getString("hide", "")),
                p.getBoolean("hide_unavailable", false));
    }

    private static void saveList(Context c, String key, List<String> ids) {
        prefs(c).edit().putString(key, joinGlance(ids)).apply();
    }

    static void saveUrl(Context c, String url) {
        prefs(c).edit().putString("url", Ha.normalizeUrl(url)).apply();
    }

    static void saveToken(Context c, String token) {
        // The token never rests in the preferences in the clear, not for a moment it can avoid.
        String v = token == null ? "" : token.trim();
        prefs(c).edit().putString("token", v.isEmpty() ? "" : encrypt(v)).apply();
    }

    static void saveGlance(Context c, List<String> ids) {
        prefs(c).edit().putString("glance", joinGlance(ids)).apply();
    }

    /**
     * Takes a pushed config.json ({"url": ..., "token": ..., "glance": [...], "show": [...], "hide": [...],
     * "hide_unavailable": true}) if there is one, and deletes it. Only the keys present change.
     */
    static boolean importPushed(Context c) {
        File dir = c.getExternalFilesDir(null);
        File f = dir == null ? null : new File(dir, PUSHED);
        if (f == null || !f.isFile()) return false;
        try {
            JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            if (o.has("url")) saveUrl(c, o.optString("url"));
            if (o.has("token")) saveToken(c, o.optString("token"));
            if (o.has("glance")) saveGlance(c, parseGlance(o.opt("glance")));
            if (o.has("show")) saveList(c, "show", parseGlance(o.opt("show")));
            if (o.has("hide")) saveList(c, "hide", parseGlance(o.opt("hide")));
            if (o.has("hide_unavailable")) {
                prefs(c).edit().putBoolean("hide_unavailable", o.optBoolean("hide_unavailable", false)).apply();
            }
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    static List<String> parseGlance(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof JSONArray) {
            JSONArray a = (JSONArray) raw;
            for (int i = 0; i < a.length(); i++) {
                String id = a.optString(i, "").trim();
                if (!id.isEmpty() && !out.contains(id)) out.add(id);
            }
        } else if (raw instanceof String) {
            out.addAll(readGlance((String) raw));
        }
        return out;
    }

    private static List<String> readGlance(String joined) {
        List<String> out = new ArrayList<>();
        if (joined == null || joined.isEmpty()) return out;
        for (String part : joined.split(",")) {
            String id = part.trim();
            if (!id.isEmpty() && !out.contains(id)) out.add(id);
        }
        return out;
    }

    private static String joinGlance(List<String> ids) {
        if (ids == null || ids.isEmpty()) return "";
        StringBuilder b = new StringBuilder();
        for (String id : ids) {
            if (id == null || id.trim().isEmpty()) continue;
            if (b.length() > 0) b.append(',');
            b.append(id.trim());
        }
        return b.toString();
    }

    /**
     * The token as it is kept now: encrypted with a key the Android Keystore holds, so the key never
     * sits in the app's files (the same shape as the tv-hub add-on's SecureStore). Values saved before
     * that came in the clear: they are read as they are, encrypted, and the plain copy dropped, so
     * nobody who already set a token is asked for it again.
     */
    private static String secret(SharedPreferences p, String key) {
        String stored = p.getString(key, "");
        if (stored.isEmpty()) return "";
        if (stored.startsWith("k:") || stored.startsWith("p:")) return decryptOrForget(p, key, stored);
        p.edit().putString(key, encrypt(stored)).apply();
        return stored;
    }

    private static String decryptOrForget(SharedPreferences p, String key, String stored) {
        String plain = decrypt(stored);
        if (plain != null) return plain;
        // The key is gone or the value is corrupt: drop it rather than fail on it every start.
        Log.w(TAG, "stored token could not be read, it has to be typed again");
        p.edit().remove(key).apply();
        return "";
    }

    private static final String ALIAS = "smarthome_token";
    private static volatile boolean keystoreBroken = false;

    /** The ciphertext with its IV, or the same value in base64 marked "p:" when the Keystore is broken. */
    private static String encrypt(String plain) {
        if (!keystoreBroken) {
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, key());
                byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
                byte[] all = new byte[c.getIV().length + ct.length];
                System.arraycopy(c.getIV(), 0, all, 0, c.getIV().length);
                System.arraycopy(ct, 0, all, c.getIV().length, ct.length);
                return "k:" + Base64.encodeToString(all, Base64.NO_WRAP);
            } catch (Exception e) {
                keystoreBroken = true;
                Log.w(TAG, "Keystore unavailable, keeping the token in private storage only", e);
            }
        }
        return "p:" + Base64.encodeToString(plain.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    private static String decrypt(String stored) {
        try {
            if (stored.startsWith("k:")) {
                byte[] all = Base64.decode(stored.substring(2), Base64.NO_WRAP);
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, all, 0, 12));
                return new String(c.doFinal(all, 12, all.length - 12), StandardCharsets.UTF_8);
            }
            if (stored.startsWith("p:")) {
                return new String(Base64.decode(stored.substring(2), Base64.NO_WRAP), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            Log.w(TAG, "could not read the stored token", e);
        }
        return null;
    }

    private static SecretKey key() throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        KeyStore.Entry entry = ks.getEntry(ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return g.generateKey();
    }
}
