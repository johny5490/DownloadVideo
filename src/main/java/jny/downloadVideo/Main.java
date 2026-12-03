package jny.downloadVideo;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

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
 *   java -jar DownloadVideo.jar "https://www.mvffm.net/movies/way-of-the-warrior-kid/" [-q 720P] [-o out.mp4]
 */
public final class Main {

    private static final Logger LOG = Logger.getLogger(Main.class.getName());

    static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    public static void main(String[] args) {
        // TODO: 之後可以改成根據 args 傳入，這裡先寫死範例參數
        String[] demoArgs = {
                "https://www.mvffm.net/movies/way-of-the-warrior-kid/",
                "-o", "way-of-the-warrior-kid.mp4"
        };
        try {
            run(demoArgs);
        } catch (Throwable t) {
            LOG.log(Level.SEVERE, "下載失敗", t);
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        String url = null;
        String quality = null;
        String output = null;
        List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("-q".equals(a) || "--quality".equals(a)) {
                quality = args[++i];
            } else if ("-o".equals(a) || "--output".equals(a)) {
                output = args[++i];
            } else {
                positional.add(a);
            }
        }
        if (positional.size() < 1) {
            System.out.println("用法: java -jar DownloadVideo.jar <電影網址> [-q 畫質] [-o 輸出檔]");
            System.out.println("範例: java -jar DownloadVideo.jar https://www.mvffm.net/movies/way-of-the-warrior-kid/ -q 720P -o out.mp4");
            return;
        }
        url = positional.get(0);
        if (output == null) {
            String path = url.substring(url.lastIndexOf('/') + 1);
            int dot = path.lastIndexOf('.');
            String name = dot > 0 ? path.substring(0, dot) : path;
            output = name + ".mp4";
        }

        LOG.info("目標網址: " + url);
        if (quality != null) {
            LOG.info("指定畫質: " + quality);
        }

        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();

        String html = new HlsClient(client).fetchText(url);
        List<HlsParser.VideoSource> sources = HlsParser.parseVideourls(html);
        if (sources.isEmpty()) {
            throw new IllegalStateException("找不到影片來源（videourls 解析失敗）");
        }
        HlsParser.VideoSource chosen = HlsParser.chooseSource(sources, quality);
        LOG.info("選擇 HLS 片源: " + chosen.url());

        String mediaContent = new HlsClient(client).fetchText(chosen.url());
        URI baseUri = URI.create(chosen.url());
        List<HlsParser.StreamInfo> mediaStreams = HlsParser.parseMaster(mediaContent, baseUri);
        String mediaUrl = chosen.url();
        if (!mediaStreams.isEmpty()) {
            // 來源本身是 Master Playlist，需要再選取一個 Media Playlist
            HlsParser.StreamInfo stream = HlsParser.chooseBest(mediaStreams, quality);
            mediaUrl = stream.uri().toString();
            LOG.info("選擇實際 HLS 片源: " + mediaUrl);
        }
        mediaContent = new HlsClient(client).fetchText(mediaUrl);
        URI mediaBaseUri = URI.create(mediaUrl);
        HlsParser.MediaPlaylist media = HlsParser.parseMedia(mediaContent, mediaBaseUri);

        Path tempDir = Files.createTempDirectory("mvffm-download-");
        List<Path> segments = new ArrayList<>();
        byte[] iv = parseIv(media.keyIv());
        for (int i = 0; i < media.segmentUris().size(); i++) {
            String segUriStr = media.segmentUris().get(i);
            URI segUri = baseUri.resolve(segUriStr);
            byte[] data = new HlsClient(client).fetchBytes(segUri.toString());
            byte[] payload = data;
            if (media.keyMethod() != null) {
                byte[] key = fetchKey(client, baseUri, media.keyMethod(), media.keyUri());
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
    }

    private static byte[] fetchKey(HttpClient client, URI baseUri, String method, String keyUriStr) {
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
        return new HlsClient(client).fetchBytes(resolved);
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
