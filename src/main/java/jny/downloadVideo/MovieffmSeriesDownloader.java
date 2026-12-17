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

        // 1. 抓取網頁 HTML
        String html = fetchText(url);

        // 2. 解析各集（name + url）
        List<String[]> eps = parseSeriesSources(html);
        if (eps.isEmpty()) {
            throw new IllegalStateException("找不到影片來源（videourls 解析失敗）");
        }

        // 3. 選擇目標集的 HLS URL
        String chosenUrl = null;
        if (manualSource != null && !manualSource.isBlank()) {
            String ms = manualSource.trim();
            if (ms.contains("://")) {
                chosenUrl = ms;
            } else {
                // 非 URL：視為集數名稱（如 "01"）；數字（如 "1" / "14"）則視為片源代碼，
                // 對應「片源代碼:N」清單的第 N 個來源群組（逐個嘗試，取第一個可取得 m3u8 的來源）
                List<String[]> targets = new ArrayList<>();
                if (ms.matches("\\d+")) {
                    int n = Integer.parseInt(ms);
                    int g = 0;
                    for (int i = 0; i < eps.size(); i++) {
                        String[] e = eps.get(i);
                        // 每組來源的 name 會重啟（如 "01" / "1"），以此界定群組邊界
                        if (i == 0 || e[0].equals("01") || e[0].equals("1")) g++;
                        if (g == n) {
                            targets.add(e);
                        }
                    }
                } else {
                    for (String[] e : eps) {
                        if (e[0].equals(ms)) {
                            targets.add(e);
                        }
                    }
                }
                for (String[] e : targets) {
                    String probe = tryFetchText(e[1]);
                    if (probe != null) {
                        chosenUrl = e[1];
                        break;
                    }
                }
                if (chosenUrl == null) {
                    throw new IllegalStateException("找不到手動指定來源: " + ms);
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

    /**
     * 從連續劇網頁的 videourls 陣列解析各集（name + url）。
     * 頁面內 videourls 為 [[{...name,url},...], ...]；這裡只取每筆 {"name":"..","url":".."} 的 name 與 url。
     */
    private static List<String[]> parseSeriesSources(String html) {
        List<String[]> out = new ArrayList<>();
        int idx = html.indexOf("videourls:[");
        if (idx < 0) {
            return out;
        }
        int start = html.indexOf('[', idx);
        if (start < 0) {
            return out;
        }
        // 找出匹配的 ]（深度遞減至 0）
        int depth = 0;
        int i = start;
        boolean inStr = false;
        char strCh = 0;
        while (i < html.length()) {
            char c = html.charAt(i);
            if (inStr) {
                if (c == '\\') {
                    i += 2;
                    continue;
                }
                if (c == strCh) {
                    inStr = false;
                }
            } else {
                if (c == '"' || c == '\'') {
                    inStr = true;
                    strCh = c;
                } else if (c == '[') {
                    depth++;
                } else if (c == ']') {
                    depth--;
                    if (depth == 0) {
                        break;
                    }
                }
            }
            i++;
        }
        String arr = html.substring(start, i + 1);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{\\s*\"name\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"url\"\\s*:\\s*\"([^\"]+)\"\\s*\\}").matcher(arr);
        while (m.find()) {
            String name = m.group(1);
            String urlB64 = m.group(2);
            String url = decodeBase64Url(urlB64);
            if (url != null) {
                out.add(new String[]{name, url});
            }
        }
        return out;
    }

    private static String decodeBase64Url(String b64) {
        if (b64 == null || b64.isEmpty()) {
            return null;
        }
        try {
            String s = java.net.URLDecoder.decode(b64, java.nio.charset.StandardCharsets.UTF_8);
            byte[] decoded = java.util.Base64.getDecoder().decode(s);
            String url = new String(decoded, java.nio.charset.StandardCharsets.UTF_8);
            return java.net.URLDecoder.decode(url, java.nio.charset.StandardCharsets.UTF_8);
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

    private static String fetchText(String url) {
        try {
            HttpURLConnection conn = open(url, Duration.ofSeconds(30), null);
            int status = conn.getResponseCode();
            if (status != 200) {
                throw new RuntimeException("HTTP 錯誤 " + status + " 抓取 " + url);
            }
            return readText(conn.getInputStream());
        } catch (Exception e) {
            throw new RuntimeException("無法取得網頁內容: " + url, e);
        }
    }

    /** 嘗試抓取文字並驗證是否為 m3u8 內容；失敗或非 m3u8 回傳 null。 */
    private static String tryFetchText(String url) {
        try {
            String t = fetchText(url);
            return t != null && t.contains("#EXTM3U") ? t : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] fetchBytes(String url) {
        Exception lastError = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpURLConnection conn = open(url, Duration.ofSeconds(90), null);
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

    private record MediaPlaylist(List<String> segmentUris, String keyMethod, String keyUri, String keyIv) {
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
        for (String raw : content.split("\n", -1)) {
            String line = strip(raw);
            if (line == null) {
                continue;
            }
            if (line.startsWith("#EXT-X-KEY")) {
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
        return new MediaPlaylist(uris, keyMethod, keyUri, keyIv);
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

    // ==================== 下載流程 ====================

    private static void downloadHls(String hlsUrl, String output) throws Exception {
        LOG.info("選擇 HLS 片源: " + hlsUrl);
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
            byte[] iv = parseIv(media.keyIv());
            for (int i = 0; i < media.segmentUris().size(); i++) {
                String segUriStr = media.segmentUris().get(i);
                URI segUri = mediaBaseUri.resolve(segUriStr);
                byte[] data = fetchBytes(segUri.toString());
                byte[] payload = data;
                if (media.keyMethod() != null) {
                    byte[] key = fetchKey(mediaBaseUri, media.keyMethod(), media.keyUri());
                    byte[] ivForSeg = ivForSegment(iv, i);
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
