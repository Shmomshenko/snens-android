package io.snens.android;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.*;
import java.util.UUID;
import javax.net.ssl.*;
import org.json.*;

final class SnensApi {
    static final class HttpError extends IOException {
        final int status;
        HttpError(int status, String message) {
            super("HTTP " + status + (message.isEmpty() ? "" : " · " + message));
            this.status = status;
        }
    }

    interface Events {
        void opened();
        void receive(JSONObject event) throws Exception;
    }

    final String origin;
    final String fingerprint;
    final String token;
    private final SSLSocketFactory pinnedTls;

    SnensApi(String address, String fingerprint, boolean tunnel, String token) throws Exception {
        URI uri = URI.create(address.trim());
        String host = uri.getHost();
        String scheme = uri.getScheme();
        int port = uri.getPort();
        if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || port == 0 || port > 65535
                || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
            throw new IllegalArgumentException("Введите адрес сервера, например https://snens.example.org");
        }
        this.fingerprint = fingerprint.replace(":", "").replaceAll("\\s", "");
        if ("http".equals(scheme)) {
            if (!tunnel || !privateIpv4(host) || !this.fingerprint.isEmpty()) {
                throw new IllegalArgumentException("HTTP доступен по приватному IPv4 через VPN");
            }
        } else if (!"https".equals(scheme)) {
            throw new IllegalArgumentException("Укажите https:// или http:// для VPN");
        }
        if (!this.fingerprint.isEmpty() && !this.fingerprint.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("Введите SHA-256 отпечаток сертификата");
        }
        this.origin = scheme + "://" + uri.getRawAuthority().toLowerCase(java.util.Locale.ROOT);
        this.token = token;
        pinnedTls = this.fingerprint.isEmpty() ? null : pinnedFactory(this.fingerprint);
    }

    static boolean privateIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            if (!parts[i].matches("0|[1-9][0-9]{0,2}")) return false;
            octets[i] = Integer.parseInt(parts[i]);
            if (octets[i] > 255) return false;
        }
        return octets[0] == 10
                || (octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31)
                || (octets[0] == 192 && octets[1] == 168)
                || (octets[0] == 100 && octets[1] >= 64 && octets[1] <= 127);
    }

    private static SSLSocketFactory pinnedFactory(String fingerprint) throws GeneralSecurityException {
        byte[] expected = new byte[32];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) Integer.parseInt(fingerprint.substring(i * 2, i * 2 + 2), 16);
        }
        X509TrustManager trust = new X509TrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                throw new CertificateException("Client certificate is not expected");
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("Missing certificate");
                chain[0].checkValidity();
                try {
                    byte[] actual = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    if (!MessageDigest.isEqual(expected, actual)) {
                        throw new CertificateException("SHA-256 certificate fingerprint mismatch");
                    }
                } catch (NoSuchAlgorithmException e) {
                    throw new CertificateException(e);
                }
            }
        };
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new TrustManager[]{trust}, null);
        return ssl.getSocketFactory();
    }

    private HttpURLConnection connect(String path, String method) throws IOException {
        URL url = new URL(origin + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        if (conn instanceof HttpsURLConnection && pinnedTls != null) {
            HttpsURLConnection tls = (HttpsURLConnection) conn;
            tls.setSSLSocketFactory(pinnedTls);
            // The profile pins the exact leaf certificate, including when a LAN IP is absent from SAN.
            tls.setHostnameVerifier((host, session) -> host.equalsIgnoreCase(url.getHost()));
        }
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(6_000);
        conn.setReadTimeout(35_000);
        conn.setRequestMethod(method);
        if (!token.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + token);
        return conn;
    }

    JSONObject claim(String code, String name, String publicKey) throws Exception {
        return json("/v1/pair/claim", new JSONObject().put("code", code)
                .put("name", name).put("client_name", name).put("client_pubkey", publicKey));
    }

    JSONArray list() throws Exception { return json("/v1/sessions", null).getJSONArray("sessions"); }

    JSONObject create(String commandId) throws Exception {
        return json("/v1/sessions", new JSONObject().put("command_id", commandId).put("surface", "android"));
    }

    JSONObject history(String id) throws Exception { return json(session(id) + "/history", null); }

    boolean stop(String id) throws Exception {
        JSONObject session = json(session(id), null);
        if (session.isNull("run_id")) return false;
        json(session(id) + "/stop", new JSONObject().put("command_id", commandId())
                .put("run_id", session.getString("run_id")));
        return true;
    }

    void send(String id, String text, File photo, String commandId) throws Exception {
        JSONArray attachments = new JSONArray();
        if (photo != null) {
            String path = session(id) + "/attachments?filename=photo.jpg&command_id=" + commandId;
            HttpURLConnection conn = connect(path, "POST");
            try {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(photo.length());
                conn.setRequestProperty("Content-Type", "image/jpeg");
                try (OutputStream out = conn.getOutputStream(); InputStream in = new FileInputStream(photo)) {
                    copy(in, out);
                }
                check(conn);
                try (InputStream in = conn.getInputStream()) {
                    attachments.put(new JSONObject(read(in)).getString("attachment_id"));
                }
            } finally {
                conn.disconnect();
            }
        }
        json(session(id) + "/messages", new JSONObject().put("command_id", commandId)
                .put("text", text).put("attachment_ids", attachments));
    }

    void download(String id, String remote, OutputStream out) throws Exception {
        HttpURLConnection conn = connect(session(id) + "/file?path=" + encode(remote), "GET");
        try {
            check(conn);
            try (InputStream in = conn.getInputStream()) { copy(in, out); }
        } finally {
            conn.disconnect();
        }
    }

    void stream(String id, long cursor, Events events) throws Exception {
        HttpURLConnection conn = connect(session(id) + "/events?after=" + cursor, "GET");
        conn.setRequestProperty("Accept", "text/event-stream");
        // Periodic reconnect rechecks authorization even on engines that keep revoked streams open.
        long renewAt = System.nanoTime() / 1_000_000 + 60_000;
        try {
            check(conn);
            String contentType = conn.getContentType();
            if (contentType == null || !contentType.startsWith("text/event-stream")) {
                throw new IOException("Сервер не вернул поток SSE");
            }
            events.opened();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder data = new StringBuilder();
                String line;
                while (!Thread.currentThread().isInterrupted()
                        && (line = reader.readLine()) != null) {
                    if (line.isEmpty() && data.length() > 0) {
                        events.receive(new JSONObject(data.toString()));
                        data.setLength(0);
                    } else if (line.startsWith("data:")) {
                        if (data.length() > 0) data.append('\n');
                        String payload = line.substring(5);
                        data.append(payload.startsWith(" ") ? payload.substring(1) : payload);
                    }
                    if (System.nanoTime() / 1_000_000 >= renewAt) return;
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    private JSONObject json(String path, JSONObject body) throws Exception {
        HttpURLConnection conn = connect(path, body == null ? "GET" : "POST");
        try {
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(bytes.length);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = conn.getOutputStream()) { out.write(bytes); }
            }
            check(conn);
            try (InputStream in = conn.getInputStream()) { return new JSONObject(read(in)); }
        } finally {
            conn.disconnect();
        }
    }

    private static void check(HttpURLConnection conn) throws IOException {
        int status = conn.getResponseCode();
        if (status >= 200 && status < 300) return;
        String message = "";
        try (InputStream error = conn.getErrorStream()) {
            if (error != null) {
                byte[] prefix = new byte[4096];
                int count = error.read(prefix);
                if (count > 0) {
                    JSONObject detail = new JSONObject(new String(prefix, 0, count, StandardCharsets.UTF_8))
                            .optJSONObject("error");
                    if (detail != null) message = detail.optString("message");
                }
            }
        } catch (JSONException | IOException ignored) {
            // HTTP status is still available.
        }
        throw new HttpError(status, message);
    }

    private static String session(String id) throws Exception { return "/v1/sessions/" + encode(id); }
    private static String encode(String value) throws Exception { return URLEncoder.encode(value, "UTF-8"); }
    static String commandId() { return UUID.randomUUID().toString(); }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[8192];
        int count;
        while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(in, out);
        return out.toString("UTF-8");
    }
}
