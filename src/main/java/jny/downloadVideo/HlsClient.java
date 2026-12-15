package jny.downloadVideo;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Map;
import java.util.logging.Logger;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 簡單的 HTTP 客戶端，帶有 User-Agent 與超時設定，用於抓取 m3u8 與影片分段位元串。
 *
 * 連線使用 HttpsURLConnection，並以程式內建的信任管理器（不驗證伺服器 SSL 憑證、
 * 不動 JVM KEYSTORE）建立 SSLContext，讓自簽 cert 或測試站台也能正常連線。
 */
public final class HlsClient {

    private static final Logger LOG = Logger.getLogger(HlsClient.class.getName());

    /** 內建 User-Agent（與瀏覽器一致的 Chrome 字串）。 */
    public static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    /** 未指定 Referer 時使用的預設瀏覽器頁面網址。 */
    public static final String DEFAULT_BROWSER_REFERRER = "https://javday.app/videos/PRED913/";

    /** 內建信任管理器：不驗證伺服器 SSL 憑證（適用測試站台 / 自簽 cert），不動 JVM KEYSTORE。 */
    private static final SSLContext SSL_CONTEXT = createSslContext();

    private final SSLSocketFactory sslSocketFactory;

    public HlsClient() {
        this(SSL_CONTEXT.getSocketFactory());
    }

    public HlsClient(SSLSocketFactory sslSocketFactory) {
        this.sslSocketFactory = sslSocketFactory;
    }

    /**
     * 依網址動態產生瀏覽器風格的請求 headers（Referer / Origin / Accept / Sec-Fetch-* headers）。
     */
    public static Map<String, String> browserHeaders(String refererUrl) {
        String referer = refererUrl == null || refererUrl.isBlank() ? DEFAULT_BROWSER_REFERRER : refererUrl;
        String origin = "https://javday.app";
        try {
            URI u = URI.create(referer);
            String host = u.getHost();
            if (host != null) {
                String scheme = (u.getScheme() == null || u.getScheme().isBlank()) ? "https" : u.getScheme();
                origin = scheme + "://" + host;
            }
        } catch (Exception ignored) {
            // 解析失敗時使用預設 origin
        }
        return Map.of(
                "Referer", referer,
                "Origin", origin,
                "Accept", "*/*",
                "Sec-Fetch-Dest", "video",
                "Sec-Fetch-Mode", "no-cors",
                "Sec-Fetch-Site", "cross-site");
    }

    private static SSLContext createSslContext() {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{ new X509TrustManager() {
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] c, String a) {}
            }}, null);
            return ctx;
        } catch (Exception e) {
            throw new IllegalStateException("無法建立 SSL Context", e);
        }
    }

    public String fetchText(String url) {
        return fetchText(url, null);
    }

    public String fetchText(String url, Map<String, String> headers) {
        try {
            HttpURLConnection conn = open(url, Duration.ofSeconds(30), headers);
            int status = conn.getResponseCode();
            if (status != 200) {
                throw new RuntimeException("HTTP 錯誤 " + status + " 抓取 " + url);
            }
            return readText(conn.getInputStream());
        } catch (Exception e) {
            throw new RuntimeException("無法取得網頁內容: " + url, e);
        }
    }

    public byte[] fetchBytes(String url) {
        return fetchBytes(url, null);
    }

    public byte[] fetchBytes(String url, Map<String, String> headers) {
        Exception lastError = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpURLConnection conn = open(url, Duration.ofSeconds(90), headers);
                int status = conn.getResponseCode();
                if (status != 200) {
                    throw new RuntimeException("HTTP 錯誤 " + status + " 抓取 " + url);
                }
                return readBytes(conn.getInputStream());
            } catch (Exception e) {
                lastError = e;
                if (attempt < 3) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        throw new RuntimeException("無法取得影片分段（已重試3次）: " + url, lastError);
    }

    private HttpURLConnection open(String url, Duration timeout, Map<String, String> headers) throws Exception {
        URL u = URI.create(url).toURL();
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        if (conn instanceof HttpsURLConnection https) {
            https.setSSLSocketFactory(sslSocketFactory);
            https.setHostnameVerifier((host, session) -> true);
        }
        conn.setConnectTimeout((int) timeout.toMillis());
        conn.setReadTimeout((int) timeout.toMillis());
        conn.setInstanceFollowRedirects(true);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("User-Agent", USER_AGENT);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        return conn;
    }

    private String readText(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private byte[] readBytes(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}