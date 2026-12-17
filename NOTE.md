# DownloadVideo（影片下載器）— 開發筆記 / 交接備忘

## 專案目標

- 輸入三個站點的影片網址，自動解析影片 HLS 來源、下載影片、輸出 MP4（合併後移至指定路徑）：
  - Movieffm：`<movie page url>`
  - Missav：`<missav page url>`
  - Javday：`<javday video url>`
  - Movieffm 連續劇：`<drama page url>`（`MovieffmSeriesDownloader`）

## 技術棧

- Java 21 + Gradle 8.x（`plugins { id 'java'; id 'application' }`）
- 套件：`jny.downloadVideo`（目錄 `src/main/java/jny/downloadVideo/`）
- mainClass：`jny.downloadVideo.MovieffmDownloader`（build.gradle 目前設定此為 main）
- 外部依賴：Selenium 4（Missav headless browser fallback，Firefox + geckodriver）
- ffmpeg：預設 `D:\project\AutoSrt\tools\ffmpeg.exe`，可用環境變數 `FFMPEG_PATH` 覆蓋

## 各 Downloader 流程（各自獨立，不混用）

### MovieffmDownloader

1. `main` 固定 `url` / `quality` / `output` / `manualSource` → `run` → `downloadWithFallback`
2. `HlsClient.fetchText(url)` 抓電影頁面 HTML（含 User-Agent）
3. `HlsParser.parseVideourls(html)` 解析 `videourls:[...]` 陣列
4. `chooseSource` / `chooseBest` 選來源（quality 未指定 → 最高畫質；有指定如 `720P` → 精確/前綴比對）
5. 若選到的 URL 是 Master Playlist（含 `#EXT-X-STREAM-INF`），再解析 Media Playlist
6. 抓 Media Playlist，下載並解密各分段（`fetchBytes` + 重試 3 次）
7. 若有 `#EXT-X-KEY:METHOD=AES-128,...` → `fetchKey` + `ivForSegment` 解密
8. `FfmpegMerger.merge(segments, output)` → 產生 `ffconcat version 1.0` + `file '...'` 清單 → `ffmpeg -y -f concat -safe 0 -i list -c copy out.mp4`

### MovieffmSeriesDownloader（連續劇指定集數）

1. `main` 固定 `url` / `manualSource` / `episode` / `output` → `run`（`manualSource` 可填：空白（自動）、完整 m3u8 URL（含 `://`）、來源名稱（如 `"01"`），或片源代碼（如 `"1"` / `"14"`；數字 N 對應「片源代碼:N」清單的第 N 個來源群組））
2. 抓取連續劇網頁 HTML → 解析 `videourls`（陣列內含多組來源，每組內有各集 `{"name":"..","url":".."}`）
3. 依 `episode`（如 `"01"`）篩選候選來源，並嘗試每個候選的 URL，取第一個可取得 m3u8 的來源（部分來源群組的 CDN 網址會 404，需跳過）
4. HLS（Master Playlist → Media Playlist）→ 下載分段 → 解密（如有 `#EXT-X-KEY`）→ ffmpeg merge
5. 此類別自包含（內聯 HTTP client、HLS 解析、AES-128 解密、ffmpeg 合併），不引用 `MovieffmDownloader` / `HlsClient` / `HlsParser` / `FfmpegMerger`

### MovieffmSeriesGetSource（連續劇指定集數片源）

1. `main` 固定 `url` / `episode` → 抓取連續劇網頁 HTML
2. 解析 `tables`（`cl` 為 `ctuijian`）的「片源 N <label>」項目，去除 `<font>` / `</font>` 標籤後即為網站顯示的文字，並附加「片源代碼:N」前綴（如 `片源代碼:1  片源 1 推薦20`），逐行輸出（與網站「收起片源」區段顯示一致；`main` 輸出整個清單，不依 `episode` 篩選）
3. 另有 `getSource(url, episode)`：抓取 HTML → 解析 `videourls`（陣列的陣列，`name` + `url`）→ 篩選 `name` 與 `episode` 一致的條目，僅保留 URL 可達（抓取到含 `#EXTM3U` 的 m3u8）的片源

### MissavDownloader

1. `main` 固定 `url` / `quality` / `output` / `manualSource`（通常未指定來源，quality 未指定 → 最高畫質）
2. HTTP 抓取頁面 → 解析 HLS m3u8 → 候選來源先按解析度（URL 內 `WxH`）由高到低排序（`orderCandidatesByQuality`；有指定畫質如 `720P` 時只保留對應畫質）→ 依畫質選擇/嘗試來源（未指定畫質優先最高畫質）→ 解析 Media Playlist
3. 分段抓取：優先用 headless browser（Firefox + Selenium）batch 取得多個分段（chunk 50 個，`Promise.all`；script 為單一表達式且以 `return` 開頭，每筆為 `fetch(url).then(r=>r.arrayBuffer()).then(b=>btoa(...))`，結果為 base64 字串陣列，Java 端 Base64 decode）；任何 chunk 失敗 → 整段 batch 丟棄，fallback 逐檔 browser → Java client
4. 解密（`AES-128` + `ivForSegment`）→ 寫暫存分段 → ffmpeg merge → move

### JavdayDownloader

1. `main` 固定 `url` / `quality` / `output` / `manualSource`
2. 抓取頁面 → 解析 HLS → 選畫質 → 下載分段 → 解密 → ffmpeg merge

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

5. **ffmpeg 內部下載曾失敗**：`ffmpeg -i <m3u8>` 內部連 某個 CDN 主機 會失敗（tcp error -138）。解法：改由 Java `HlsClient` 下載分段後，用本地 concat 合併。已驗證 Java 端下載成功。

6. **網路抖動**：某個 CDN 主機 連線有時 timeout（Java `HttpConnectTimeoutException`），已加 `fetchBytes` 重試 3 次。

7. **ffmpeg 等待逾時**：合併前設 30 分鐘（影片大、下載慢）。

8. **Missav 分段取得**：Java client 在 Missav / Cloudflare 前有時被擋（403，且重試慢）；優先用 headless browser 的 fetch，失敗 fallback 到 Java client。browser batch 已實作（chunk 50，`Promise.all`；script 必須以 `return` 開頭且為單一表達式，否則 Firefox 端會 SyntaxError：missing ) after argument list，batch 會失敗並 fallback）。

9. **Missav 候選來源排序**：Missav 候選為 Media Playlist（URL 內含解析度，如 `.../1280x720/video.m3u8` 或 `.../720p/video.m3u8`）。`run()` 會先排序（由高到低）再逐一嘗試，未指定畫質時優先嘗試最高畫質（此前曾依瀏覽器回傳順序（640x360 在前）且第一個成功即 return，導致只下載 640x360）；有指定畫質（如 `720P`）時只保留對應解析度高度的來源。

10. **Movieffm 來源不可達（某個 CDN 主機）**：部分來源的分段主機在 Java / 本機環境無法連線（TCP connect 失敗約 22 秒，port 80 上同一路徑 404），因此固定 `manualSource` 會導致下載全部失敗。Movieffm 現以 `manualSource = null` 自動 fallback：依畫質由高到低嘗試來源，自動跳過分段主機不可達的來源（如某個不可達的 CDN 失敗後改用另一個可達的 CDN 成功）。

10. **Movieffm 連續劇有多組來源（`videourls` 為陣列的陣列）**：同一集在不同來源群組中重複出現；部分群組的 CDN 網址會 404（如某個 CDN 網址），實際可用的是其他群組的 URL（如某 CDN）。`MovieffmSeriesDownloader` 會依 episode 篩選後嘗試每個候選 URL，取第一個可取得 `#EXTM3U` 的來源，自動跳過失效的。

11. **main 內固定參數（不支援 args）**：各 Downloader 的 `main` 只能寫死 `url` / `quality` / `output` / `manualSource`，之後若要換目標網址，必須直接改這幾個變數。README 與各 class javadoc 中的參數範例使用佔位符（如 `<movie page url>`、`<output file>`），不要寫死具體網址，避免與實際 `main` 不一致而誤導。

## 驗證紀錄

- 2026-12-15：Movieffm 改用 `manualSource = null`（自動 fallback），跳過分段主站不可達的來源（某個不可達的 CDN 失敗 → 改用另一個可達的 CDN）→ `the-man-with-the-bag` 下載 2289/2289 分段、合併 → `搶救聖誕劫.mp4`（≈1.78 GB, h264 1920x800 + AAC，ffmpeg decode OK），temp/ 已清理。
- 2026-12-03：Movieffm 完整端到端成功 — 2137 個分段下載、解密、合併 → `way-of-the-warrior-kid.mp4`（849 MB，MP4 有效）。
- 最終選來源（最高畫質）：某個 master playlist URL（含解析度資訊）
- 2026-12-14：Missav browser-first + batch 取得分段 → 1798/1798 成功 → merge OK；Javday 1422/1422 成功；Movieffm 9425/9425 成功（來源某個可達 CDN）。
- 2026-12-15：Missav 候選來源排序修正（由高到低，quality 如 `720P` 時過濾；URL 內解析度支援 `WxH`（如 `/1280x720/`）與 `Np`（如 `/720p/`）格式）→ 改用最高畫質來源；mida-409（候選 `/360p/`,`/480p/`,`/720p/`）輸出 MP4 為 1280x720。
- 2026-12-16：新增 `MovieffmSeriesDownloader`（連續劇指定 episode，自包含）— `<drama page url>`、`episode = "01"` → 自動跳過 `videourls` 第一組來源的失效 CDN URL（404），改用可用來源（某 master playlist → media playlist）→ `01.mp4`（≈287 MB, ffmpeg merge OK），temp/ 已清理。

## 已知狀況

- 上次執行（最高畫質模式）因 CDN 網路暫時性連線 timeout 失敗；非程式 bug。
- Gradle wrapper 尚未建立；需本機安裝 Gradle 8.x 與 JDK 21。