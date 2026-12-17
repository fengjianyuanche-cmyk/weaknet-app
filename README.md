# 弱網限速器（WeakNetLimiter）

Kotlin Android 本機 `VpnService` 專案，目標是手機遊戲弱網測試：固定 KB/s 輸入、滑桿、App 選擇、懸浮球與瞬斷控制。

## 已包含

- 1–1000 的整數 KB/s 驗證；`1 KB/s = 1024 Bytes/s`。
- `VpnService.Builder.addAllowedApplication()` 單一 App 過濾。
- IPv4 與 IPv6 路由建立：`0.0.0.0/0`、`::/0`。
- 512 Bytes quanta 的令牌桶限速器。
- `SYSTEM_ALERT_WINDOW` 懸浮控制面板：套用限速、瞬斷 0、恢復正常。
- 前景服務與 VPN 授權流程。
- 內嵌 MIT 授權的 HevSocks5Tunnel，真正處理 TUN 到 TCP/UDP 的 IPv4/IPv6 轉送。
- App 內建 loopback-only SOCKS5 代理；其上游 socket 使用 `VpnService.protect()`，不會重新進入 VPN。
- SOCKS5 TCP relay 與 UDP ASSOCIATE relay 都以 512 Bytes buffer 套用雙向令牌桶。

## 轉送架構與限制

`VpnService.establish()` 本身只會把流量導入 TUN，因此本版本已整合官方 HevSocks5Tunnel native engine。服務啟動本機 SOCKS5 server，Hev 使用該 loopback server 轉送 TCP/UDP；本機 server 對每條 TCP relay 與 UDP relay 以 512 Bytes buffer 呼叫 `TokenBucket.awaitPermit()`，而直接外連的 socket 會先呼叫 `VpnService.protect()`。

這個設計不需要外部雲端或遠端代理伺服器；它使用裝置本身的網路連線直接出網。HevSocks5Tunnel 的 UDP relay 依 SOCKS5 UDP ASSOCIATE 工作，若特定遊戲使用非標準或加密自訂傳輸，仍可能需要針對該遊戲做相容性測試。

## Android Studio 編譯

1. 使用 Android Studio Ladybug 或更新版本，開啟本資料夾 `weaknet-limiter/`。
2. 等待 Gradle Sync；若提示 SDK，安裝 Android SDK Platform 35、Build-Tools 35.x、Android SDK Command-line Tools。
3. 連接 Android 8.0（API 26）以上測試機或啟動模擬器。
4. 執行 `app` configuration，或在 Terminal 執行：

   ```bash
   ./gradlew assembleDebug
   ```

5. APK 預期位於 `app/build/outputs/apk/debug/app-debug.apk`。

目前提供的是 Gradle Kotlin DSL 工程檔；本沙盒沒有 Android SDK/Gradle，因此無法在此環境直接產出 APK。Android Studio 第一次開啟會自動補齊 Gradle Wrapper/下載相容工具鏈。GitHub Actions 會在每次 push 時安裝 SDK 35、NDK 27.2、編譯 Hev native libraries，再把 `app-debug.apk` 上傳為 Artifact。

## 測試步驟

1. 安裝 APK。
2. 開啟 App，輸入 1–1000 KB/s。
3. 允許「顯示在其他應用程式上層」與 VPN 連線確認。
4. 選擇「全部 App」或指定遊戲 package。
5. 使用懸浮面板驗證限速、瞬斷與恢復按鈕。

## 主要實作位置

- `WeakNetworkVpnService.kt`：建立 TUN、loopback SOCKS5、Hev 設定與啟停。
- `LocalSocks5Proxy.kt`：直連 TCP CONNECT、UDP ASSOCIATE 與雙向限速。
- `TokenBucket.kt`：每個方向的 512 Bytes 令牌桶。
- `third_party/hev-socks5-tunnel`：HevSocks5Tunnel native source；GitHub Actions 以 NDK 編譯。
- `.github/workflows/build.yml`：自動產出可下載 APK Artifact。

請勿把這個工具用於繞過其他 App 的安全機制；它適合自己的裝置、自己的遊戲測試與授權的 QA 環境。
