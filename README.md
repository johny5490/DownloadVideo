# DownloadVideo（影片下載器）

一個使用 **Java 21 + Gradle** 開發的影片下載程式，可解析 **Movieffm**（`mvffm.net`）、**Missav**（`missav.ai`）與 **Javday**（`javday.app`）的影片 HLS 播放清單，下載影片分段並合併成 MP4。

三個站點各自有自己的 Downloader，各自獨立處理、不混用：

- `MovieffmDownloader.java` — Movieffm（mvffm.net）影片下載
- `MissavDownloader.java` — Missav（missav.ai）影片下載（含 headless browser fallback、批次取得分段）
- `JavdayDownloader.java` — Javday（javday.app）影片下載
- `MovieffmSeriesDownloader.java` — Movieffm 連續劇（drama）指定集數下載（自包含，不共用 MovieffmDownloader 程式）

## 功能

- 支援 Movieffm 網頁的影片來源解析（HTML 內嵌 `videourls`，base64 編碼的 HLS URL）
- 支援 Movieffm 連續劇指定 episode（如 `"01"`）下載，且會自動跳過失效的來源候選
- 支援指定畫質（如 `"720P"` / `"1080P"` / `"HD"`）
- 支援 HLS `#EXT-X-KEY` 的 **AES-128** 加密解密（含分段 IV 連續遞增）
- 使用 ffmpeg 將 MPEG-TS 分段合併成 MP4
- 未指定來源時自動 fallback：依畫質由高到低嘗試，某個來源失敗自動改用下一個

- Missav：沒有提供「片源」清單，但有畫質選項；未指定畫質時使用最好的畫質（Master Playlist 中頻寬最高者）；候選來源依 URL 內解析度（如 `1280x720`、`720p`）由高到低排序（未指定畫質時優先嘗試最高畫質；有指定畫質如 `720P` 時只保留對應畫質的來源）。分段抓取優先用 headless browser（Firefox + Selenium）batch（chunk 50 個分段，`Promise.all` 一次取得多筆 base64），batch 失敗時 fallback 逐檔 browser → Java client。
- Javday：自動解析影片清單（含推薦資訊 `recommend=`），支援手動指定來源與 fallback。

## Missav 批次分段抓取細節

Missav 分段抓取優先走 headless browser（Firefox + Selenium）的 batch：

- 分段 URL 依 `BROWSER_FETCH_BATCH_SIZE = 50` 分 chunk，每個 chunk 產生一個 JS script 並以 `executeScript` 執行。
- script 必須以 `return` 開頭、且為單一表達式（例如 `return Promise.all([fetch("url").then(function(r){ return r.arrayBuffer(); }).then(function(b){ ... return btoa(s); }), ...])`）。若 script 不以 `return` 開頭，或 `fetch("url")` 漏掉 `)` 關閉，Firefox 會報 `SyntaxError: missing ) after argument list`，batch 即失敗。
- 每筆 `fetch(url)` → `r.arrayBuffer()` → `btoa`（base64）；`Promise.all` 回傳 base64 字串陣列，Java 端 Base64 decode 成 `byte[]`。
- 任一 chunk 失敗（語法錯誤、執行例外、回傳數量不符）→ 整段 batch 丟棄，改用逐段 `fetchSegmentViaBrowser` → 再 fallback 到 Java client。
- batch 成功時不會記錄任何 fallback 訊息；只有發生 fallback 時才會 log「Browser 批次取得分段失敗」。

## 環境需求

- JDK 21（或相容版本）
- Gradle 8.x
- [ffmpeg](https://ffmpeg.org/)（本機 `PATH` 或設定 `FFMPEG_PATH` 環境變數；預設 `D:\project\AutoSrt\tools\ffmpeg.exe`）
- Missav 瀏覽器 fallback 需要 Firefox + geckodriver（Selenium）

## 建置

```bash
gradle build
```

## 執行

`MovieffmDownloader` / `MissavDownloader` / `JavdayDownloader` / `MovieffmSeriesDownloader` / `MovieffmSeriesGetSource` 各自的 `main` 方法中已固定寫死範例參數（之後可以修改這些變數調整下載目標）：

```java
// MovieffmDownloader
String url = "<movie page url>";
String quality = null; // 例如 "720P"
String output = "<output file>";
String manualSource = null; // 手動指定來源；null 則自動 fallback

// MovieffmSeriesDownloader（連續劇，指定 episode）
String url = "<drama page url>";
String manualSource = ""; // 空白則以 episode 指定；也可填來源名稱（如 "01"）或片源代碼（如 "1"）
String episode = "01";
String output = episode + ".mp4";

// MovieffmSeriesGetSource（連續劇，輸出帶代碼的「片源 N」清單）
String url = "<drama page url>";
String episode = "01";
```

- 未指定 `manualSource` 時：自動 fallback（依畫質由高到低嘗試、失敗自動改用下一個來源），並自動跳過分段主機無法連線的來源（例如某個 CDN 主機）。
- 指定 `manualSource` 後則只使用該來源；`manualSource` 可填：空白（自動）、完整 m3u8 URL（含 `://`）、來源名稱（如 `"01"`），或片源代碼（如 `"1"` / `"14"`；數字 N 對應「片源代碼:N」清單的第 N 個來源群組）`MovieffmSeriesGetSource` 輸出的每行另帶「片源代碼:N」前綴，可作為 `manualSource` 的取值。

Missav / Javday 同理，各自固定 `url` / `quality` / `output` / `manualSource`。

或產出可執行 JAR：

```bash
gradle installDist
java -jar build/install/DownloadVideo/bin/DownloadVideo
```

## 使用範例

```bash
java -jar build/install/DownloadVideo/bin/DownloadVideo
```

## 程式架構

```
src/main/java/jny/downloadVideo/
├── MovieffmDownloader.java : Movieffm 主流程：來源解析、分段下載、合併
├── MovieffmSeriesDownloader.java : Movieffm 連續劇指定集數下載（自包含：HTTP/HLS/AES/ffmpeg 邏輯內聯）
├── MovieffmSeriesGetSource.java : Movieffm 連續劇的片源解析（main 輸出帶「片源代碼:N」前綴的「片源 N」清單（整個「收起片源」清單，不依 episode 篩選）；另有 getSource(url, episode) 取得指定 episode 的可用 m3u8 URL）
├── MissavDownloader.java   : Missav 主流程：HLS 解析、分段下載、合併
├── JavdayDownloader.java   : Javday 主流程：來源解析、分段下載、合併
├── HlsClient.java   : HTTP 抓取（java.net.http + User-Agent + 重試 + SSL 容錯）
├── HlsParser.java   : m3u8 解析 + Movieffm videourls 解析 + base64 解碼 + 畫質選擇
├── MovieffmGetSource.java : Movieffm 來源清單解析（僅回傳 Java client 可達的來源）
├── FfmpegMerger.java: ffmpeg concat 合併成 MP4
└── Deobfuscator.java: Dean Edwards 混淆解碼
```

## 輸出

- 下載完成後會產生 MP4 檔案（例如 `家弒服務.mp4`）
- 中間分段暫存於 `temp/` 目錄，合併完成後清理
- Log 寫至 `log/` 目錄