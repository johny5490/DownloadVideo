package jny.downloadVideo;

import java.net.http.HttpClient;
import java.time.Duration;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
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
 *   String url = "https://missav.ai/xvsr-911";
 *   String quality = null; // 不指定 → 自動選最好的畫質
 *   String output = "Missav-xvsr-911.mp4";
 *   String manualSource = null; // 可填寫完整 m3u8 URL
 */
public final class MissavDownloader {

    private static final Logger LOG = MovieffmDownloader.createFileLogger();

    private static final Pattern HLS_URL_PATTERN = Pattern.compile("https?://[^\\s'\"<>]+\\.m3u8");

    /** Dean Edwards 混淆 eval 開頭 marker 與結尾固定字串。 */
    private static final String EVAL_MARKER = "eval(function(p,a,c,k,e,d){";
    private static final String EVAL_BODY_END = "return p}";

    private static final String DEFAULT_URL = "https://missav.ai/xvsr-911";
    private static final String DEFAULT_OUTPUT = "Missav-xvsr-911.mp4";

    private MissavDownloader() {
    }

    public static void main(String[] args) {
        // TODO: 之後可以改成根據 args 傳入，這裡先寫死範例參數
        String url = "https://missav.ai/xvsr-911";
        String quality = null; // 不指定 → 自動選最好的畫質
        String output = "Missav-xvsr-911.mp4";
        String manualSource = null;
        try {
            run(url, quality, output, manualSource);
        } catch (Throwable t) {
            MovieffmDownloader.LOG.log(Level.SEVERE, "下載失敗", t);
            System.exit(1);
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

        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();

        String html = new HlsClient(client).fetchText(url, JavdayDownloader.browserHeaders(url));

        List<String> candidates;
        if (manualSource != null && !manualSource.isBlank()) {
            candidates = new ArrayList<>();
            candidates.add(manualSource.trim());
        } else {
            candidates = extractHlsUrls(html);
        }

        if (candidates.isEmpty()) {
            throw new IllegalStateException("找不到 HLS m3u8（Missav 網站沒有片源清單，但應該有影片播放清單）: " + url);
        }

        LOG.info("找到 " + candidates.size() + " 個 HLS 候選來源:");
        for (String u : candidates) {
            LOG.info("  HLS 候選: " + u);
        }

        Exception lastError = null;
        for (String hlsUrl : candidates) {
            try {
                LOG.info("嘗試 HLS 來源: " + hlsUrl);
                Path result = MovieffmDownloader.downloadHls(client, hlsUrl, quality, output, url);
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