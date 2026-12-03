package jny.downloadVideo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * 簡單的 HTTP 客戶端，帶有 User-Agent 與超時設定，
 * 用於抓取 m3u8 與影片分段位元串。
 */
public final class HlsClient {

    private static final Logger LOG = Logger.getLogger(HlsClient.class.getName());

    private final HttpClient client;

    public HlsClient() {
        this(HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build());
    }

    public HlsClient(HttpClient client) {
        this.client = client;
    }

    public String fetchText(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", Main.USER_AGENT)
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new RuntimeException("HTTP 錯誤 " + resp.statusCode() + " 抓取 " + url);
            }
            return resp.body();
        } catch (Exception e) {
            throw new RuntimeException("無法取得網頁內容: " + url, e);
        }
    }

    public byte[] fetchBytes(String url) {
        Exception lastError = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .header("User-Agent", Main.USER_AGENT)
                        .timeout(Duration.ofSeconds(90))
                        .GET()
                        .build();
                HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() != 200) {
                    throw new RuntimeException("HTTP 錯誤 " + resp.statusCode() + " 抓取 " + url);
                }
                return resp.body();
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
}
