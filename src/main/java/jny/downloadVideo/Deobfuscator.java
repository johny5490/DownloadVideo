package jny.downloadVideo;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dean Edwards 的 JavaScript 字串混淆解碼器（eval(function(p,a,c,k,e,d){...}) 形式）。
 *
 * 網站頁面常以 eval + base-36 token 陣列的方式混淆播放清單網址，
 * 例如：eval(function(p,a,c,k,e,d){e=function(c){return c.toString(36)};if(!''.replace(/^/,String)){while(c--){d[e(c)]=k[c]||e(c)}k=[function(e){return d[e]}];e=function(){return'\w+'};c=1};while(c--){if(k[c]){p=p.replace(new RegExp('\b'+e(c)+'\b','g'),k[c])}}return p}('...',16,16,'...'.split('|'),0,{}))
 *
 * 解碼後的字串中會含有真正的網址（例如 https://xxx/xxx/playlist.m3u8）。
 */
public final class Deobfuscator {

    private static final Pattern WORD = Pattern.compile("\\w+");

    private Deobfuscator() {
    }

    /**
     * 將混淆後的字串解碼為原本的字串。
     *
     * @param p 混淆後的字串（第一個參數）
     * @param a 數字參數（基數，例如 16 表示 base36）
     * @param c 數字參數（密碼表長度）
     * @param k token 陣列（以 "|" 分隔的字串需先 split 成個別 token）
     */
    public static String deobfuscate(String p, int a, int c, String[] k) {
        Map<String, String> d = new HashMap<>();
        int i = c;
        while (i != 0) {
            i = i - 1;
            String key = Integer.toString(i, 36);
            String val = (i >= 0 && i < k.length && k[i] != null && !k[i].isEmpty()) ? k[i] : key;
            d.put(key, val);
        }
        java.util.function.Function<String, String> lookup = w -> d.getOrDefault(w, w);
        int j = 1;
        // JS: while(c--){...} 且 c 已重置為 1 → 迴圈只執行一次
        while (j-- > 0) {
            Matcher m = WORD.matcher(p);
            StringBuilder sb = new StringBuilder();
            int end = 0;
            while (m.find()) {
                sb.append(p, end, m.start()).append(lookup.apply(m.group()));
                end = m.end();
            }
            sb.append(p, end, p.length());
            p = sb.toString();
        }
        return p;
    }
}