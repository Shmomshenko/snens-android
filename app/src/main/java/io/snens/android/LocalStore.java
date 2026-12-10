package io.snens.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import android.util.Base64;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.ECGenParameterSpec;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import org.json.*;

final class LocalStore {
    private static final String TOKEN_KEY = "snens-device-token";
    private static final String PAIR_KEY = "snens-client-identity";
    private final Context context;
    private final SharedPreferences prefs;

    LocalStore(Context context) {
        this.context = context.getApplicationContext();
        prefs = context.getSharedPreferences("device", Context.MODE_PRIVATE);
    }

    SnensApi load() throws Exception {
        String origin = prefs.getString("origin", "");
        if (origin.isEmpty()) return null;

        String token = "";
        String sealed = prefs.getString("token", "");
        if (!sealed.isEmpty()) {
            try {
                String[] parts = sealed.split(":", 2);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, tokenKey(), new GCMParameterSpec(128,
                        Base64.decode(parts[0], Base64.NO_WRAP)));
                cipher.updateAAD(origin.getBytes(StandardCharsets.UTF_8));
                token = new String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)),
                        StandardCharsets.UTF_8);
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                // A missing or invalidated key requires pairing again. Keep the offline profile.
            }
        }
        return new SnensApi(origin, prefs.getString("fingerprint", ""), origin.startsWith("http://"), token);
    }

    void save(SnensApi api) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, tokenKey());
        cipher.updateAAD(api.origin.getBytes(StandardCharsets.UTF_8));
        String iv = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP);
        String ciphertext = Base64.encodeToString(
                cipher.doFinal(api.token.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
        if (!prefs.edit().putString("origin", api.origin).putString("fingerprint", api.fingerprint)
                .putString("token", iv + ":" + ciphertext).commit()) {
            throw new IOException("Не удалось сохранить токен устройства");
        }
    }

    private KeyStore keyStore() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        return store;
    }

    private SecretKey tokenKey() throws Exception {
        SecretKey existing = (SecretKey) keyStore().getKey(TOKEN_KEY, null);
        if (existing != null) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(TOKEN_KEY,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    String publicKey() throws Exception {
        java.security.cert.Certificate certificate = keyStore().getCertificate(PAIR_KEY);
        PublicKey publicKey;
        if (certificate != null) {
            publicKey = certificate.getPublicKey();
        } else {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC,
                    "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(PAIR_KEY, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256).build());
            publicKey = generator.generateKeyPair().getPublic();
        }
        return Base64.encodeToString(publicKey.getEncoded(), Base64.NO_WRAP);
    }

    JSONArray list(SnensApi api) throws Exception {
        return new JSONArray(read(new File(profile(api), "sessions.json"), "[]"));
    }

    void saveList(SnensApi api, JSONArray sessions) throws IOException {
        write(new File(profile(api), "sessions.json"), sessions.toString());
    }

    JSONObject history(SnensApi api, String id) throws Exception {
        return new JSONObject(read(new File(session(api, id), "history.json"), "{}"));
    }

    void saveHistory(SnensApi api, String id, JSONObject history) throws IOException {
        write(new File(session(api, id), "history.json"), history.toString());
    }

    File attachment(SnensApi api, String id, String path) {
        return new File(session(api, id), "file-" + hash(path));
    }

    void download(SnensApi api, String id, JSONObject history) throws Exception {
        JSONArray messages = history.getJSONArray("messages");
        for (int i = 0; i < messages.length(); i++) {
            JSONArray parts = messages.getJSONObject(i).optJSONArray("parts");
            if (parts == null) continue;
            for (int j = 0; j < parts.length(); j++) {
                String path = parts.getJSONObject(j).optString("path");
                if (path.isEmpty()) continue;
                File target = attachment(api, id, path);
                if (target.isFile()) continue;
                AtomicFile atomic = new AtomicFile(target);
                FileOutputStream out = atomic.startWrite();
                try {
                    api.download(id, path, out);
                    atomic.finishWrite(out);
                } catch (Exception e) {
                    atomic.failWrite(out);
                    throw e;
                }
            }
        }
    }

    String draft(SnensApi api, String id) {
        return prefs.getString("draft-" + draftKey(api, id), "");
    }

    void saveDraft(SnensApi api, String id, String text) {
        prefs.edit().putString("draft-" + draftKey(api, id), text).apply();
    }

    File photo(SnensApi api, String id) {
        return new File(context.getFilesDir(), "photos/" + draftKey(api, id) + ".jpg");
    }

    private String draftKey(SnensApi api, String id) { return hash(api.origin + "\n" + id); }
    private File profile(SnensApi api) { return new File(context.getFilesDir(), "profiles/" + hash(api.origin)); }
    private File session(SnensApi api, String id) { return new File(profile(api), hash(id)); }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return android.util.Base64.encodeToString(digest, Base64.NO_WRAP | Base64.URL_SAFE | Base64.NO_PADDING);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static String read(File file, String fallback) throws IOException {
        if (!file.exists() && !new File(file.getPath() + ".bak").exists()) return fallback;
        return new String(new AtomicFile(file).readFully(), StandardCharsets.UTF_8);
    }

    private static void write(File file, String value) throws IOException {
        AtomicFile atomic = new AtomicFile(file);
        FileOutputStream out = atomic.startWrite();
        try {
            out.write(value.getBytes(StandardCharsets.UTF_8));
            atomic.finishWrite(out);
        } catch (IOException e) {
            atomic.failWrite(out);
            throw e;
        }
    }
}
