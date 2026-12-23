package org.hearthos.panel;

import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Cryptographically signed OTA update verifier & streaming downloader (GitHub Releases or LAN OTA).
 *
 * Security invariants:
 *   - Trust anchor is a compile-time pinned Ed25519 public key (NEVER mutable via LAN config!).
 *   - Rejects unsigned, tampered, wrong-hardware, or downgrade (versionCode < minVersionCode) manifests;
 *     download/install requires strictly newer versionCode > CURRENT_VERSION_CODE.
 *   - Enforces strict version string regex (prevents path traversal).
 *   - Streams APK directly to private temp file with running SHA-256 + 16 MB cap (zero heap spike).
 *   - Disables automatic redirects and explicitly validates every redirect hop against HTTPS/LAN policy.
 */
public final class OtaManager {
    public static final String CURRENT_VERSION = "0.11.0";
    public static final int CURRENT_VERSION_CODE = 1100;
    public static final String TARGET_HARDWARE = "SAWD-0A1XX10EU1";
    // Compile-time pinned Ed25519 release public key for DeviaVir/hearth-os
    public static final String PINNED_RELEASE_PUBKEY_HEX =
            "7cfc03e92ce5981ad88f867e88f1463bf90064123dedce7e1ed5f899c224685c";
    private static final int MAX_MANIFEST_BYTES = 65536;
    private static final int MAX_APK_BYTES = 16 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 3;

    public static final class VerifiedManifest {
        public final String version;
        public final int versionCode;
        public final String apkUrl;
        public final String apkSha256;
        public final long apkSize;
        public final String releaseNotes;

        public VerifiedManifest(String version, int versionCode, String apkUrl, String apkSha256, long apkSize, String releaseNotes) {
            this.version = version;
            this.versionCode = versionCode;
            this.apkUrl = apkUrl;
            this.apkSha256 = apkSha256;
            this.apkSize = apkSize;
            this.releaseNotes = releaseNotes;
        }
    }

    private final HearthConfig cfg;
    private final File stateDir;

    public OtaManager(HearthConfig cfg, File stateDir) {
        this.cfg = cfg;
        this.stateDir = stateDir;
    }

    public static boolean isValidSemver(String v) {
        if (v == null || v.isEmpty() || v.length() > 24) return false;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (!((c >= '0' && c <= '9') || c == '.' || c == '-' || (c >= 'a' && c <= 'z'))) {
                return false;
            }
        }
        return !v.contains("..");
    }

    public static VerifiedManifest verifySignedManifestJson(String rawJson, String publicKeyHex, int minVersionCode) throws Exception {
        if (publicKeyHex == null || publicKeyHex.length() != 64) {
            throw new SecurityException("Missing or invalid 32-byte Ed25519 OTA public key");
        }
        JSONObject envelope = new JSONObject(rawJson);
        String payloadStr = envelope.getString("payload");
        String sigHex = envelope.getString("signature_ed25519_hex");

        byte[] pubKey = Ed25519Verifier.hexToBytes(publicKeyHex);
        byte[] sig = Ed25519Verifier.hexToBytes(sigHex);
        byte[] msg = payloadStr.getBytes(StandardCharsets.UTF_8);

        if (!Ed25519Verifier.verify(pubKey, msg, sig)) {
            throw new SecurityException("Ed25519 manifest signature verification FAILED");
        }

        JSONObject payload = new JSONObject(payloadStr);
        String hw = payload.optString("hardware", "");
        String board = payload.optString("board", "");
        if (!TARGET_HARDWARE.equals(hw) || !"k400_mt6580_32_n".equals(board)) {
            throw new SecurityException("Manifest hardware/board mismatch: " + hw + "/" + board);
        }
        String version = payload.getString("version");
        if (!isValidSemver(version)) {
            throw new SecurityException("Invalid version string in manifest");
        }
        int vc = payload.optInt("version_code", 0);
        if (vc < minVersionCode) {
            throw new SecurityException("Downgrade rejected: manifest version_code=" + vc + " < min=" + minVersionCode);
        }
        JSONObject apk = payload.getJSONObject("apk");
        String apkSha = apk.getString("sha256").trim();
        long apkSize = apk.optLong("size", -1L);
        if (!apkSha.matches("^[0-9a-fA-F]{64}$")) {
            throw new SecurityException("Invalid APK SHA-256 hex in manifest");
        }
        if (apkSize <= 0L || apkSize > MAX_APK_BYTES) {
            throw new SecurityException("Invalid APK size in manifest: " + apkSize);
        }
        return new VerifiedManifest(
                version,
                vc,
                apk.getString("url"),
                apkSha,
                apkSize,
                payload.optString("notes", "")
        );
    }

    public VerifiedManifest checkForUpdate() throws Exception {
        return checkForUpdateFromUrl(cfg.otaManifestUrl);
    }

    public VerifiedManifest checkForUpdateFromUrl(String manifestUrl) throws Exception {
        String targetUrl = (manifestUrl == null || manifestUrl.trim().isEmpty())
                ? cfg.otaManifestUrl : manifestUrl.trim();
        byte[] raw = httpGetBytesWithValidatedRedirects(targetUrl, 8000, MAX_MANIFEST_BYTES);
        return verifySignedManifestJson(
                new String(raw, StandardCharsets.UTF_8), PINNED_RELEASE_PUBKEY_HEX, CURRENT_VERSION_CODE);
    }

    /** Streams APK directly to disk with running SHA-256 verification and strict anti-downgrade check. */
    public File downloadAndVerifyArtifact(VerifiedManifest manifest) throws Exception {
        if (manifest.versionCode <= CURRENT_VERSION_CODE) {
            throw new SecurityException("Update must have strictly newer versionCode > " + CURRENT_VERSION_CODE);
        }
        if (stateDir == null) throw new IllegalStateException("Missing stateDir");
        if (!stateDir.exists()) stateDir.mkdirs();

        HttpURLConnection conn = openValidatedConnection(manifest.apkUrl, 20_000);
        File tmp = File.createTempFile("ota-dl-", ".tmp", stateDir);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long total = 0L;
            try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_APK_BYTES) {
                        throw new SecurityException("OTA artifact exceeded 16 MB cap");
                    }
                    md.update(buf, 0, n);
                    fos.write(buf, 0, n);
                }
                fos.getFD().sync();
            }
            if (manifest.apkSize > 0 && total != manifest.apkSize) {
                throw new SecurityException("Artifact size mismatch: expected=" + manifest.apkSize + " actual=" + total);
            }
            String actualSha = bytesToHex(md.digest());
            if (!actualSha.equalsIgnoreCase(manifest.apkSha256)) {
                throw new SecurityException("Artifact SHA-256 mismatch");
            }
            // M28: Clean up prior staged APKs to prevent eMMC buildup
            File[] existing = stateDir.listFiles();
            if (existing != null) {
                for (File f : existing) {
                    if (f.getName().startsWith("ota-staged-") && f.getName().endsWith(".apk")) f.delete();
                }
            }
            File staged = new File(stateDir, "ota-staged-" + manifest.version + ".apk");
            if (!tmp.renameTo(staged)) {
                throw new IllegalStateException("Atomic stage rename failed");
            }
            tmp = null;
            return staged;
        } finally {
            conn.disconnect();
            if (tmp != null) tmp.delete();
        }
    }

    public static void validateOtaUrl(String urlStr) throws Exception {
        URL u = new URL(urlStr);
        String proto = u.getProtocol();
        if ("https".equalsIgnoreCase(proto)) return;
        if ("http".equalsIgnoreCase(proto)) {
            // M29: Plaintext LAN HTTP OTA requires a literal private IPv4 address (no DNS rebinding!)
            if (CastClient.isLanIpv4(u.getHost())) {
                return;
            }
        }
        throw new SecurityException("OTA URL must use HTTPS (or literal private LAN IPv4 HTTP): " + urlStr);
    }

    public void markControlLoopHealthy() {
        if (stateDir == null) return;
        File target = new File(stateDir, "boot_healthy");
        File tmp = null;
        try {
            tmp = File.createTempFile("boot-ok-", ".tmp", stateDir);
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write((CURRENT_VERSION + ":" + CURRENT_VERSION_CODE + "\n").getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            if (!tmp.renameTo(target)) tmp.delete();
        } catch (Exception ignored) {
            if (tmp != null) tmp.delete();
        }
    }

    public static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return bytesToHex(md.digest(data));
    }

    private static String bytesToHex(byte[] digest) {
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    private static HttpURLConnection openValidatedConnection(String initialUrl, int timeoutMs) throws Exception {
        String curUrl = initialUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            validateOtaUrl(curUrl);
            HttpURLConnection conn = (HttpURLConnection) new URL(curUrl).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new IllegalStateException("Redirect missing Location");
                curUrl = new URL(new URL(curUrl), loc).toString();
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                throw new IllegalStateException("HTTP " + code);
            }
            return conn;
        }
        throw new SecurityException("Too many OTA redirects");
    }

    private static byte[] httpGetBytesWithValidatedRedirects(String urlStr, int timeoutMs, int maxBytes) throws Exception {
        HttpURLConnection conn = openValidatedConnection(urlStr, timeoutMs);
        try (InputStream is = conn.getInputStream(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                if (bos.size() + n > maxBytes) throw new SecurityException("OTA response exceeded size cap");
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            conn.disconnect();
        }
    }
}
