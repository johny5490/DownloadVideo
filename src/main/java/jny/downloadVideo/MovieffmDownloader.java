package jny.downloadVideo;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Movieffm 影片下載器。
 *
 * 流程：
 *  1. 抓取電影網頁 HTML
 *  2. 從 HTML 的 videourls 陣列解析 base64 編碼的 HLS 網址
 *  3. 選擇想要的畫質來源
 *  4. 抓取 HLS Media Playlist，下載並解密各分段
 *  5. 使用 ffmpeg 將分段合併成 MP4
 *
 * 使用方式：
 *  main 內固定 url / quality / output / manualSource 後直接執行
 *   String url = "https://www.mvffm.net/movies/way-of-the-warrior-kid/";
 *   String quality = null;
 *   String output = "way-of-the-warrior-kid.mp4";
 *   String manualSource = null;
 */
public final class MovieffmDownloader {

    static final Logger LOG = createFileLogger();

    static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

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

    static Logger createFileLogger() {
        try {
            Path logDir = Path.of("log").toAbsolutePath().normalize();
            Files.createDirectories(logDir);
            Path logPath = logDir.resolve("mvffm-" + java.time.LocalDate.now() + ".log");
            Utf8FileHandler handler = new Utf8FileHandler(logPath);
            handler.setFormatter(new SimpleFormatter());
            Logger logger = Logger.getLogger("jny.downloadVideo");
            logger.setUseParentHandlers(false);
            logger.addHandler(handler);
            logger.setLevel(Level.INFO);
            return logger;
        } catch (Exception e) {
            return Logger.getLogger("jny.downloadVideo");
        }
    }

    public static void main(String[] args) {
        // TODO: 之後可以改成根據 args 傳入，這裡先寫死範例參數
        String url = "https://www.mvffm.net/movies/the-man-with-the-bag/";
        String quality = null;
        String output = "搶救聖誕劫.mp4";
        String manualSource = null;
        try {
            run(url, quality, output, manualSource);
        } catch (Throwable t) {
            LOG.log(Level.SEVERE, "下載失敗", t);
            System.exit(1);
        }
    }

    private static void run(String url, String quality, String output, String manualSource) throws Exception {
        LOG.info("目標網址: " + url);
        if (quality != null) {
            LOG.info("指定畫質: " + quality);
        }
        if (manualSource != null && !manualSource.isBlank()) {
            LOG.info("手動指定來源: " + manualSource);
        }

        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();

        Path result = downloadWithFallback(client, url, quality, manualSource, output);
        LOG.info("下載完成: " + result);
    }

    /**
     * 依來源候選列表下載影片；未指定手動來源時，依畫質由高到低嘗試並在失敗時自動 fallback 到下一個來源。
     */
    private static Path downloadWithFallback(HttpClient client, String url, String quality, String manualSource, String output) throws Exception {
        String html = new HlsClient(client).fetchText(url);
        List<HlsParser.VideoSource> sources = HlsParser.parseVideourls(html);
        if (sources.isEmpty()) {
            throw new IllegalStateException("找不到影片來源（videourls 解析失敗）");
        }

        List<HlsParser.VideoSource> candidates;
        if (manualSource != null && !manualSource.isBlank()) {
            candidates = new ArrayList<>();
            candidates.add(resolveManualSource(sources, manualSource));
        } else {
            candidates = HlsParser.sortedByQuality(sources);
        }

        LOG.info("可選來源（" + candidates.size() + " 筆）:");
        for (int i = 0; i < candidates.size(); i++) {
            HlsParser.VideoSource s = candidates.get(i);
            LOG.info("  [" + i + "] " + s.url() + " (source=" + s.source() + ", ep=" + s.ep() + ", type=" + s.type() + ", qname=" + s.qname() + ", recommend=" + isRecommended(s) + ")");
        }

        Exception lastError = null;
        for (HlsParser.VideoSource chosen : candidates) {
            try {
                LOG.info("影片來源資訊: url=" + chosen.url() + ", source=" + chosen.source() + ", ep=" + chosen.ep() + ", type=" + chosen.type() + ", qname=" + chosen.qname() + ", recommend=" + isRecommended(chosen));
                return downloadFromSource(client, url, chosen, quality, output);
            } catch (Exception e) {
                lastError = e;
                LOG.warning("來源 " + chosen.url() + " 下載失敗，將嘗試下一個來源：" + e.getMessage());
            }
        }
        throw new RuntimeException("所有可用來源皆下載失敗", lastError);
    }

    /** 將手動指定的來源轉為 VideoSource（支援來源編號 source id 或完整網址）。 */
    private static HlsParser.VideoSource resolveManualSource(List<HlsParser.VideoSource> sources, String manualSource) {
        String m = manualSource.trim();
        if (m.matches("\\d+")) {
            int sid = Integer.parseInt(m);
            for (HlsParser.VideoSource s : sources) {
                if (s.source() == sid) {
                    return s;
                }
            }
            throw new IllegalStateException("找不到來源 id: " + sid + "（目前解析到 " + sources.size() + " 筆來源，可用來源 id（如 0）指定）");
        }
        return new HlsParser.VideoSource(m, 0, 0, "manual", "", "");
    }

    /** 依指定來源下載影片：抓取 HLS、下載並解密分段、用 ffmpeg 合併。 */
    private static Path downloadFromSource(HttpClient client, String url, HlsParser.VideoSource chosen, String quality, String output) throws Exception {
        LOG.info("選擇 HLS 片源: " + chosen.url());
        return downloadHls(client, chosen.url(), quality, output, url);
    }

    /** 下載指定 HLS 網址的影片；Master Playlist 依畫質選擇（quality 未指定時選最高畫質）。 */
    static Path downloadHls(HttpClient client, String hlsUrl, String quality, String output, String refererUrl) throws Exception {
        LOG.info("選擇 HLS 片源: " + hlsUrl);
        String mediaContent = new HlsClient(client).fetchText(hlsUrl, JavdayDownloader.browserHeaders(refererUrl));
        URI baseUri = URI.create(hlsUrl);
        List<HlsParser.StreamInfo> mediaStreams = HlsParser.parseMaster(mediaContent, baseUri);
        String mediaUrl = hlsUrl;
        if (!mediaStreams.isEmpty()) {
            // 來源本身是 Master Playlist，需要再選取一個 Media Playlist
            HlsParser.StreamInfo stream = HlsParser.chooseBest(mediaStreams, quality);
            mediaUrl = stream.uri().toString();
            LOG.info("選擇實際 HLS 片源: " + mediaUrl);
        }
        mediaContent = new HlsClient(client).fetchText(mediaUrl, JavdayDownloader.browserHeaders(refererUrl));
        URI mediaBaseUri = URI.create(mediaUrl);
        HlsParser.MediaPlaylist media = HlsParser.parseMedia(mediaContent, mediaBaseUri);

        Path tempRoot = Path.of("temp").toAbsolutePath().normalize();
        Files.createDirectories(tempRoot);
        Path tempDir = Files.createTempDirectory(tempRoot, "mvffm-download-");
        List<Path> segments = new ArrayList<>();
        try {
            byte[] iv = parseIv(media.keyIv());
            for (int i = 0; i < media.segmentUris().size(); i++) {
                String segUriStr = media.segmentUris().get(i);
                URI segUri = mediaBaseUri.resolve(segUriStr);
                byte[] data = new HlsClient(client).fetchBytes(segUri.toString(), JavdayDownloader.browserHeaders(refererUrl));
                byte[] payload = data;
                if (media.keyMethod() != null) {
                    byte[] key = fetchKey(client, mediaBaseUri, media.keyMethod(), media.keyUri(), refererUrl);
                    byte[] ivForSeg = ivForSegment(iv, i);
                    payload = decryptAes128(data, key, ivForSeg);
                }
                Path segFile = tempDir.resolve("seg_" + String.format("%06d", i) + ".ts");
                Files.write(segFile, payload);
                segments.add(segFile);
                LOG.info("已下載分段 " + (i + 1) + "/" + media.segmentUris().size());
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

    private static boolean isRecommended(HlsParser.VideoSource s) {
        return s.qname() != null && s.qname().contains("推薦");
    }

    private static byte[] fetchKey(HttpClient client, URI baseUri, String method, String keyUriStr, String refererUrl) {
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
        return new HlsClient(client).fetchBytes(resolved, JavdayDownloader.browserHeaders(refererUrl));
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
}
