package jny.downloadVideo;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HLS (m3u8) 播放清單解析器與 Movieffm 網頁播放來源解析器。
 *
 * 支援：
 * - Master Playlist（#EXT-X-STREAM-INF ... + URI）多畫質來源
 * - Media Playlist（#EXTINF + 分段 URI，#EXT-X-KEY 可能的 AES-128 加密）
 * - Movieffm 網頁內嵌的 videourls（base64 編碼的 HLS URL）
 */
public final class HlsParser {

    /** 一個 HLS 片源（Master Playlist 中的 STREAM-INF 項目）。 */
    public record StreamInfo(URI uri, long bandwidth, Integer width, Integer height, String codecs) {
    }

    /** 解析後的 Media Playlist：分段 URI 清單與可能的加密資訊。 */
    public record MediaPlaylist(List<String> segmentUris, String keyMethod, String keyUri, String keyIv) {
        public MediaPlaylist {
            segmentUris = segmentUris == null ? new ArrayList<>() : new ArrayList<>(segmentUris);
        }
    }

    /** Movieffm 網頁內的一個影片來源。 */
    public record VideoSource(String url, int source, int ep, String type, String qname, String tuijian) {
        public VideoSource {
            if (tuijian == null) {
                tuijian = "";
            }
        }
    }

    private static final Pattern STREAM_INF = Pattern.compile("^#EXT-X-STREAM-INF(?::[\\s]*(.*))?$");
    private static final Pattern BANDWIDTH = Pattern.compile("BANDWIDTH=(\\d+)");
    private static final Pattern RESOLUTION = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");
    private static final Pattern CODECS = Pattern.compile("CODECS=\"([^\"]*)\"");
    private static final Pattern VIDEOURLS = Pattern.compile("videourls\\s*:\\s*\\[", Pattern.CASE_INSENSITIVE);
    private static final Pattern OBJ = Pattern.compile("\\{[^{}]*\\}");

    private HlsParser() {
    }

    /** 解析 Master Playlist，回傳所有可用的片源。 */
    public static List<StreamInfo> parseMaster(String content, URI baseUri) {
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
        Matcher bw = BANDWIDTH.matcher(attrs);
        if (bw.find()) {
            bandwidth = Long.parseLong(bw.group(1));
        }
        Integer width = null;
        Integer height = null;
        Matcher res = RESOLUTION.matcher(attrs);
        if (res.find()) {
            width = Integer.parseInt(res.group(1));
            height = Integer.parseInt(res.group(2));
        }
        String codecs = null;
        Matcher cs = CODECS.matcher(attrs);
        if (cs.find()) {
            codecs = cs.group(1);
        }
        URI uri = baseUri.resolve(uriStr.trim());
        return new StreamInfo(uri, bandwidth, width, height, codecs);
    }

    /**
     * 依需求選擇最佳片源：quality 例如 "720P" / "1080P" / "4K"，否則選取頻寬最高者。
     */
    public static HlsParser.StreamInfo chooseBest(List<StreamInfo> streams, String quality) {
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
                // ignore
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

    /** 解析 Media Playlist，取得分段 URI 清單與可能的加密資訊。 */
    public static MediaPlaylist parseMedia(String content, URI baseUri) {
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
                // EXTINF 下一行就是分段 URI
                uris.add(line.trim());
                pendingExtinf = null;
            }
        }
        return new MediaPlaylist(uris, keyMethod, keyUri, keyIv);
    }

    /** 解析 Movieffm 網頁內嵌的 videourls 陣列，回傳所有影片來源。 */
    public static List<VideoSource> parseVideourls(String content) {
        List<VideoSource> sources = new ArrayList<>();
        Matcher m = VIDEOURLS.matcher(content);
        if (!m.find()) {
            return sources;
        }
        int start = m.end() - 1; // at '['
        int depth = 0;
        int i = start;
        boolean inStr = false;
        char strCh = 0;
        while (i < content.length()) {
            char c = content.charAt(i);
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
        String arr = content.substring(start, i + 1);
        Matcher objs = Pattern.compile("\\{[^{}]*\\}", Pattern.DOTALL).matcher(arr);
        while (objs.find()) {
            String o = objs.group(0);
            int source = 0;
            int ep = 0;
            String urlB64 = "";
            String type = "";
            String qname = "";
            Matcher a = Pattern.compile("\"source\"\\s*:\\s*(\\d+)").matcher(o);
            if (a.find()) {
                source = Integer.parseInt(a.group(1));
            }
            a = Pattern.compile("\"url\"\\s*:\\s*\"([^\"]+)\"").matcher(o);
            if (a.find()) {
                urlB64 = a.group(1);
            }
            a = Pattern.compile("\"type\"\\s*:\\s*\"([^\"]+)\"").matcher(o);
            if (a.find()) {
                type = a.group(1);
            }
            a = Pattern.compile("\"ep\"\\s*:\\s*(\\d+)").matcher(o);
            if (a.find()) {
                ep = Integer.parseInt(a.group(1));
            }
            a = Pattern.compile("\"qname\"\\s*:\\s*\"([^\"]+)\"").matcher(o);
            if (a.find()) {
                qname = a.group(1);
            }
            sources.add(new VideoSource(decodeBase64Url(urlB64), source, ep, type, qname, ""));
        }
        return sources;
    }

    /** 從播放器 HTML 來源清單解析推薦資訊（data-idx → tuijian，例如 "推薦3" / "海外推薦19"）。 */
    public static Map<Integer, String> parseTuijianMap(String html) {
        Map<Integer, String> tuijianMap = new HashMap<>();
        if (html == null) {
            return tuijianMap;
        }
        Matcher m = Pattern.compile("<li[^>]*data-idx='(\\d+)'[^>]*>.*?tuijian'>([^<]*)</span>", Pattern.DOTALL).matcher(html);
        while (m.find()) {
            try {
                tuijianMap.put(Integer.parseInt(m.group(1)), m.group(2));
            } catch (NumberFormatException ignored) {
                // ignore
            }
        }
        return tuijianMap;
    }

    /** 依畫質選擇影片來源（如 "720P"），未指定則選取畫質最高者。 */
    public static VideoSource chooseSource(List<VideoSource> sources, String quality) {
        if (sources == null || sources.isEmpty()) {
            throw new IllegalStateException("找不到任何可用的影片來源");
        }
        if (quality == null || quality.isBlank()) {
            // 未指定畫質 → 選取最高解析度來源
            VideoSource best = sources.get(0);
            int bestRank = qualityRank(best.qname());
            for (VideoSource s : sources) {
                int r = qualityRank(s.qname());
                if (r > bestRank) {
                    best = s;
                    bestRank = r;
                }
            }
            return best;
        }
        String q = quality.trim().toUpperCase();
        for (VideoSource s : sources) {
            if (s.qname() != null && s.qname().toUpperCase().equals(q)) {
                return s;
            }
        }
        for (VideoSource s : sources) {
            if (s.qname() != null && s.qname().toUpperCase().startsWith(q)) {
                return s;
            }
        }
        return sources.get(0);
    }

    /** 依畫質排序（數值越高畫質越高），供 fallback 時由高到低嘗試。 */
    public static List<VideoSource> sortedByQuality(List<VideoSource> sources) {
        List<VideoSource> sorted = new ArrayList<>(sources);
        sorted.sort((a, b) -> Integer.compare(qualityRank(b.qname()), qualityRank(a.qname())));
        return sorted;
    }

    /** 估算畫質排名（數值越高畫質越高）。 */
    private static int qualityRank(String qname) {
        if (qname == null) {
            return 0;
        }
        String q = qname.trim().toUpperCase();
        if (q.contains("4K") || q.contains("UHD") || q.contains("2160")) {
            return 2160;
        }
        if (q.contains("1080") || q.contains("FULLHD") || q.contains("FHD")) {
            return 1080;
        }
        if (q.contains("720")) {
            return 720;
        }
        if (q.contains("HD")) {
            return 1080;
        }
        if (q.contains("480") || q.contains("SD")) {
            return 480;
        }
        return 0;
    }

    private static String decodeBase64Url(String b64) {
        if (b64 == null || b64.isEmpty()) {
            return "";
        }
        try {
            String s = java.net.URLDecoder.decode(b64, java.nio.charset.StandardCharsets.UTF_8);
            byte[] decoded = java.util.Base64.getDecoder().decode(s);
            String url = new String(decoded, java.nio.charset.StandardCharsets.UTF_8);
            // 解碼後可能再次出現百分號編碼（例如 https%3A%2F%2F... -> https://...）
            return java.net.URLDecoder.decode(url, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return b64;
        }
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
}
