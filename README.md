# DownloadVideo（Movieffm 影片下載器）

一個使用 **Java + Gradle** 開發的影片下載程式，可解析 Movieffm（`mvffm.net`）的影片 HLS 播放清單，下載影片分段並合併成 MP4。

## 功能

- 支援 Movieffm 網頁的影片來源解析（HTML 內嵌 `videourls`，base64 編碼的 HLS URL）
- 支援指定畫質（如 `"720P"` / `"1080P"` / `"HD"`）
- 支援 HLS `#EXT-X-KEY` 的 **AES-128** 加密解密（含分段 IV 連續遞增）
- 使用 ffmpeg 將 MPEG-TS 分段合併成 MP4
- 未指定來源時自動 fallback：依畫質由高到低嘗試，某個來源失敗自動改用下一個

## 環境需求

- JDK 21（或相容版本）
- Gradle 8.x
- [ffmpeg](https://ffmpeg.org/)（本機 `PATH` 或設定 `FFMPEG_PATH` 環境變數；預設為 `C:\testProject\AutoSrt\tools\ffmpeg.exe`）

## 建置

```bash
gradle build
```

## 執行

`Main.java` 的 `main` 方法中已固定寫死範例參數（之後可直接修改這些變數調整下載目標）：

```java
String url = "https://www.mvffm.net/movies/way-of-the-warrior-kid/";
String quality = null; // 例如 "720P"
String output = "way-of-the-warrior-kid.mp4";
String manualSource = null; // 手動指定來源；null 則自動 fallback
```

- 未指定 `manualSource` 時：程式會自動列出所有可選來源，並依畫質由高到低嘗試、某個來源失敗自動 fallback 到下一個來源。
- 指定 `manualSource` 後則只使用該來源。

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
├── MovieffmDownloader.java : 主流程：來源解析、分段下載、合併
├── HlsClient.java   : HTTP 抓取（java.net.http + User-Agent + 重試）
├── HlsParser.java   : m3u8 解析 + Movieffm videourls 解析 + base64 解碼 + 畫質選擇
└── FfmpegMerger.java: ffmpeg concat 合併成 MP4
```

## 輸出

- 下載完成後會產生 MP4 檔案（例如 `way-of-the-warrior-kid.mp4`）
- 中間分段暫存於系統暫存目錄，合併完成後清理
