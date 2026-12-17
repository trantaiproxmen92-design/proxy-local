# Java Web Proxy Local — Multi-Port Anti-Leak Proxy & Reverse Proxy Dashboard

Ứng dụng **Local Proxy Bridge đa cổng + Trình quản lý trình duyệt chống rò rỉ (Brave / Chrome / Edge) + Reverse Proxy + Web Dashboard Realtime**, viết hoàn toàn bằng **Pure Java 17 (Zero-Dependency)** — không cần cài Maven, Gradle hay bất kỳ thư viện ngoài nào.

---

## Tính năng nổi bật

### 1. One-Click Multi-Port Proxy & Trình duyệt chống rò rỉ độc lập
- **Chạy đồng thời nhiều Proxy, mỗi Port 1 trình duyệt riêng biệt (không chung dữ liệu)**:
  - Mỗi Proxy Profile có **Port Browser riêng** (ví dụ `9088`, `9089`, `9090`...) → mở riêng một `LocalForwardProxyBridge` (`127.0.0.1:<port>`), một cổng CDP riêng (`10000 + port`) và một thư mục dữ liệu trình duyệt riêng (`out/browser-profiles/port-<port>`).
  - Cookie, phiên đăng nhập, `localStorage`, cache, IP, Timezone, Language và GPS tách biệt hoàn toàn giữa các port; có cơ chế chống trùng port khi đang chạy.
  - Mặc định **chỉ đổi IP trên cửa sổ trình duyệt Proxy mở theo port đã nhập** — không can thiệp vào mạng gốc của Windows hay các ứng dụng khác.
- **Điền tài khoản / mật khẩu Proxy ngầm (0 popup hỏi mật khẩu)**:
  - Tự động tiêm `Proxy-Authorization: Basic` cho HTTP/HTTPS `CONNECT` và xác thực RFC 1929 cho **SOCKS5** (hỗ trợ tự nhận diện `AUTO`, phân giải DNS phía proxy SOCKS5).
  - Hỗ trợ dán nhanh chuỗi `host:port:user:pass`, `host:port`, `http://user:pass@host:port`, `socks5://user:pass@host:port`.
- **Khoá chống rò rỉ WebRTC 2 lớp (ẩn 100% IP thật & IP mạng nội bộ LAN)**:
  - **Lớp 1 (Chromium Engine Flags)**: `--force-webrtc-ip-handling-policy=disable_non_proxied_udp`, `--enforce-webrtc-ip-permission-check`, `--disable-quic` (chặn HTTP/3 UDP lọt ngoài proxy).
  - **Lớp 2 (Persistent CDP Session)**: Tự động tiêm script qua `Page.addScriptToEvaluateOnNewDocument` trên mọi tab & iframe ở chế độ **Hard Block** (mặc định — vô hiệu hoá hoàn toàn `RTCPeerConnection`) hoặc tuỳ chọn **Lọc ICE Candidate** (chỉ giữ `typ relay`).
- **Kill-Switch Fail-Closed**:
  - Khi Proxy đang BẬT mà upstream mất kết nối hoặc sai mật khẩu, Local Bridge trả ngay `502 Bad Gateway` — tuyệt đối không tự fallback ra IP gốc của máy.
- **Tự động khớp GeoIP (Timezone, Language + `Accept-Language`, tọa độ GPS)**:
  - Tra cứu GeoIP **đi xuyên qua chính upstream proxy** (`ipwho.is` → `ip-api.com` → `ipapi.co`).
  - Duy trì phiên **CDP WebSocket bền vững** áp dụng native trong V8/Blink:
    - `Emulation.setTimezoneOverride` (đúng IANA Timezone + DST trên mọi tab & Web Worker).
    - `Emulation.setLocaleOverride` + `Emulation.setUserAgentOverride` + `Network.setExtraHTTPHeaders` (`navigator.language`, `navigator.languages`, và HTTP/HTTPS `Accept-Language`).
    - `Emulation.setGeolocationOverride` + `Browser.grantPermissions(["geolocation"])` (tọa độ thành phố kèm độ lệch tự nhiên ~150-400m, không hiện popup xin quyền).
  - Hỗ trợ **Quét lại GeoIP** (cho proxy xoay IP) và **Chỉnh tay GeoIP** ngay trên từng thẻ profile.
- **Tự khôi phục 100% khi bấm Tắt Proxy**:
  - Chuyển Bridge của port đó về chế độ `DIRECT`, đóng sạch phiên CDP (gỡ bỏ toàn bộ override Timezone/Locale/GPS/WebRTC) và tự reload tab — cửa sổ trình duyệt vẫn giữ nguyên tab và quay ngay về mạng & múi giờ gốc của máy.

### 2. Trang kiểm tra rò rỉ tích hợp (`/__proxy/check`)
- Tự động mở khi khởi chạy trình duyệt Proxy (`/__proxy/check?profileId=<id>`) với 6 thẻ chẩn đoán trực tiếp:
  1. IP Thoát thực tế của trình duyệt so với IP Proxy mục tiêu
  2. Test rò rỉ WebRTC live (STUN ICE Candidates WAN & LAN)
  3. Múi giờ `Intl.DateTimeFormat` & `Date.getTimezoneOffset()`
  4. `navigator.language`, `navigator.languages` & HTTP Header `Accept-Language` thực tế
  5. Tọa độ GPS (`navigator.geolocation` & `permissions.query`)
  6. Trạng thái bảo vệ CDP Native & phạm vi mạng
- Tích hợp sẵn liên kết kiểm tra chéo: `CheckIP.com`, `BrowserLeaks WebRTC / Geo / JS`, `IPLeak.net`.

### 3. Reverse Proxy & Traffic Realtime Dashboard (`/__proxy/`)
- Xem log traffic realtime qua **Server-Sent Events (SSE)** (gồm cả tunnel `CONNECT` từ các Local Proxy Bridge và HTTP request từ Reverse Proxy), lọc theo Method / Status / Route, Inspector chi tiết Headers & Body (tự format JSON, tự giải nén preview gzip), **Copy cURL** và **Replay**.
- Quản lý Reverse Proxy Routes động lưu tại `config/routes.json` (khớp prefix dài nhất, `stripPrefix`, tự động CORS + preflight `OPTIONS`, custom headers, tuỳ chọn bỏ qua SSL tự ký `insecureSsl`, chống vòng lặp `508 Loop Detected`).

---

## Kiến trúc hệ thống

```mermaid
flowchart LR
    U["Web Dashboard<br/>http://localhost:8090/__proxy/"] --> API["Admin REST API & SSE<br/>ProxyBridgeController"]
    API --> B1["Local Bridge #1<br/>127.0.0.1:9088"]
    API --> B2["Local Bridge #2<br/>127.0.0.1:9089"]
    API -. "CDP WebSocket :19088<br/>(WebRTC, TZ, Lang, GPS)" .-> W1["Browser Window #1<br/>out/browser-profiles/port-9088"]
    API -. "CDP WebSocket :19089<br/>(WebRTC, TZ, Lang, GPS)" .-> W2["Browser Window #2<br/>out/browser-profiles/port-9089"]
    W1 --> B1
    W2 --> B2
    B1 -->|"Silent Auth (HTTP/SOCKS5)<br/>Kill-Switch Fail-Closed"| P1["Upstream Proxy #1"]
    B2 -->|"Silent Auth (HTTP/SOCKS5)<br/>Kill-Switch Fail-Closed"| P2["Upstream Proxy #2"]
```

---

## Yêu cầu hệ thống

- **JDK 17+** (các script tự động tìm JDK từ `JAVA_HOME`, `PATH` hoặc `C:\Program Files\Java\`).
- **Windows** với một trong các trình duyệt Chromium: **Brave Browser** (ưu tiên), **Google Chrome**, hoặc **Microsoft Edge**.

---

## Hướng dẫn chạy nhanh

### 1. Khởi chạy Server
Double-click **`run.bat`** hoặc chạy bằng PowerShell:
```powershell
.\run.ps1
```

Tuỳ chỉnh tham số khi cần:
```powershell
.\run.ps1 -Port 8090 -Rebuild
# Hoặc chạy trực tiếp file JAR sau khi build:
.\build.ps1
java -Dfile.encoding=UTF-8 -jar dist\proxy-local.jar --port=8090 --host=0.0.0.0 --config=config/routes.json
```

### 2. Mở Web Dashboard & Kết nối nhiều Proxy cùng lúc
1. Mở trình duyệt tại **`http://localhost:8090/__proxy/`**.
2. Dán chuỗi proxy (dạng `host:port:user:pass`, `http://user:pass@host:port`, hoặc `socks5://user:pass@host:port`) vào mục **Kết nối nhanh** hoặc bấm **+ Thêm Proxy Profile**.
3. Nhập **Port Browser riêng** trên từng thẻ Profile (ví dụ Proxy 1 dùng `9088`, Proxy 2 dùng `9089` — hệ thống tự gợi ý port trống tiếp theo).
4. Bấm **`Bật 1-Click`** trên từng thẻ:
   - Cửa sổ Brave / Chrome / Edge sẽ tự bật lên màn hình với đúng port đó và thư mục dữ liệu tách biệt hoàn toàn.
   - Thẻ Profile trên Dashboard mở rộng hiển thị IP thoát, GeoIP, số tunnel và bộ nút điều khiển riêng cho port đó (`Kiểm tra rò rỉ ngay ↗`, `Mở Trình Duyệt Chống Rò Rỉ`, `Quét lại GeoIP`, `Chỉnh tay GeoIP`, `Xóa Cache Profile`, `Tắt Proxy`).
5. Bấm **`Tắt Proxy`** (hoặc **`Tắt tất cả`**) để khôi phục trình duyệt về mạng & múi giờ gốc.

### 3. Chạy kiểm thử tự động
```powershell
.\test.ps1
```

---

## Cấu hình

- **Reverse Proxy Routes**: `config/routes.json` (tự tạo nếu chưa có).
- **Proxy Profiles**: `config/proxy-profiles.json` (đã nằm trong `.gitignore` để không lộ tài khoản proxy cá nhân; xem mẫu tại [`config/proxy-profiles.example.json`](config/proxy-profiles.example.json)).
- **Khôi phục mạng khẩn cấp**: Nếu bật tùy chọn *Windows System Proxy* và máy gặp sự cố mất điện/crash đột ngột, chạy `restore-network.bat` (hoặc `.\restore-network.ps1`) để khôi phục ngay từ bản sao lưu `config/system-proxy-backup.json`.

---

## Admin REST API (`/__proxy/api`)

| Method | Endpoint | Mô tả |
|---|---|---|
| `GET` | `/__proxy/api/status` | Trạng thái server, thống kê, cấu hình routes & multi-session bridge |
| `GET` | `/__proxy/api/bridge/state?profileId=` | Trạng thái toàn bộ phiên proxy đang chạy (hoặc chi tiết 1 `profileId`) |
| `POST` | `/__proxy/api/bridge/activate` | Bật 1-Click theo `profileId` hoặc chuỗi `raw` kèm `bridgePort` riêng |
| `POST` | `/__proxy/api/bridge/deactivate` | Tắt 1 `profileId` (hoặc tắt tất cả nếu bỏ trống) |
| `POST` | `/__proxy/api/bridge/test` | Test kết nối & tra GeoIP qua proxy mà chưa bật phiên |
| `POST` | `/__proxy/api/bridge/refresh-geo` | Quét lại GeoIP cho một phiên đang chạy |
| `PUT` | `/__proxy/api/bridge/geo-override` | Chỉnh tay Timezone / Locale / Accept-Language / GPS cho phiên |
| `POST` | `/__proxy/api/bridge/launch-browser` | Mở / đưa cửa sổ trình duyệt của port lên foreground |
| `POST` | `/__proxy/api/bridge/reset-profile` | Đóng trình duyệt & xóa sạch cache riêng của port (`out/browser-profiles/port-<port>`) |
| `GET`/`POST`/`PUT`/`DELETE` | `/__proxy/api/bridge/profiles` | Quản lý danh sách Proxy Profiles |
| `PUT` | `/__proxy/api/bridge/settings` | Cập nhật cài đặt chống rò rỉ chung |
| `GET`/`POST`/`PUT`/`PATCH`/`DELETE` | `/__proxy/api/routes` | Quản lý Reverse Proxy Routes động |
| `GET`/`DELETE` | `/__proxy/api/logs` | Xem / xóa traffic logs |
| `GET` | `/__proxy/api/events` | Luồng SSE realtime (`connected`, `traffic`, `proxy_state`, `config`, `clear`) |
| `ANY` | `/__proxy/api/echo` | Endpoint echo nội bộ kiểm tra header `Accept-Language` & test offline |

---

## Cấu trúc thư mục

```text
proxy-local/
├── config/
│   ├── routes.json                        # Cấu hình Reverse Proxy Routes
│   └── proxy-profiles.example.json        # File mẫu cấu hình Proxy Profiles
├── extension/                             # Companion Chrome/Edge/Brave Extension (MV3)
├── src/main/java/com/proxylocal/
│   ├── Main.java                          # Entrypoint & CLI flags
│   ├── bridge/                            # Multi-Port LocalForwardProxyBridge, UpstreamTunnel,
│   │                                      # BrowserController (CDP), GeoIpResolver, LocaleMapper,
│   │                                      # SystemProxyManager, ProxyBridgeController, ProxyProfileStore
│   ├── config/                            # ProxyConfig, ProxyRoute, ConfigStore
│   ├── json/JsonCodec.java                # RFC 8259 JSON parser/serializer zero-dependency
│   ├── log/                               # TrafficEntry, TrafficLogHub (SSE)
│   ├── proxy/                             # ReverseProxyHandler, ProxyServer
│   └── web/                               # AdminApiHandler, DashboardHandler
├── src/main/resources/static/             # Web Dashboard (index.html, check.html, styles.css, app.js)
├── test/java/com/proxylocal/              # ProxyEndToEndTest (unit + live integration tests)
├── build.ps1 / run.ps1 / run.bat          # Script build & chạy nhanh
├── test.ps1                               # Script biên dịch & chạy test tự động
├── launch-chrome-test.ps1 / .bat          # Script mở nhanh trình duyệt kèm Extension
└── restore-network.ps1 / .bat             # Script khôi phục Windows System Proxy khẩn cấp
```
