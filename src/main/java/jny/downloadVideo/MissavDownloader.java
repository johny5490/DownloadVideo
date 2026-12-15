package jny.downloadVideo;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.firefox.FirefoxDriver;
import org.openqa.selenium.firefox.FirefoxOptions;

import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Missav 網站影片下載器。
 *
 * Missav 沒有提供「片源」清單，但有畫質選項；這裡直接抓取該影片的 HLS m3u8，
 * 未指定畫質時使用最好的畫質（Master Playlist 中頻寬最高者）。
 *
 * 使用方式：
 *   main 內固定 url / quality / output / manualSource 後直接執行
 *   String url = "<movie page url>";
 *   String quality = null; // 不指定 → 自動選最好的畫質
 *   String output = "<output file>";
 *   String manualSource = null; // 可填寫完整 m3u8 URL
 */
public final class MissavDownloader {

    private static final Logger LOG = createFileLogger();

    private static final Pattern HLS_URL_PATTERN = Pattern.compile("https?://[^\\s'\"<>]+\\.m3u8");

    /** 透過 headless browser 取得並快取的 HLS m3u8 內容（key: m3u8 URL）。 */
    private static final java.util.Map<String, String> BROWSER_M3U8_CACHE = new java.util.HashMap<>();
    private static JavascriptExecutor BROWSER_JS = null;
    private static WebDriver BROWSER_DRIVER = null;

    /** Dean Edwards 混淆 eval 開頭 marker 與結尾固定字串。 */
    private static final String EVAL_MARKER = "eval(function(p,a,c,k,e,d){";
    private static final String EVAL_BODY_END = "return p}";

    private static final String DEFAULT_URL = "https://missav.ai/mida-409-chinese-subtitle";
    private static final String DEFAULT_OUTPUT = "MIDA-409 我妻子回家三天，我和我繼女發生了一生難忘的性關係，她發育完全，正值熟透，任我享用-三木環奈.mp4";
    private static final int BROWSER_FETCH_BATCH_SIZE = 50;

    /** 使用 UTF-8 寫入的 Log Handler。 */
    private static final class Utf8FileHandler extends Handler {
        private final Path file;
        private Writer writer;

        Utf8FileHandler(Path file) throws IOException {
            this.file = file;
            this.writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }

        @Override
        public void publish(LogRecord record) {
            synchronized (this) {
                if (writer == null) {
                    return;
                }
                try {
                    writer.write(getFormatter().format(record));
                    writer.write(System.lineSeparator());
                    writer.flush();
                } catch (IOException e) {
                    // ignore
                }
            }
        }

        @Override
        public void flush() {
            if (writer != null) {
                try {
                    writer.flush();
                } catch (IOException e) {
                    // ignore
                }
            }
        }

        @Override
        public void close() {
            if (writer != null) {
                try {
                    writer.close();
                } catch (IOException e) {
                    // ignore
                }
                writer = null;
            }
        }
    }

    private static Logger createFileLogger() {
        try {
            Path logDir = Path.of("log").toAbsolutePath().normalize();
            Files.createDirectories(logDir);
            Path logPath = logDir.resolve("Missav-" + java.time.LocalDate.now() + ".log");
            Utf8FileHandler handler = new Utf8FileHandler(logPath);
            handler.setFormatter(new SimpleFormatter());
            Logger logger = Logger.getLogger(MissavDownloader.class.getName());
            logger.setUseParentHandlers(false);
            logger.addHandler(handler);
            logger.setLevel(Level.INFO);
            return logger;
        } catch (Exception e) {
            return Logger.getLogger(MissavDownloader.class.getName());
        }
    }

    private MissavDownloader() {
    }

    public static void main(String[] args) {
        // TODO: 之後可以改成根據 args 傳入，這裡先寫死範例參數
        String url = "https://missav.ai/dm55/adn-549-chinese-subtitle";
        String quality = null; // 不指定 → 自動選最好的畫質
        String output = "ADN-549 女兒時隔許久回到娘家，她是我喜歡的女人，所以我舔遍了她的全身，強暴了她-白都四季.mp4";
        String manualSource = null;
        try {
            run(url, quality, output, manualSource);
        } catch (Throwable t) {
            LOG.log(Level.SEVERE, "下載失敗", t);
            System.exit(1);
        } finally {
            closeBrowser();
        }
    }

    public static void run(String url, String quality, String output, String manualSource) throws Exception {
        LOG.info("目標網址: " + url);
        if (quality != null) {
            LOG.info("指定畫質: " + quality);
        }
        if (manualSource != null && !manualSource.isBlank()) {
            LOG.info("手動指定來源: " + manualSource);
        }

        List<String> candidates;
        if (manualSource != null && !manualSource.isBlank()) {
            candidates = new ArrayList<>();
            candidates.add(manualSource.trim());
        } else {
            candidates = new ArrayList<>();
            try {
                String html = new HlsClient().fetchText(url, HlsClient.browserHeaders(url));
                candidates = extractHlsUrls(html);
            } catch (Exception e) {
                LOG.warning("HTTP 抓取 Missav 頁面失敗，改用 headless browser 取得 HLS 來源: " + e.getMessage());
            }
            if (candidates.isEmpty()) {
                candidates = extractHlsUrlsViaBrowser(url);
            }
        }

        if (candidates.isEmpty()) {
            throw new IllegalStateException("找不到 HLS m3u8（Missav 網站沒有片源清單，但應該有影片播放清單）: " + url);
        }

        List<String> orderedCandidates;
        if (manualSource != null && !manualSource.isBlank()) {
            orderedCandidates = candidates;
        } else {
            orderedCandidates = orderCandidatesByQuality(candidates, quality);
        }

        LOG.info("找到 " + orderedCandidates.size() + " 個 HLS 候選來源:");
        for (String u : orderedCandidates) {
            LOG.info("  HLS 候選: " + u);
        }

        Exception lastError = null;
        for (String hlsUrl : orderedCandidates) {
            try {
                LOG.info("嘗試 HLS 來源: " + hlsUrl);
                Path result = downloadHls(new HlsClient(), hlsUrl, quality, output, url);
                LOG.info("下載完成: " + result);
                return;
            } catch (Exception e) {
                lastError = e;
                LOG.warning("HLS 來源 " + hlsUrl + " 下載失敗，將嘗試下一個來源：" + e.getMessage());
            }
        }
        throw new RuntimeException("所有可用的 HLS 來源皆下載失敗", lastError);
    }

    /**
     * 依畫質排序 HLS 候選來源（由高到低），未指定畫質時優先嘗試最高畫質；
     * 有指定畫質時只保留對應畫質（未命中則保留全部候選）。
     * Missav 的候選來源為 Media Playlist（URL 內含解析度，如 /640x360/video.m3u8 或 /720p/video.m3u8）。
     */
    private static List<String> orderCandidatesByQuality(List<String> candidates, String quality) {
        List<String> ordered = new ArrayList<>(candidates);
        ordered.sort((a, b) -> Integer.compare(orderCandidateHeight(b), orderCandidateHeight(a)));
        if (quality != null && !quality.isBlank()) {
            int targetHeight = orderParseQualityHeight(quality);
            if (targetHeight > 0) {
                List<String> filtered = new ArrayList<>();
                for (String u : ordered) {
                    if (orderCandidateHeight(u) == targetHeight) {
                        filtered.add(u);
                    }
                }
                if (!filtered.isEmpty()) {
                    ordered = filtered;
                }
            }
        }
        return ordered;
    }

    /** 從 HLS URL 解析解析度高度（如 .../1280x720/video.m3u8 -> 720；.../720p/video.m3u8 -> 720）。 */
    private static int orderCandidateHeight(String url) {
        if (url == null) {
            return -1;
        }
        Matcher m = Pattern.compile("/([0-9]+)x([0-9]+)/").matcher(url);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(2));
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        Matcher m2 = Pattern.compile("/([0-9]+)p/").matcher(url);
        if (m2.find()) {
            try {
                return Integer.parseInt(m2.group(1));
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    /** 從 "720P" / "1080P" 等字串解析目標高度。 */
    private static int orderParseQualityHeight(String quality) {
        String q = quality.trim().toUpperCase();
        int pIndex = q.lastIndexOf("P");
        if (pIndex <= 0) {
            return -1;
        }
        try {
            return Integer.parseInt(q.substring(0, pIndex));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /**
     * 透過 headless browser（Firefox + Selenium）載入 Missav 頁面並取得 HLS 播放清單 URL。
     *
     * Missav 前後端皆擋 Cloudflare JS challenge（HTTP 層 403），
     * 因此用 headless browser 內執行 JS 取得 window.hls.levels 內的播放清單網址。
     *
     * @return HLS 候選清單（絕對 URL），依畫質由高到低排序
     */
    private static List<String> extractHlsUrlsViaBrowser(String pageUrl) throws Exception {
        LOG.info("使用 headless browser（Firefox）取得 Missav HLS 來源...");
        FirefoxOptions options = new FirefoxOptions();
        options.addArguments("-headless");
        WebDriver driver = new FirefoxDriver(options);
        try {
            driver.get(pageUrl);
            boolean cleared = false;
            for (int i = 0; i < 90; i++) {
                Thread.sleep(2000);
                String t = driver.getTitle();
                if (!t.toLowerCase().contains("just a moment") && !t.toLowerCase().contains("challenge")) {
                    cleared = true;
                    break;
                }
            }
            if (!cleared) {
                throw new IllegalStateException("Cloudflare 驗證未通過，無法取得 HLS 來源: " + driver.getTitle());
            }
            JavascriptExecutor js = (JavascriptExecutor) driver;
            BROWSER_JS = js;
            BROWSER_DRIVER = driver;
            List<String> urls = new ArrayList<>();
            for (int i = 0; i < 90; i++) {
                Thread.sleep(2000);
                List<?> levels = (List<?>) js.executeScript("return window.hls ? window.hls.levels : null;");
                if (levels != null && !levels.isEmpty()) {
                    for (Object levelObj : levels) {
                        Map<?, ?> level = (Map<?, ?>) levelObj;
                        Object urlVal = level.get("url");
                        String u = null;
                        if (urlVal instanceof String s) {
                            u = s;
                        } else if (urlVal instanceof List<?> list) {
                            for (Object o : list) {
                                if (o instanceof String s2) {
                                    u = s2;
                                    break;
                                }
                            }
                        }
                        if (u != null && !u.isBlank() && !urls.contains(u)) {
                            urls.add(u);
                        }
                    }
                    break;
                }
            }
            if (urls.isEmpty()) {
                throw new IllegalStateException("Browser 未取得到任何 HLS 播放清單");
            }
            // 在 browser 內用 fetch 取得每個播放清單的內容（token 與 cookies 由 browser 取得的版本有效）
            java.util.Map<String, String> contents = new java.util.LinkedHashMap<>();
            for (String u : urls) {
                try {
                    Object text = js.executeScript("return fetch(arguments[0]).then(function(r){ return r.text(); });", u);
                    if (text instanceof String s && !s.isBlank()) {
                        BROWSER_M3U8_CACHE.put(u, s);
                        contents.put(u, s);
                        LOG.info("Browser 取得 HLS 內容成功: " + u);
                    }
                } catch (Exception e) {
                    LOG.warning("Browser 取得 HLS 內容失敗: " + u + " : " + e.getMessage());
                }
            }
            // 若候選是 Master Playlist，則解析內層 Media Playlist，也一併透過 browser 取得並快取
            for (java.util.Map.Entry<String, String> e : contents.entrySet()) {
                try {
                    URI baseUri = URI.create(e.getKey());
                    List<HlsParser.StreamInfo> streams = HlsParser.parseMaster(e.getValue(), baseUri);
                    for (HlsParser.StreamInfo st : streams) {
                        String mediaUrl = st.uri().toString();
                        if (BROWSER_M3U8_CACHE.containsKey(mediaUrl)) {
                            continue;
                        }
                        try {
                            Object mtext = js.executeScript("return fetch(arguments[0]).then(function(r){ return r.text(); });", mediaUrl);
                            if (mtext instanceof String ms && !ms.isBlank()) {
                                BROWSER_M3U8_CACHE.put(mediaUrl, ms);
                                LOG.info("Browser 取得 HLS 內容成功: " + mediaUrl);
                            }
                        } catch (Exception me) {
                            LOG.warning("Browser 取得 HLS 內容失敗: " + mediaUrl + " : " + me.getMessage());
                        }
                    }
                } catch (Exception ex) {
                    LOG.warning("Browser 解析 Master Playlist 失敗: " + e.getKey() + " : " + ex.getMessage());
                }
            }
            LOG.info("Browser 取得 " + urls.size() + " 個 HLS 候選來源:");
            for (String u : urls) {
                LOG.info("  HLS 候選(browser): " + u);
            }
            return urls;
        } finally {
            // 不在此處關閉 browser；保留 session 給 downloadHls 後續使用，
            // 統一由 MissavDownloader.closeBrowser() 關閉。
        }
    }

    /**
     * 下載指定 HLS 網址的影片；Master Playlist 依畫質選擇（quality 未指定時選最高畫質）。
     * Missav 沒有片源清單，這裡收到的是播放清單（或手動指定的 m3u8），直接下載並合併。
     */
    static Path downloadHls(HlsClient client, String hlsUrl, String quality, String output, String refererUrl) throws Exception {
        LOG.info("選擇 HLS 片源: " + hlsUrl);
        String mediaContent = fetchM3u8(client, hlsUrl, refererUrl);
        URI baseUri = URI.create(hlsUrl);
        List<HlsParser.StreamInfo> mediaStreams = HlsParser.parseMaster(mediaContent, baseUri);
        String mediaUrl = hlsUrl;
        if (!mediaStreams.isEmpty()) {
            // 來源本身是 Master Playlist，需要再選取一個 Media Playlist
            HlsParser.StreamInfo stream = HlsParser.chooseBest(mediaStreams, quality);
            mediaUrl = stream.uri().toString();
            LOG.info("選擇實際 HLS 片源: " + mediaUrl);
        }
        mediaContent = fetchM3u8(client, mediaUrl, refererUrl);
        URI mediaBaseUri = URI.create(mediaUrl);
        HlsParser.MediaPlaylist media = HlsParser.parseMedia(mediaContent, mediaBaseUri);

        Path tempRoot = Path.of("temp").toAbsolutePath().normalize();
        Files.createDirectories(tempRoot);
        Path tempDir = Files.createTempDirectory(tempRoot, "missav-download-");
        List<Path> segments = new ArrayList<>();
        try {
            byte[] iv = parseIv(media.keyIv());
            byte[] key = media.keyMethod() != null
                    ? fetchKey(client, mediaBaseUri, media.keyMethod(), media.keyUri(), refererUrl)
                    : null;
            List<String> segUrls = new ArrayList<>(media.segmentUris().size());
            for (String segUriStr : media.segmentUris()) {
                segUrls.add(mediaBaseUri.resolve(segUriStr).toString());
            }
            // 先 batch 用 browser 一次取多個分段（Promise.all），失敗再 fallback 逐檔；逐檔失敗再 fallback 到 Java client。
            List<byte[]> segDatas = new ArrayList<>(segUrls.size());
            for (int i = 0; i < segUrls.size(); i++) {
                segDatas.add(null);
            }
            if (!segUrls.isEmpty()) {
                try {
                    List<byte[]> batch = fetchSegmentsViaBrowserBatch(segUrls);
                    if (batch.size() != segUrls.size()) {
                        throw new IllegalStateException("批次取得分段數量不符: got " + batch.size() + ", want " + segUrls.size());
                    }
                    for (int i = 0; i < batch.size(); i++) {
                        segDatas.set(i, batch.get(i));
                    }
                } catch (Exception e) {
                    LOG.info("Browser 批次取得分段失敗，改用逐檔取得（失敗再 fallback 到 Java client）: " + e.getMessage());
                }
            }
            int segCount = media.segmentUris().size();
            for (int i = 0; i < segCount; i++) {
                byte[] data = segDatas.get(i);
                if (data == null) {
                    try {
                        // Missav 的分段在 Java client 會被 Cloudflare 擋（403，且重試慢），
                        // 優先用 browser session 的 fetch 取得（約快），失敗再 fallback 到 Java client。
                        data = fetchSegmentViaBrowser(segUrls.get(i));
                    } catch (Exception e) {
                        LOG.info("Browser 取得分段失敗，改用 Java client 取得內容: " + segUrls.get(i) + " (" + e.getMessage() + ")");
                        data = client.fetchBytes(segUrls.get(i), HlsClient.browserHeaders(refererUrl));
                    }
                }
                byte[] payload = data;
                if (media.keyMethod() != null) {
                    byte[] ivForSeg = ivForSegment(iv, i);
                    payload = decryptAes128(data, key, ivForSeg);
                }
                Path segFile = tempDir.resolve("seg_" + String.format("%06d", i) + ".ts");
                Files.write(segFile, payload);
                segments.add(segFile);
                LOG.info("已下載分段 " + (i + 1) + "/" + segCount);
            }

            LOG.info("使用 ffmpeg 合併影片...");
            Path outFile = Path.of(output).toAbsolutePath().normalize();
            Path parent = outFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmpOut = tempDir.resolve("output.mp4");
            FfmpegMerger.merge(segments, tmpOut);
            Files.move(tmpOut, outFile, StandardCopyOption.REPLACE_EXISTING);
            LOG.info("下載完成: " + outFile);
            return outFile;
        } finally {
            // 清理暫存目錄（合併完成或失敗都清理）
            try {
                Files.deleteIfExists(tempDir.resolve("output.mp4"));
            } catch (Exception ignored) {
                // ignore
            }
            for (Path p : segments) {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                    // ignore
                }
            }
            try {
                Files.deleteIfExists(tempDir);
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    /**
     * 抓取文字內容（m3u8 / key 內容等）；先嘗試 Java client，失敗時改用 headless browser 快取的內容。
     */
    private static String fetchTextCached(HlsClient client, String url, String refererUrl) throws Exception {
        try {
            return client.fetchText(url, HlsClient.browserHeaders(refererUrl));
        } catch (Exception e) {
            String cached = BROWSER_M3U8_CACHE.get(url);
            if (cached != null) {
                LOG.info("使用 browser 快取的內容: " + url);
                return cached;
            }
            throw e;
        }
    }

    /**
     * 抓取二進位內容（分段位元串等）；先嘗試 Java client，失敗時改用 headless browser 快取的內容。
     */
    private static byte[] fetchBytesCached(HlsClient client, String url, String refererUrl) throws Exception {
        try {
            return client.fetchBytes(url, HlsClient.browserHeaders(refererUrl));
        } catch (Exception e) {
            String cached = BROWSER_M3U8_CACHE.get(url);
            if (cached != null) {
                LOG.info("使用 browser 快取的內容: " + url);
                byte[] b = hexBytes(cached.trim());
                if (b.length == 16) {
                    return b;
                }
                try {
                    byte[] b64 = java.util.Base64.getDecoder().decode(cached.trim());
                    if (b64.length == 16) {
                        return b64;
                    }
                } catch (Exception ignored) {
                    // ignore
                }
            }
            throw e;
        }
    }

    /**
     * 抓取 HLS m3u8 內容；先嘗試 Java client，失敗時改用 headless browser 快取的內容。
     */
    private static String fetchM3u8(HlsClient client, String hlsUrl, String refererUrl) throws Exception {
        return fetchTextCached(client, hlsUrl, refererUrl);
    }

    /**
     * 透過 headless browser 取得指定 URL 的二進位內容（分段位元串等）。
     * 需在 browser session 仍存活的階段呼叫。
     */
    private static byte[] fetchSegmentViaBrowser(String url) throws Exception {
        if (BROWSER_JS == null) {
            throw new IllegalStateException("Browser 尚未初始化，無法取得分段內容: " + url);
        }
        Object b64 = BROWSER_JS.executeScript(
                "return fetch(arguments[0]).then(function(r){ return r.arrayBuffer(); }).then(function(b){"
                        + "var u8 = new Uint8Array(b); var s = '';"
                        + "for (var i = 0; i < u8.length; i++) { s += String.fromCharCode(u8[i]); }"
                        + "return btoa(s); });",
                url);
        if (!(b64 instanceof String bs) || bs == null || bs.isBlank()) {
            throw new IllegalStateException("Browser 未能取得分段內容: " + url);
        }
        try {
            return java.util.Base64.getDecoder().decode(bs.trim());
        } catch (Exception e) {
            throw new IllegalStateException("Browser 取得分段內容解碼失敗: " + url, e);
        }
    }

    /**
     * 批次取得多個分段的位元串（透過 browser，使用 Promise.all 一次取完）。
     * 回傳 List，與傳入的 urls 順序對應、每筆皆為解密前的分段位元串。
     */
    private static List<byte[]> fetchSegmentsViaBrowserBatch(List<String> urls) throws Exception {
        List<byte[]> out = new ArrayList<>();
        if (urls == null || urls.isEmpty()) {
            return out;
        }
        int i = 0;
        while (i < urls.size()) {
            int end = Math.min(i + BROWSER_FETCH_BATCH_SIZE, urls.size());
            List<String> chunk = new ArrayList<>(urls.subList(i, end));
            String script = buildBrowserFetchAllScript(chunk);
            Object result = BROWSER_JS.executeScript(script, chunk.toArray());
            List<byte[]> batch = parseBrowserFetchAllResult(result, chunk.size());
            out.addAll(batch);
            i = end;
        }
        return out;
    }

    /** 組出一次性批次取得多個 URL 位元串的 JS script（Promise.all）。 */
    private static String buildBrowserFetchAllScript(List<String> urls) {
        StringBuilder sb = new StringBuilder();
        sb.append("return Promise.all([");
        for (int i = 0; i < urls.size(); i++) {
            if (i > 0) {
                sb.append(",");
            }
            String u = urls.get(i);
            sb.append("fetch(").append(jsString(u)).append(")")
              .append(".then(function(r){ return r.arrayBuffer(); }).then(function(b){")
              .append("var u8 = new Uint8Array(b); var s = '';")
              .append("for (var j = 0; j < u8.length; j++) { s += String.fromCharCode(u8[j]); }")
              .append("return btoa(s); })");
        }
        sb.append("]);");
        return sb.toString();
    }

    /** 解析 browser batch 回傳結果（List<Object>，元素為 base64 String）。 */
    @SuppressWarnings("unchecked")
    private static List<byte[]> parseBrowserFetchAllResult(Object result, int expectedCount) {
        if (!(result instanceof List<?> list)) {
            throw new IllegalStateException("Browser 批次取得分段結果格式異常: " + result);
        }
        if (list.size() != expectedCount) {
            throw new IllegalStateException("Browser 批次取得分段數量不符: got " + list.size() + ", want " + expectedCount);
        }
        List<byte[]> out = new ArrayList<>(list.size());
        for (Object o : list) {
            if (!(o instanceof String s) || s == null || s.isBlank()) {
                throw new IllegalStateException("Browser 批次取得分段內容缺失");
            }
            try {
                out.add(java.util.Base64.getDecoder().decode(s.trim()));
            } catch (Exception e) {
                throw new IllegalStateException("Browser 批次取得分段解碼失敗", e);
            }
        }
        return out;
    }

    /** 將 Java 字串轉為 JS string literal（含跳脫）。 */
    private static String jsString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.append('"').toString();
    }

    /** 關閉 headless browser session。 */
    private static void closeBrowser() {
        try {
            if (BROWSER_DRIVER != null) {
                BROWSER_DRIVER.quit();
            }
        } catch (Exception ignored) {
            // ignore
        }
        BROWSER_DRIVER = null;
        BROWSER_JS = null;
    }

    private static byte[] fetchKey(HlsClient client, URI baseUri, String method, String keyUriStr, String refererUrl) throws Exception {
        if (!"AES-128".equalsIgnoreCase(method == null ? "" : method.trim())) {
            throw new IllegalStateException("不支援的加密方式: " + method);
        }
        if (keyUriStr == null || keyUriStr.isBlank()) {
            throw new IllegalStateException("#EXT-X-KEY 未指定金鑰位置");
        }
        String uriAttr = keyUriStr.trim();
        if (uriAttr.startsWith("data:") || !uriAttr.contains("://")) {
            // 金鑰內容可能以 base64 字串提供
            try {
                byte[] b = java.util.Base64.getDecoder().decode(uriAttr);
                if (b.length == 16) {
                    return b;
                }
            } catch (Exception ignored) {
                // ignore
            }
        }
        URI keyUri = URI.create(uriAttr);
        String resolved = keyUri.isAbsolute() ? keyUri.toString() : baseUri.resolve(keyUri).toString();
        return fetchBytesCached(client, resolved, refererUrl);
    }

    private static byte[] parseIv(String ivAttr) {
        if (ivAttr == null || ivAttr.isBlank()) {
            return new byte[16];
        }
        String v = ivAttr.trim();
        if (v.toLowerCase().startsWith("0x") || v.toLowerCase().startsWith("0X")) {
            return hexBytes(v.substring(2));
        }
        boolean hex = v.matches("^[0-9a-fA-F]+$") && v.length() > 0;
        if (hex) {
            return hexBytes(v);
        }
        try {
            return java.util.Base64.getDecoder().decode(v);
        } catch (Exception e) {
            return hexBytes(v);
        }
    }

    private static byte[] hexBytes(String hex) {
        String h = hex.replace("0x", "").replace("0X", "").replace("-", "").replace(":", "");
        byte[] out = new byte[h.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static byte[] ivForSegment(byte[] baseIv, long segmentIndex) {
        java.math.BigInteger ivVal = new java.math.BigInteger(1, baseIv);
        java.math.BigInteger segIv = ivVal.add(java.math.BigInteger.valueOf(segmentIndex)
                .multiply(java.math.BigInteger.valueOf(16)));
        byte[] tmp = segIv.toByteArray();
        byte[] fixed = new byte[16];
        int copy = Math.min(tmp.length, 16);
        for (int k = 0; k < copy; k++) {
            fixed[16 - copy + k] = tmp[k];
        }
        return fixed;
    }

    private static byte[] decryptAes128(byte[] data, byte[] key, byte[] iv) throws Exception {
        if (key == null || key.length != 16) {
            throw new IllegalStateException("AES-128 金鑰長度不正確: " + (key == null ? 0 : key.length));
        }
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(data);
    }

    /**
     * 從頁面 HTML 中掃描所有 Dean Edwards 混淆 eval，解碼後收集所有 HLS m3u8 網址。
     */
    private static List<String> extractHlsUrls(String html) {
        List<String> urls = new ArrayList<>();
        if (html == null) {
            return urls;
        }
        int idx = 0;
        while (true) {
            int start = html.indexOf(EVAL_MARKER, idx);
            if (start < 0) {
                break;
            }
            int bodyEnd = html.indexOf(EVAL_BODY_END, start);
            if (bodyEnd < 0) {
                break;
            }
            int afterBody = bodyEnd + EVAL_BODY_END.length();
            int openParen = html.indexOf("(", afterBody);
            if (openParen < 0) {
                idx = afterBody;
                continue;
            }
            int closeIdx = html.indexOf("})", openParen);
            if (closeIdx < 0) {
                break;
            }
            String args = html.substring(openParen + 1, closeIdx);
            String deobf = deobfuscateEvalArgs(args);
            if (deobf != null) {
                Matcher um = HLS_URL_PATTERN.matcher(deobf);
                while (um.find()) {
                    String u = um.group(0);
                    if (!urls.contains(u)) {
                        urls.add(u);
                    }
                }
            }
            idx = afterBody;
        }
        return urls;
    }

    /**
     * 解析 eval(function(p,a,c,k,e,d){...}(...) 的參數字串，
     * 回傳解碼後的字串；無法解析時回傳 null。
     *
     * 參數格式：'p',a,c,'tokens'.split('|'),0,{}
     */
    private static String deobfuscateEvalArgs(String args) {
        if (args == null) {
            return null;
        }
        // 第一個參數：以 ' 開頭的 Java 字串字面量
        int pEnd = stringEndIndex(args, 0);
        if (pEnd <= 0) {
            return null;
        }
        String pStr = unescapeJavaString(args.substring(1, pEnd - 1));
        int comma1 = args.indexOf(',', pEnd);
        int comma2 = args.indexOf(',', comma1 + 1);
        int comma3 = args.indexOf(',', comma2 + 1);
        if (comma1 < 0 || comma2 < 0 || comma3 < 0) {
            return null;
        }
        int a;
        int c;
        try {
            a = Integer.parseInt(args.substring(comma1 + 1, comma2).trim());
            c = Integer.parseInt(args.substring(comma2 + 1, comma3).trim());
        } catch (NumberFormatException e) {
            return null;
        }
        int tokenQuoteStart = args.indexOf('\'', comma3);
        int tokenQuoteEnd = stringEndIndex(args, tokenQuoteStart);
        if (tokenQuoteStart < 0 || tokenQuoteEnd < 0) {
            return null;
        }
        String tokenStr = args.substring(tokenQuoteStart + 1, tokenQuoteEnd - 1);
        String[] k = tokenStr.split("\\|", -1);
        try {
            return Deobfuscator.deobfuscate(pStr, a, c, k);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 從帶有開頭引號的字串位置，回傳結尾引號之後的索引（含）。
     */
    private static int stringEndIndex(String s, int quoteStart) {
        if (s == null || quoteStart < 0 || quoteStart >= s.length()) {
            return -1;
        }
        int i = quoteStart + 1;
        while (i < s.length()) {
            char ch = s.charAt(i);
            if (ch == '\\') {
                i += 2;
                continue;
            }
            if (ch == '\'') {
                return i + 1;
            }
            i++;
        }
        return -1;
    }

    private static String unescapeJavaString(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\\\", "\\").replace("\\'", "'");
    }
}