package jny.downloadVideo;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Movieffm 連續劇（drama）頁面取得「片源」清單（與網站「收起片源」區段的顯示一致），
 * 同時提供 getSource(url, episode) 以取得指定集數的片源（name + url 對列）。
 *
 * main 內固定 url / episode 後直接執行（episode 僅供介面一致；輸出為整個「收起片源」清單，不依 episode 篩選）：
 *  抓取連續劇網頁 HTML → 解析 tables（cl 為 ctuijian）的「片源 N <label>」項目
 *  （去除 <font> / </font> 標籤後即為網站顯示的文字，並附加「片源代碼:N」前綴）→ 逐行輸出。
 */
public final class MovieffmSeriesGetSource {

    public static void main(String[] args) {
        String url = "https://www.mvffm.net/drama/272247/";
        String episode = "01";
        try {
            String html = new HlsClient().fetchText(url);
            List<String> lines = parseSourceLines(html);
            for (String line : lines) {
                System.out.println(line);
            }
        } catch (Throwable t) {
            System.err.println("取得來源失敗: " + t.getMessage());
            System.exit(1);
        }
    }

    /**
     * 取得指定集數的片源（name + url 對列），僅含可達的來源。
     *
     * @param url     連續劇網頁的 url
     * @param episode 要取得的集數（如 "01"）
     * @return name 與 url 對的清單
     */
    public static List<String[]> getSource(String url, String episode) throws Exception {
        String html = new HlsClient().fetchText(url);
        List<String[]> eps = parseSeriesSources(html);
        List<String[]> out = new ArrayList<>();
        for (String[] e : eps) {
            if (!e[0].equals(episode)) {
                continue;
            }
            // 檢查 URL 是否可達（抓取到 m3u8）
            try {
                String content = new HlsClient().fetchText(e[1]);
                if (content.contains("#EXTM3U")) {
                    out.add(e);
                }
            } catch (Exception ignored) {
                // 此來源不可達，略過
            }
        }
        if (out.isEmpty()) {
            throw new IllegalStateException("找不到可用片源 for episode: " + episode);
        }
        return out;
    }

    /**
     * 從連續劇網頁的 videourls 陣列解析各集（name + url）。
     * 頁面內 videourls 為 [[{"name":"..","url":".."}, ...], ...]；
     * 這裡只取每筆 {"name":"..","url":".."} 的 name 與 url。
     */
    private static List<String[]> parseSeriesSources(String html) {
        List<String[]> out = new ArrayList<>();
        String arr = extractArray(html, "videourls:[");
        if (arr == null) {
            return out;
        }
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

    /**
     * 從頁面 HTML 的 tables 資料中解析推薦（tuijian）資訊。
     * tables:[{"ht":"...","cl":"ctuijian"}, ...]（內含 Unicode 轉義與 \/ 轉義）
     */
    private static Map<Integer, String> parseTuijianMap(String html) {
        Map<Integer, String> map = new HashMap<>();
        String arr = extractArray(html, "tables:[");
        if (arr == null) {
            return map;
        }
        String s = unescapeJsonLike(arr);
        // s 形如: [{"ht":"片源 1 <font>推荐20</font>","cl":"ctuijian"}, ...]
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{\"ht\":\"([^\"]*)\"\\s*,\\s*\"cl\":\"ctuijian\"\\}").matcher(s);
        while (m.find()) {
            String ht = m.group(1);
            // ht 內：第一個數字 = 片源編號，最後一個數字 = 推薦值
            java.util.regex.Matcher nm = java.util.regex.Pattern.compile("(\\d+)").matcher(ht);
            String idx = null;
            String val = null;
            while (nm.find()) {
                if (idx == null) {
                    idx = nm.group(1);
                }
                val = nm.group(1);
            }
            if (idx != null && val != null) {
                map.put(Integer.parseInt(idx), val);
            }
        }
        return map;
    }

    /**
     * 從頁面 HTML 的 tables（cl 為 ctuijian）中解析出「片源 N <label>」清單，
     * 與網站「收起片源」區段的顯示格式一致（去除 <font> / </font> 標籤），
     * 每行另附加代碼前綴（如 片源 1 推薦20 → 片源代碼:1  片源 1 推薦20）。
     *
     * ht 內含 <font> / </font> 標籤，去除後即為網站顯示的文字，例如：
     * 片源 1 <font>推薦20</font></font> → 片源 1 推薦20
     */
    private static List<String> parseSourceLines(String html) {
        List<String> lines = new ArrayList<>();
        String arr = extractArray(html, "tables:[");
        if (arr == null) {
            return lines;
        }
        String s = unescapeJsonLike(arr);
        // s 形如: [{"ht":"片源 1 <font>推薦20</font></font>","cl":"ctuijian"}, ...]
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{\"ht\":\"([^\"]*)\"\\s*,\\s*\"cl\":\"ctuijian\"\\}").matcher(s);
        while (m.find()) {
            String ht = m.group(1);
            String line = ht.replaceAll("<font>|</font>", "");
            if (!line.isEmpty()) {
                lines.add(formatSourceLine(line));
            }
        }
        return lines;
    }

    /**
     * 將「片源 N <label>」行加上代碼前綴，例如：
     * 片源 1 推薦20 → 片源代碼:1  片源 1 推薦20
     */
    private static String formatSourceLine(String line) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^片源\\s+(\\d+)").matcher(line);
        if (!m.find()) {
            return line;
        }
        return "片源代碼:" + m.group(1) + "  " + line;
    }

    /**
     * 將 JSON 字串中的 Unicode 轉義序列與 \/ 轉為可讀文字。
     */
    private static String unescapeJsonLike(String s) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            if (s.charAt(i) == '\\' && i + 1 < s.length() && s.charAt(i + 1) == 'u') {
                sb.append((char) Integer.parseInt(s.substring(i + 2, i + 6), 16));
                i += 6;
            } else if (s.charAt(i) == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '/') {
                sb.append('/');
                i += 2;
            } else {
                sb.append(s.charAt(i));
                i++;
            }
        }
        return sb.toString();
    }

    /**
     * 找出 html 中 marker（如 "videourls:["）之後的 [ ... ] 陣列字串。
     */
    private static String extractArray(String html, String marker) {
        int idx = html.indexOf(marker);
        if (idx < 0) {
            return null;
        }
        int start = html.indexOf('[', idx);
        if (start < 0) {
            return null;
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
        return html.substring(start, i + 1);
    }

    /** base64 解碼 URL（base64 → 百分號編碼字串 → 真正的 URL）。 */
    private static String decodeBase64Url(String b64) {
        if (b64 == null || b64.isEmpty()) {
            return null;
        }
        try {
            byte[] decoded = java.util.Base64.getDecoder().decode(b64);
            String s = new String(decoded, StandardCharsets.UTF_8);
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }
}