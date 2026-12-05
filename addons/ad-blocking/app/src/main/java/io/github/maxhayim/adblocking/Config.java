package io.github.maxhayim.adblocking;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Which blocker, its address and login, in the app's own storage (backups are off). They arrive typed on the TV,
 * or as config.json pushed by install.sh, which is read once and deleted. The password is kept encrypted, with
 * the key in the Android Keystore.
 */
final class Config {
    private static final String TAG = "AdBlocking";
    static final String PUSHED = "config.json";

    final Blocker.Kind kind;
    final String url;
    /** AdGuard Home only. */
    final String user;
    /** Pi-hole v6: the web or app password. Pi-hole v5: the API token. AdGuard Home: the password. */
    final String password;

    Config(Blocker.Kind kind, String url, String user, String password) {
        this.kind = kind;
        this.url = url;
        this.user = user;
        this.password = password;
    }

    /** A Pi-hole may have no password at all; AdGuard Home always has a login. */
    boolean complete() {
        return !url.isEmpty() && (kind == Blocker.Kind.PIHOLE || !user.isEmpty());
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("server", Context.MODE_PRIVATE);
    }

    static Config load(Context c) {
        SharedPreferences p = prefs(c);
        Blocker.Kind k;
        try {
            k = Blocker.Kind.valueOf(p.getString("kind", "PIHOLE"));
        } catch (IllegalArgumentException e) {
            k = Blocker.Kind.PIHOLE;
        }
        return new Config(k, p.getString("url", ""), p.getString("user", ""), secret(p, "password"));
    }

    /** What is stored for a key: the URL normalized, the user name trimmed, the password exactly as typed. */
    static String clean(String key, String value) {
        if ("url".equals(key)) return Blocker.normalizeUrl(value);
        if (value == null) return "";
        return "password".equals(key) ? value : value.trim();
    }

    static void save(Context c, String key, String value) {
        String v = clean(key, value);
        // The password never rests in the preferences in the clear, not for a moment it can avoid.
        if ("password".equals(key) && !v.isEmpty()) v = encrypt(v);
        prefs(c).edit().putString(key, v).apply();
    }

    /** Takes a pushed config.json ({"kind": "pihole"|"adguard", "url", "user", "password"}), and deletes it. */
    static boolean importPushed(Context c) {
        File dir = c.getExternalFilesDir(null);
        File f = dir == null ? null : new File(dir, PUSHED);
        if (f == null || !f.isFile()) return false;
        try {
            JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            if (o.has("kind")) save(c, "kind", "adguard".equalsIgnoreCase(o.optString("kind")) ? "ADGUARD" : "PIHOLE");
            for (String k : new String[]{"url", "user", "password"}) if (o.has(k)) save(c, k, o.optString(k));
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    /**
     * The password as it is kept now: encrypted with a key the Android Keystore holds, so the key never
     * sits in the app's files (the same shape as the tv-hub add-on's SecureStore). Values saved before
     * that came in the clear: they are read as they are, encrypted, and the plain copy dropped, so
     * nobody who already set a password is asked for it again.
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
        Log.w(TAG, "stored password could not be read, it has to be typed again");
        p.edit().remove(key).apply();
        return "";
    }

    private static final String ALIAS = "adblocking_login";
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
                Log.w(TAG, "Keystore unavailable, keeping the password in private storage only", e);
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
            Log.w(TAG, "could not read the stored password", e);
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
