# Moneylook Server

自架網頁版。同一套同步引擎在你自己的機器上用 Chrome 執行擴充腳本，登入銀行、抓餘額與交易，資料存在本機。

本文從零開始：架設 server → 安裝第一個擴充 → 設定銀行登入 → 完成第一次同步。

## 需求

| 項目 | 說明 |
| --- | --- |
| JDK 17 | `java -version` 須為 17 |
| Google Chrome | 擴充腳本以已安裝的 Chrome（headless）執行，server 不會自行下載瀏覽器 |
| Git | 取得本 repo 與擴充 repo |

## 1. 架設 server

取得程式碼並啟動：

```bash
git clone https://github.com/twkevinzhang/moneylook.git
cd moneylook
./gradlew :server:run
```

看到 `Responding at http://127.0.0.1:8787` 即啟動完成。瀏覽器開 <http://127.0.0.1:8787>，首次為空白首頁：

<img src="docs/first-sync/01-home-empty.png" width="280" alt="空白首頁">

| 環境變數 | 預設 | 說明 |
| --- | --- | --- |
| `MONEYLOOK_EXTENSIONS_DIR` | 空 | 選填。擴充 repo 的本機 checkout；設了，啟動時會安裝其中的彰化銀行與台新銀行 |
| `MONEYLOOK_DATA_DIR` | `~/.moneylook-server` | 資料庫 `moneylook.db` 與加密金鑰 `master.key` |
| `MONEYLOOK_PORT` | `8787` | 監聽埠 |
| `MONEYLOOK_ALLOWED_HOSTS` | 空 | 逗號分隔的遠端主機名稱，見下方「從手機連線」 |

### 安全邊界

- 只監聽 `127.0.0.1`，網頁**沒有登入機制**。能連到這個埠的人就能看到並操作所有銀行資料。
- 登入資料以 AES-GCM 加密存入資料庫，金鑰 `master.key` 在資料資料夾內、僅本人可讀。遺失 `master.key` 就無法解開已存的登入資料；備份時兩者要一起備份。
- 銀行回應內容與卡號同樣加密；同步失敗的錯誤訊息、堆疊與診斷以明文存放，可能含銀行回應片段，不要把資料庫檔交給別人。
- 擴充腳本拿得到完整帳密，且可連線任意公開網址。只新增你信任的來源，只安裝你信任的擴充。能開啟網頁的人也能新增來源並安裝擴充。

### 從手機連線

用 [Tailscale](https://tailscale.com) 把 server 轉成 tailnet 內的 HTTPS 網址，並把該主機名稱告訴 server：

```bash
tailscale serve --bg 8787
MONEYLOOK_ALLOWED_HOSTS=my-mac.tailnet-name.ts.net ./gradlew :server:run
```

不在清單內的 Host 一律回 403。

## 2. 安裝第一個擴充

開啟 **設定 → 擴充**（<http://127.0.0.1:8787/extensions>）。來源預設有官方的 `twkevinzhang/moneylook-extensions`：

1. 點來源，選要安裝的銀行（目前支援彰化銀行、台新銀行等）。
2. 確認頁會列出 commit、腳本 SHA-256 與會讀取的欄位。按「確認安裝」後，server 會用同一個 commit 重新下載，腳本內容與確認時不同就拒絕安裝。
3. 回到清單，銀行出現在「已安裝」就完成。

更新：來源清單中顯示「更新」的銀行，重新走一次確認。新增其他來源：**擴充 → 新增來源**，貼上 `https://github.com/擁有者/repo`，確認後才會加入。移除擴充會一併刪除該銀行已儲存的登入資料，帳戶與交易明細保留。

## 3. 設定銀行登入

開 **銀行**（<http://127.0.0.1:8787/banks>）。尚未設定的銀行顯示「設定登入資料」：

<img src="docs/first-sync/03-banks-unconfigured.png" width="280" alt="尚未設定的銀行">

點進彰化銀行，填入網路銀行的三個欄位後按 **儲存**：

<img src="docs/first-sync/04-credentials.png" width="280" alt="登入資料表單">

- 欄位由擴充宣告，不同銀行欄位不同。
- 密碼欄儲存後不會再顯示；之後編輯時留空代表保留原值。
- 「啟用排程」目前停用，server 只支援手動同步。

儲存後回到銀行頁，該銀行出現同步按鈕與登入摘要：

<img src="docs/first-sync/05-banks-configured.png" width="280" alt="已設定登入資料">

## 4. 完成第一次同步

按銀行標題列右側的重新整理圖示。同步時該列顯示「同步中」，頁面每 2 秒自動更新，完成後帳戶與餘額出現：

<img src="docs/first-sync/06-synced.png" width="280" alt="同步完成的銀行頁">

首頁的淨值與「N 家銀行，剛剛同步」隨之更新：

<img src="docs/first-sync/07-home.png" width="280" alt="同步後的首頁">

> 截圖使用示範帳密與假資料，不是真實銀行回應。

同步失敗或部分失敗時，銀行列會顯示原因：帳密被拒絕會連到登入資料頁；其餘可從 **同步紀錄** 點進該次紀錄，查看錯誤訊息與堆疊。銀行網站維護時，登入頁會被導向維護頁，錯誤訊息會顯示 `HTTP 302`（例如網路郵局夜間維護），維護結束後再同步即可。為避免重複送出登入，server 重啟後不會重播未完成的同步，須手動再按一次。

## 下一步

- 已有 Android 版資料：首頁 **從 Android 匯入**，依序匯入帳號密碼、交易明細、分類規則。
- 分類：**設定 → 自動分類** 管理規則、重新分類。
- 匯出：交易明細、規則與帳號密碼可匯出 CSV。
