package jny.downloadVideo;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Movieffm 網頁的影片來源（HLS m3u8）解析工具。
 *
 * 流程：
 *  1. 抓取電影網頁 HTML
 *  2. 從 HTML 的 videourls 陣列解析 base64 編碼的 HLS 網址
 *  3. 若 videourls 解析失敗，改從頁面中擷取第一個 HLS m3u8 網址
 *  4. 依畫質由高到低排序，回傳可下載的片源列表
 *
 * 使用方式：
 *   List<VideoSource> sources = MovieffmGetSource.getSource("https://www.mvffm.net/movies/the-man-with-the-bag/");
 */
public final class MovieffmGetSource {

    private static final Pattern HLS_URL_PATTERN = Pattern.compile("https?://[^\\s'\"<>]+\\.m3u8");

    private MovieffmGetSource() {
    }

    /**
     * 依網址抓取該電影頁面，回傳所有可用的影片來源列表（依畫質由高到低排序）。
     *
     * @param url 例如 https://www.mvffm.net/movies/the-man-with-the-bag/
     * @return 可下載的影片來源列表
     */
    public static List<HlsParser.VideoSource> getSource(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("url 不可為空");
        }
        String html = new HlsClient().fetchText(url);
        List<HlsParser.VideoSource> sources = HlsParser.parseVideourls(html);
        if (sources.isEmpty()) {
            String hlsUrl = extractHlsUrl(html);
            if (hlsUrl != null) {
                sources = new ArrayList<>();
                sources.add(new HlsParser.VideoSource(hlsUrl, 0, 0, "mvffm", "", ""));
            }
        }
        Map<Integer, String> tuijianMap = HlsParser.parseTuijianMap(html);
        List<HlsParser.VideoSource> result = new ArrayList<>();
        for (int i = 0; i < sources.size(); i++) {
            HlsParser.VideoSource s = sources.get(i);
            String tuijian = tuijianMap.getOrDefault(i, s.tuijian() == null ? "" : s.tuijian());
            result.add(new HlsParser.VideoSource(s.url(), s.source(), s.ep(), s.type(), s.qname(), tuijian));
        }
        if (result.isEmpty()) {
            throw new IllegalStateException("找不到影片來源（HLS m3u8 解析失敗）: " + url);
        }
        return HlsParser.sortedByQuality(result);
    }

    /** 從頁面 HTML 中擷取第一個 HLS m3u8 網址（videourls 解析失敗時使用）。 */
    private static String extractHlsUrl(String html) {
        if (html == null) {
            return null;
        }
        Matcher m = HLS_URL_PATTERN.matcher(html);
        if (m.find()) {
            return m.group(0);
        }
        return null;
    }

    public static void main(String[] args) {
        String url = "https://www.mvffm.net/movies/the-man-with-the-bag/";
        try {
            List<HlsParser.VideoSource> sources = getSource(url);
            for (HlsParser.VideoSource s : sources) {
                System.out.println("來源: url=" + s.url() + ", source=" + s.source() + ", ep=" + s.ep() + ", type=" + s.type() + ", qname=" + s.qname() + ", tuijian=" + s.tuijian());
            }
        } catch (Throwable t) {
            System.err.println("取得來源失敗: " + t.getMessage());
            System.exit(1);
        }
    }
}