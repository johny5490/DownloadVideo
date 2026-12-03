# DownloadVideo（Movieffm 影片下載器）— 開發筆記 / 交接備忘

## 專案目標

- 輸入 Movieffm 電影網址（如 `https://www.mvffm.net/movies/way-of-the-warrior-kid/`）
- 自動解析影片 HLS 來源、下載影片、輸出 MP4（合併後移至指定路徑）

## 技術棧

- Java 21 + Gradle 8.x（`plugins { id 'java'; id 'application' }`）
- 套件：`jny.downloadVideo`（目錄 `src/main/java/jny/downloadVideo/`）
- mainClass：`jny.downloadVideo.Main`
- 外部依賴：無（JDK 內建 `java.net.http.HttpClient`、`javax.crypto`）
- ffmpeg：預設 `C:\testProject\AutoSrt\tools\ffmpeg.exe`，可用環境變數 `FFMPEG_PATH` 覆蓋

## 完整流程（目前已驗證可行）

1. `Main.run()` 收到參數（目前 `main` 寫死 demoArgs：電影網址 + `-o way-of-the-warrior-kid.mp4`）
2. `HlsClient.fetchText(url)` 抓電影頁面 HTML（含 User-Agent）
3. `HlsParser.parseVideourls(html)` 解析 `videourls:[...]` 陣列
4. `HlsParser.chooseSource(sources, quality)` 選來源（quality 未指定 → 最高畫質；有指定如 `720P` → 精確/前綴比對）
5. 若選到的 URL 是 **Master Playlist**（含 `#EXT-X-STREAM-INF`），再 `chooseBest` 往下解析到 Media Playlist
6. 抓 Media Playlist，下載各分段（`fetchBytes` + 重試 3 次）
7. 若有 `#EXT-X-KEY:METHOD=AES-128,...` → `fetchKey` + `ivForSegment` 解密
8. `FfmpegMerger.merge(segments, output)` → 產生 `ffconcat version 1.0` + `file '...'` 清單 → `ffmpeg -y -f concat -safe 0 -i list -c copy out.mp4`

## ⚠️ 重要陷阱 / 已踩過的坑（避免重踩）

1. **ffmpeg concat 清單必須以 `ffconcat version 1.0` 開頭**，否則：
   `Error opening input: Invalid data found when processing input`
   → 錯誤訊息會誤導人以為是分段檔案問題。

2. **base64 解碼需要雙重解碼**：
   - `videourls` 內的 base64 → Base64 decode → 得到 `https%3A%2F%2F...`（百分號編碼）
   - 再做一次 `URLDecoder.decode` → 得到真正的 `https://...`
   - 漏掉第二步會拿到 `https%3A%2F%2F...` 當成 URL → ffmpeg 開不下去。

3. **選到的來源可能需要再往一層**：有些 `videourls` entry 的 URL 是 Master Playlist（如 `.../GgeItElw/index.m3u8` 內含 `#EXT-X-STREAM-INF` 指向 `/20261125/GgeItElw/2000kb/hls/index.m3u8`），必須用 `parseMaster` → `chooseBest` 再解析 Media Playlist，否則分段列表會是空的、concat 清單無檔案、ffmpeg 失敗。

4. **AES-128 解密**：必須依分段序號遞增 IV（`IV_base + segmentIndex * 16`），不能所有分段都用同一個 IV。

5. **ffmpeg 內部下載曾失敗**：`ffmpeg -i <m3u8>` 內部連 `c.baisiweiting.com:18443` 會失敗（tcp error -138）。解法：改由 Java `HlsClient` 下載分段後，用本地 concat 合併。已驗證 Java 端下載成功。

6. **網路抖動**：`c.baisiweiting.com:18443` 連線有時 timeout（Java `HttpConnectTimeoutException`），已加 `fetchBytes` 重試 3 次。

7. **ffmpeg 等待逾時**：合併前設 30 分鐘（影片大、下載慢）。

## 驗證紀錄

- 2026-12-03：完整端到端成功 — 2137 個分段下載、解密、合併 → `way-of-the-warrior-kid.mp4`（849 MB，MP4 有效）。
- 最終選來源（最高畫質）：`https://hd.kuktxu.com/play/e5yArnve/index.m3u8`

## 已知狀況

- 上次執行（最高畫質模式）因 CDN 網路暫時性連線 timeout 失敗；非程式 bug。
- Gradle wrapper 尚未建立；需本機安裝 Gradle 8.x 與 JDK 21。
