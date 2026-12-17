package jny.downloadVideo;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Movieffm 系列（連續劇）影片下載器。
 *
 * 流程：
 *  1. 抓取連續劇網頁 HTML
 *  2. 從 HTML 的 videourls 陣列解析各集（name + url）
 *  3. 依 episode 字串（如 "01"）找出目標集的 HLS URL
 *  4. 抓取 HLS（Master Playlist → Media Playlist）、下載並解密各分段
 *  5. 使用 ffmpeg 將分段合併成 MP4
 *
 * main 內固定 url / manualSource / episode / output 後直接執行（範例使用佔位符）
 *   String url = "<drama page url>";
 *   String manualSource = ""; // 空白則以 episode 指定；也可填來源名稱（如 "01"）或片源代碼（如 "1" / "14"）
 *   String episode = "01";
 *   String output = episode + ".mp4";
 */
public final class MovieffmSeriesDownloader {

    private static final Logger LOG = createFileLogger();

    // ==================== Log Handler ====================

    private static final class Utf8FileHandler extends Handler {
        private final Path file;
        private java.io.Writer writer;

        Utf8FileHandler(Path file) throws IOException {
            this.file = file;
            this.writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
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
            if (writer == null) {
                return;
            }
            try {
                writer.flush();
            } catch (IOException ignored) {
            }
        }

        @Override
        public void close() {
            if (writer == null) {
                return;
            }
            try {
                writer.close();
            } catch (IOException ignored) {
            }
            writer = null;
        }
    }

    static Logger createFileLogger() {
        try {
            Path logDir = Path.of("log").toAbsolutePath().normalize();
            Files.createDirectories(logDir);
            Path logPath = logDir.resolve("MvffmSeries-" + java.time.LocalDate.now() + ".log");
            Utf8FileHandler handler = new Utf8FileHandler(logPath);
            handler.setFormatter(new SimpleFormatter());
            Logger logger = Logger.getLogger(MovieffmSeriesDownloader.class.getName());
            logger.setUseParentHandlers(false);
            logger.addHandler(handler);
            logger.setLevel(Level.INFO);
            return logger;
        } catch (Exception e) {
            return Logger.getLogger(MovieffmSeriesDownloader.class.getName());
        }
    }

    // ==================== main ====================

    public static void main(String[] args) {
        String url = "https://www.mvffm.net/drama/272247/";
        String manualSource = "14";
        String episode = "01";
        String output = episode + ".mp4";
        try {
            run(url, manualSource, episode, output);
        } catch (Throwable t) {
            LOG.log(Level.SEVERE, "下載失敗", t);
            System.exit(1);
        }
    }

    private static void run(String url, String manualSource, String episode, String output) throws Exception {
        LOG.info("目標網址: " + url);
        if (manualSource != null && !manualSource.isBlank()) {
            LOG.info("手動指定來源: " + manualSource);
        }
        if (episode != null && !episode.isBlank()) {
            LOG.info("指定集數: " + episode);
        }

        // 1. 抓取網頁 HTML（之後的 m3u8 / 分段 / 金鑰請求都以此頁為 Referer，與 MovieffmDownloader 相同）
        String html = fetchText(url);
        pageReferer = url;

        // 2. 解析片源群組（videourls 的每個子陣列 = 一組片源）與片源代碼（tables 的「片源 N」）
        List<List<String[]>> groups = parseSeriesGroups(html);
        List<Integer> codes = parseSourceCodes(html);
        List<String[]> eps = new ArrayList<>();
        for (List<String[]> g : groups) {
            eps.addAll(g);
        }
        if (eps.isEmpty()) {
            throw new IllegalStateException("找不到影片來源（videourls 解析失敗）");
        }
        LOG.info("片源代碼（tables 順序）: " + codes);
        StringBuilder gsb = new StringBuilder();
        for (int i = 0; i < groups.size(); i++) {
            List<String[]> g = groups.get(i);
            if (gsb.length() > 0) {
                gsb.append(" | ");
            }
            gsb.append("#").append(i).append(" 共").append(g.size()).append("集");
            if (!g.isEmpty()) {
                gsb.append("(").append(g.get(0)[0]).append("~").append(g.get(g.size() - 1)[0]).append(")");
            }
        }
        LOG.info("videourls 片源群組: " + groups.size() + " 組 → " + gsb);
        if (!codes.isEmpty() && codes.size() != groups.size()) {
            LOG.warning("tables 片源數(" + codes.size() + ") 與 videourls 組數(" + groups.size() + ") 不一致，片源代碼對應可能不正確");
        }

        // 3. 選擇目標集的 HLS URL
        String chosenUrl = null;
        if (manualSource != null && !manualSource.isBlank()) {
            String ms = manualSource.trim();
            if (ms.contains("://")) {
                chosenUrl = ms;
            } else if (ms.matches("\\d+")) {
                // 數字：視為片源代碼（MovieffmSeriesGetSource 輸出的「片源代碼:N」），
                // 依 tables 中的位置對應到 videourls 的同一位置群組，再於群組內依 episode 選集
                int n = Integer.parseInt(ms);
                int groupIdx;
                if (!codes.isEmpty()) {
                    groupIdx = codes.indexOf(n);
                    if (groupIdx < 0) {
                        throw new IllegalStateException("頁面上沒有片源代碼 " + n + "（可用: " + codes + "）");
                    }
                } else {
                    // 頁面沒有 tables 資訊時，退回以第 N 組（從 1 起算）對應
                    groupIdx = n - 1;
                    LOG.warning("頁面找不到 tables 片源清單，改以第 " + n + " 組 videourls 對應");
                }
                if (groupIdx < 0 || groupIdx >= groups.size()) {
                    throw new IllegalStateException("片源代碼 " + n + " 對應群組索引 " + groupIdx
                            + " 超出 videourls 組數 " + groups.size());
                }
                List<String[]> group = groups.get(groupIdx);
                List<String[]> targets = new ArrayList<>();
                for (String[] e : group) {
                    if (episode == null || episode.isBlank() || episodeMatches(e[0], episode)) {
                        targets.add(e);
                    }
                }
                if (targets.isEmpty()) {
                    throw new IllegalStateException("片源 " + n + " 沒有第 " + episode + " 集（此片源可用: "
                            + joinNames(group) + "）");
                }
                chosenUrl = firstReachable(targets);
                if (chosenUrl == null) {
                    throw new IllegalStateException("片源 " + n + " 的第 " + episode + " 集網址皆無法取得 m3u8（CDN 可能失效），"
                            + "請改用其他片源代碼");
                }
            } else {
                // 非 URL、非數字：視為集數名稱（如 "01"）
                List<String[]> targets = new ArrayList<>();
                for (String[] e : eps) {
                    if (e[0].equals(ms)) {
                        targets.add(e);
                    }
                }
                if (targets.isEmpty()) {
                    throw new IllegalStateException("找不到名稱為 " + ms + " 的來源");
                }
                chosenUrl = firstReachable(targets);
                if (chosenUrl == null) {
                    throw new IllegalStateException("名稱為 " + ms + " 的來源皆無法取得 m3u8");
                }
            }
        } else {
            // 依 episode 篩選候選來源，並嘗試每個候選的 URL，
            // 取第一個能取得 m3u8（有些來源群組的 CDN 網址會失效）
            List<String[]> candidates = new ArrayList<>();
            for (String[] e : eps) {
                if (episode == null || episode.isBlank() || e[0].equals(episode)) {
                    candidates.add(e);
                }
            }
            if (candidates.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (String[] e : eps) {
                    if (sb.length() > 0) {
                        sb.append(", ");
                    }
                    sb.append(e[0]);
                }
                throw new IllegalStateException("找不到集數: " + episode + "（可用: " + sb + "）");
            }
            chosenUrl = null;
            for (String[] e : candidates) {
                String probe = tryFetchText(e[1]);
                if (probe != null) {
                    chosenUrl = e[1];
                    break;
                }
            }
            if (chosenUrl == null) {
                StringBuilder sb = new StringBuilder();
                for (String[] e : candidates) {
                    if (sb.length() > 0) {
                        sb.append(", ");
                    }
                    sb.append(e[0]);
                }
                throw new IllegalStateException("找不到可用的 " + episode + " 集數（可用: " + sb + "）");
            }
        }
        LOG.info("選擇 HLS 片源: " + chosenUrl);

        // 4. 下載該集的影片
        downloadHls(chosenUrl, output);
    }

    // ==================== 解析影集來源 ====================

    /** 集數比對：完全相同，或兩者皆為數字且數值相同（"1" 與 "01" 視為同一集）。 */
    private static boolean episodeMatches(String name, String episode) {
        String a = name.trim();
        String b = episode.trim();
        if (a.equals(b)) {
            return true;
        }
        if (a.matches("\\d+") && b.matches("\\d+")) {
            return Integer.parseInt(a) == Integer.parseInt(b);
        }
        return false;
    }

    private static String joinNames(List<String[]> list) {
        StringBuilder sb = new StringBuilder();
        for (String[] e : list) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(e[0]);
        }
        return sb.toString();
    }

    /** 依序嘗試，回傳第一個能取得 m3u8 的網址；都失敗回傳 null。 */
    private static String firstReachable(List<String[]> targets) {
        for (String[] e : targets) {
            if (tryFetchText(e[1]) != null) {
                return e[1];
            }
            LOG.info("來源無法取得 m3u8，略過: " + e[0] + " " + e[1]);
        }
        return null;
    }

    private static final java.util.regex.Pattern EP_ENTRY = java.util.regex.Pattern.compile(
            "\\{\\s*\"name\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"url\"\\s*:\\s*\"([^\"]+)\"\\s*\\}");

    /**
     * 將 videourls 依原本的巢狀結構切成片源群組：[[{name,url},...], [{name,url},...], ...]。
     * 每個第二層子陣列即一組片源；若頁面為單層陣列，則整個視為一組。
     */
    private static List<List<String[]>> parseSeriesGroups(String html) {
        List<List<String[]>> groups = new ArrayList<>();
        String arr = extractArray(html, "videourls:[");
        if (arr == null) {
            return groups;
        }
        int depth = 0;
        int groupStart = -1;
        boolean inStr = false;
        char strCh = 0;
        for (int i = 0; i < arr.length(); i++) {
            char c = arr.charAt(i);
            if (inStr) {
                if (c == '\\') {
                    i++;
                } else if (c == strCh) {
                    inStr = false;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                inStr = true;
                strCh = c;
            } else if (c == '[') {
                depth++;
                if (depth == 2) {
                    groupStart = i;
                }
            } else if (c == ']') {
                if (depth == 2 && groupStart >= 0) {
                    groups.add(parseEntries(arr.substring(groupStart, i + 1)));
                    groupStart = -1;
                }
                depth--;
            }
        }
        if (groups.isEmpty()) {
            List<String[]> single = parseEntries(arr);
            if (!single.isEmpty()) {
                groups.add(single);
            }
        }
        return groups;
    }

    private static List<String[]> parseEntries(String s) {
        List<String[]> out = new ArrayList<>();
        java.util.regex.Matcher m = EP_ENTRY.matcher(s);
        while (m.find()) {
            String name = m.group(1);
            String url = decodeBase64Url(m.group(2));
            if (url != null) {
                out.add(new String[]{name, url});
            } else {
                LOG.warning("無法解碼來源網址，略過: " + name);
            }
        }
        return out;
    }

    /**
     * 從 tables（cl 為 ctuijian）依序取出「片源 N」的 N，
     * 與 MovieffmSeriesGetSource 輸出的「片源代碼:N」相同。
     */
    private static List<Integer> parseSourceCodes(String html) {
        List<Integer> codes = new ArrayList<>();
        String arr = extractArray(html, "tables:[");
        if (arr == null) {
            return codes;
        }
        String s = unescapeJsonLike(arr);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\{\"ht\":\"([^\"]*)\"\\s*,\\s*\"cl\":\"ctuijian\"\\}").matcher(s);
        while (m.find()) {
            java.util.regex.Matcher nm = java.util.regex.Pattern.compile("片源\\s*(\\d+)").matcher(m.group(1));
            if (nm.find()) {
                codes.add(Integer.parseInt(nm.group(1)));
            } else {
                java.util.regex.Matcher dm = java.util.regex.Pattern.compile("(\\d+)").matcher(m.group(1));
                codes.add(dm.find() ? Integer.parseInt(dm.group(1)) : -1);
            }
        }
        return codes;
    }

    /** 將 \\uXXXX 與 \\/ 轉義還原。 */
    private static String unescapeJsonLike(String s) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 5 < s.length() && s.charAt(i + 1) == 'u') {
                try {
                    sb.append((char) Integer.parseInt(s.substring(i + 2, i + 6), 16));
                    i += 6;
                    continue;
                } catch (NumberFormatException ignored) {
                }
            }
            if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '/') {
                sb.append('/');
                i += 2;
                continue;
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    /** 找出 html 中 marker 之後對應的 [ ... ] 陣列字串。 */
    private static String extractArray(String html, String marker) {
        int idx = html.indexOf(marker);
        if (idx < 0) {
            return null;
        }
        int start = html.indexOf('[', idx);
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inStr = false;
        char strCh = 0;
        for (int i = start; i < html.length(); i++) {
            char c = html.charAt(i);
            if (inStr) {
                if (c == '\\') {
                    i++;
                } else if (c == strCh) {
                    inStr = false;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                inStr = true;
                strCh = c;
            } else if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
                if (depth == 0) {
                    return html.substring(start, i + 1);
                }
            }
        }
        return html.substring(start);
    }

    /**
     * 解碼來源網址：先 Base64 解碼，再做 URL decode（與 MovieffmSeriesGetSource 相同）。
     * 注意不可先 URL decode，否則 Base64 中的 '+' 會被轉成空白而導致解碼失敗。
     * 若 Base64 字串本身是百分號編碼（含 %2B 等），則先還原百分號再解碼。
     */
    private static String decodeBase64Url(String b64) {
        if (b64 == null || b64.isEmpty()) {
            return null;
        }
        String s = b64.trim();
        if (s.contains("%")) {
            s = s.replace("%2B", "+").replace("%2b", "+")
                    .replace("%2F", "/").replace("%2f", "/")
                    .replace("%3D", "=").replace("%3d", "=");
        }
        try {
            byte[] decoded = java.util.Base64.getDecoder().decode(s);
            String url = new String(decoded, StandardCharsets.UTF_8);
            return java.net.URLDecoder.decode(url, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== HTTP client（內聯） ====================

    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private static SSLContext SSL_CONTEXT = createSslContext();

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

    /** 劇集頁網址；設定後，對其他網址的請求都會帶上瀏覽器風格 headers（Referer / Origin / Sec-Fetch-*）。 */
    private static volatile String pageReferer;

    private static String fetchText(String url) {
        try {
            String current = url;
            for (int hop = 0; hop < 5; hop++) {
                HttpURLConnection conn = open(current, Duration.ofSeconds(30), null);
                try {
                    int status = conn.getResponseCode();
                    if (status >= 300 && status < 400) {
                        // HttpURLConnection 不會自動跟隨跨協定（https→http）的轉址，這裡手動處理
                        String loc = conn.getHeaderField("Location");
                        if (loc == null || loc.isBlank()) {
                            throw new RuntimeException("HTTP " + status + " 轉址但沒有 Location: " + current);
                        }
                        current = URI.create(current).resolve(loc.trim()).toString();
                        continue;
                    }
                    if (status != 200) {
                        throw new RuntimeException("HTTP 錯誤 " + status + " 抓取 " + current);
                    }
                    try (InputStream in = conn.getInputStream()) {
                        return readText(in);
                    }
                } finally {
                    conn.disconnect();
                }
            }
            throw new RuntimeException("轉址次數過多: " + url);
        } catch (Exception e) {
            throw new RuntimeException("無法取得網頁內容: " + url + "（" + rootMessage(e) + "）", e);
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c.getClass().getSimpleName() + ": " + c.getMessage();
    }

    /** 嘗試抓取文字並驗證是否為 m3u8 內容；失敗或非 m3u8 回傳 null，並將原因寫入 log。 */
    private static String tryFetchText(String url) {
        try {
            String t = fetchText(url);
            if (t != null && t.contains("#EXTM3U")) {
                return t;
            }
            String head = t == null ? "null" : t.replaceAll("\\s+", " ");
            if (head.length() > 200) {
                head = head.substring(0, 200) + "...";
            }
            LOG.info("回應不是 m3u8: " + url + " → " + head);
            return null;
        } catch (Exception e) {
            LOG.info("抓取失敗: " + url + " → " + rootMessage(e));
            return null;
        }
    }

    private static byte[] fetchBytes(String url) {
        Exception lastError = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpURLConnection conn = open(url, Duration.ofSeconds(90), null);
                try {
                    int status = conn.getResponseCode();
                    if (status != 200) {
                        throw new RuntimeException("HTTP 錯誤 " + status + " 抓取 " + url);
                    }
                    try (InputStream in = conn.getInputStream()) {
                        return readBytes(in);
                    }
                } finally {
                    conn.disconnect();
                }
            } catch (Exception e) {
                lastError = e;
                if (attempt < 3) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }
        throw new RuntimeException("無法取得影片分段（已重試3次）: " + url, lastError);
    }

    private static HttpURLConnection open(String url, Duration timeout, Map<String, String> headers) throws Exception {
        URL u = URI.create(url).toURL();
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        if (conn instanceof HttpsURLConnection https) {
            https.setSSLSocketFactory(SSL_CONTEXT.getSocketFactory());
            https.setHostnameVerifier((host, session) -> true);
        }
        conn.setConnectTimeout((int) timeout.toMillis());
        conn.setReadTimeout((int) timeout.toMillis());
        conn.setInstanceFollowRedirects(true);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("User-Agent", USER_AGENT);
        String ref = pageReferer;
        if (headers == null && ref != null && !url.equals(ref)) {
            headers = HlsClient.browserHeaders(ref);
        }
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        return conn;
    }

    private static String readText(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    // ==================== HLS 解析（內聯） ====================

    private record StreamInfo(URI uri, long bandwidth, Integer width, Integer height, String codecs) {
    }

    private record MediaPlaylist(List<String> segmentUris, String keyMethod, String keyUri, String keyIv,
                                 long mediaSequence) {
        public MediaPlaylist {
            segmentUris = segmentUris == null ? new ArrayList<>() : new ArrayList<>(segmentUris);
        }
    }

    private static final java.util.regex.Pattern STREAM_INF = java.util.regex.Pattern.compile("^#EXT-X-STREAM-INF(?::[\\s]*(.*))?$");
    private static final java.util.regex.Pattern BANDWIDTH = java.util.regex.Pattern.compile("BANDWIDTH=(\\d+)");
    private static final java.util.regex.Pattern RESOLUTION = java.util.regex.Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");
    private static final java.util.regex.Pattern CODECS = java.util.regex.Pattern.compile("CODECS=\"([^\"]*)\"");

    private static List<StreamInfo> parseMaster(String content, URI baseUri) {
        List<StreamInfo> streams = new ArrayList<>();
        String pendingAttrs = null;
        for (String raw : content.split("\n", -1)) {
            String line = strip(raw);
            if (line == null) {
                continue;
            }
            if (STREAM_INF.matcher(line).matches()) {
                pendingAttrs = line.substring("#EXT-X-STREAM-INF".length()).trim();
            } else if (pendingAttrs != null) {
                streams.add(parseStreamInfo(line.trim(), pendingAttrs, baseUri));
                pendingAttrs = null;
            }
        }
        return streams;
    }

    private static StreamInfo parseStreamInfo(String uriStr, String attrs, URI baseUri) {
        long bandwidth = 0;
        java.util.regex.Matcher bw = BANDWIDTH.matcher(attrs);
        if (bw.find()) {
            bandwidth = Long.parseLong(bw.group(1));
        }
        Integer width = null;
        Integer height = null;
        java.util.regex.Matcher res = RESOLUTION.matcher(attrs);
        if (res.find()) {
            width = Integer.parseInt(res.group(1));
            height = Integer.parseInt(res.group(2));
        }
        String codecs = null;
        java.util.regex.Matcher cs = CODECS.matcher(attrs);
        if (cs.find()) {
            codecs = cs.group(1);
        }
        URI uri = baseUri.resolve(uriStr.trim());
        return new StreamInfo(uri, bandwidth, width, height, codecs);
    }

    private static StreamInfo chooseBest(List<StreamInfo> streams, String quality) {
        if (streams == null || streams.isEmpty()) {
            throw new IllegalStateException("找不到任何可用的影片片源");
        }
        if (quality == null || quality.isBlank()) {
            return streams.stream()
                    .max(Comparator.comparingLong(StreamInfo::bandwidth))
                    .orElseThrow(() -> new IllegalStateException("片源列表為空"));
        }
        int targetHeight = -1;
        String q = quality.trim().toUpperCase();
        int pIndex = q.lastIndexOf('P');
        if (pIndex > 0) {
            try {
                targetHeight = Integer.parseInt(q.substring(0, pIndex));
            } catch (NumberFormatException ignored) {
            }
        }
        List<StreamInfo> filtered = new ArrayList<>();
        for (StreamInfo s : streams) {
            if (s.height() != null && targetHeight > 0 && s.height() == targetHeight) {
                filtered.add(s);
            }
        }
        List<StreamInfo> candidates = filtered.isEmpty() ? new ArrayList<>(streams) : filtered;
        return candidates.stream()
                .max(Comparator.comparingLong(StreamInfo::bandwidth))
                .orElseThrow(() -> new IllegalStateException("片源列表為空"));
    }

    private static MediaPlaylist parseMedia(String content, URI baseUri) {
        List<String> uris = new ArrayList<>();
        String keyMethod = null;
        String keyUri = null;
        String keyIv = null;
        String pendingExtinf = null;
        long mediaSequence = 0;
        for (String raw : content.split("\n", -1)) {
            String line = strip(raw);
            if (line == null) {
                continue;
            }
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try {
                    mediaSequence = Long.parseLong(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
                } catch (NumberFormatException ignored) {
                }
            } else if (line.startsWith("#EXT-X-KEY")) {
                Map<String, String> attrs = parseAttrs(line.substring("#EXT-X-KEY:".length()));
                keyMethod = attrs.get("METHOD");
                keyUri = attrs.get("URI");
                keyIv = attrs.get("IV");
            } else if (line.startsWith("#EXTINF")) {
                pendingExtinf = line;
            } else if (pendingExtinf != null) {
                uris.add(line.trim());
                pendingExtinf = null;
            }
        }
        return new MediaPlaylist(uris, keyMethod, keyUri, keyIv, mediaSequence);
    }

    private static Map<String, String> parseAttrs(String s) {
        Map<String, String> map = new HashMap<>();
        for (String part : s.split(",")) {
            int eq = part.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String k = part.substring(0, eq).trim();
            String v = part.substring(eq + 1).trim();
            if (v.length() > 1 && v.startsWith("\"") && v.endsWith("\"")) {
                v = v.substring(1, v.length() - 1);
            }
            map.put(k, v);
        }
        return map;
    }

    private static String strip(String line) {
        if (line == null) {
            return null;
        }
        String t = line.replace("\r", "").trim();
        return t.isEmpty() ? null : t;
    }

    // ==================== 解密相關（內聯） ====================

    private static byte[] fetchKey(URI baseUri, String method, String keyUriStr) {
        if (!"AES-128".equalsIgnoreCase(method == null ? "" : method.trim())) {
            throw new IllegalStateException("不支援的加密方式: " + method);
        }
        if (keyUriStr == null || keyUriStr.isBlank()) {
            throw new IllegalStateException("#EXT-X-KEY 未指定金鑰位置");
        }
        String uriAttr = keyUriStr.trim();
        if (uriAttr.startsWith("data:") || !uriAttr.contains("://")) {
            try {
                byte[] b = java.util.Base64.getDecoder().decode(uriAttr);
                if (b.length == 16) {
                    return b;
                }
            } catch (Exception ignored) {
            }
        }
        URI keyUri = URI.create(uriAttr);
        String resolved = keyUri.isAbsolute() ? keyUri.toString() : baseUri.resolve(keyUri).toString();
        return fetchBytes(resolved);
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

    /**
     * HLS 規範：#EXT-X-KEY 未指定 IV 時，IV 為該分段的 media sequence number（16 bytes big-endian）。
     * 有指定 IV 時，所有分段共用同一個 IV（由呼叫端處理）。
     */
    private static byte[] ivFromSequence(long sequence) {
        byte[] iv = new byte[16];
        for (int k = 0; k < 8; k++) {
            iv[15 - k] = (byte) (sequence >>> (8 * k));
        }
        return iv;
    }

    private static byte[] decryptAes128(byte[] data, byte[] key, byte[] iv) throws Exception {
        if (key == null || key.length != 16) {
            throw new IllegalStateException("AES-128 金鑰長度不正確: " + (key == null ? 0 : key.length));
        }
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(data);
    }

    // ==================== 下載流程 ====================

    private static void downloadHls(String hlsUrl, String output) throws Exception {
        String mediaContent = fetchText(hlsUrl);
        URI baseUri = URI.create(hlsUrl);
        List<StreamInfo> mediaStreams = parseMaster(mediaContent, baseUri);
        String mediaUrl = hlsUrl;
        if (!mediaStreams.isEmpty()) {
            StreamInfo stream = chooseBest(mediaStreams, null);
            mediaUrl = stream.uri().toString();
            LOG.info("選擇實際 HLS 片源: " + mediaUrl);
        }
        mediaContent = fetchText(mediaUrl);
        URI mediaBaseUri = URI.create(mediaUrl);
        MediaPlaylist media = parseMedia(mediaContent, mediaBaseUri);

        Path tempRoot = Path.of("temp").toAbsolutePath().normalize();
        Files.createDirectories(tempRoot);
        Path tempDir = Files.createTempDirectory(tempRoot, "mvffmseries-download-");
        List<Path> segments = new ArrayList<>();
        try {
            boolean encrypted = media.keyMethod() != null && !"NONE".equalsIgnoreCase(media.keyMethod().trim());
            // 金鑰只需抓取一次
            byte[] key = encrypted ? fetchKey(mediaBaseUri, media.keyMethod(), media.keyUri()) : null;
            boolean hasExplicitIv = media.keyIv() != null && !media.keyIv().isBlank();
            byte[] explicitIv = hasExplicitIv ? parseIv(media.keyIv()) : null;
            int total = media.segmentUris().size();
            LOG.info("分段數: " + total + (encrypted ? "（AES-128 加密）" : ""));
            for (int i = 0; i < total; i++) {
                String segUriStr = media.segmentUris().get(i);
                URI segUri = mediaBaseUri.resolve(segUriStr);
                byte[] data = fetchBytes(segUri.toString());
                byte[] payload = data;
                if (encrypted) {
                    byte[] ivForSeg = hasExplicitIv ? explicitIv : ivFromSequence(media.mediaSequence() + i);
                    payload = decryptAes128(data, key, ivForSeg);
                }
                Path segFile = tempDir.resolve("seg_" + String.format("%06d", i) + ".ts");
                Files.write(segFile, payload);
                segments.add(segFile);
            }

            LOG.info("使用 ffmpeg 合併影片...");
            Path outFile = Path.of(output).toAbsolutePath().normalize();
            Path parent = outFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmpOut = tempDir.resolve("output.mp4");
            merge(segments, tmpOut);
            Files.move(tmpOut, outFile, StandardCopyOption.REPLACE_EXISTING);
            LOG.info("下載完成: " + outFile);
        } finally {
            // 清理暫存目錄
            try {
                Files.deleteIfExists(tempDir.resolve("output.mp4"));
            } catch (Exception ignored) {
            }
            for (Path p : segments) {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            }
            try {
                Files.deleteIfExists(tempDir);
            } catch (Exception ignored) {
            }
            try {
                // temp 根目錄若已無內容則一併清理
                Files.deleteIfExists(tempRoot);
            } catch (Exception ignored) {
            }
        }
    }

    // ==================== ffmpeg 合併 ====================

    private static void merge(List<Path> segments, Path output) throws IOException, InterruptedException {
        Path listFile = output.getParent().resolve("ffmpeg_concat_list.txt");
        StringBuilder sb = new StringBuilder();
        sb.append("ffconcat version 1.0\n");
        for (Path p : segments) {
            sb.append("file '").append(p.toAbsolutePath().toString().replace('\\', '/')).append("'\n");
        }
        Files.writeString(listFile, sb.toString());

        ProcessBuilder pb = new ProcessBuilder(
                ffmpegPath(),
                "-y",
                "-f", "concat", "-safe", "0",
                "-i", listFile.toString(),
                "-c", "copy",
                output.toString());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        StringBuilder procOutput = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new java.io.InputStreamReader(proc.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    procOutput.append(line).append('\n');
                }
            } catch (Exception ignored) {
            }
        });
        reader.setDaemon(true);
        reader.start();
        boolean finished = proc.waitFor(30, TimeUnit.MINUTES);
        reader.join(TimeUnit.SECONDS.toMillis(15));
        if (!finished || proc.isAlive()) {
            proc.destroyForcibly();
            throw new IOException("ffmpeg 合併逾時");
        }
        if (proc.exitValue() != 0) {
            String error = "ffmpeg 合併失敗 (exit code: " + proc.exitValue() + ")，ffmpeg 輸出如下:\n"
                    + procOutput;
            throw new IOException(error);
        }
        Files.deleteIfExists(listFile);
        LOG.info("ffmpeg 合併完成: " + output);
    }

    private static String ffmpegPath() {
        String env = System.getenv("FFMPEG_PATH");
        if (env != null && !env.isBlank()) {
            return env;
        }
        return "../AutoSrt/tools/ffmpeg.exe";
    }
}
