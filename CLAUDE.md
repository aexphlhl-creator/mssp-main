# Quy tắc cho Claude — MSP_V2

Bản đồ dự án: `docs/ARCHITECTURE.md` và tài liệu provider trong `docs/providers/`. Đọc đúng mục cần, không khám phá lại từ đầu.

## Làm việc với người dùng
- Trả lời tiếng Việt, ngắn gọn. Người dùng đang học codebase và muốn kiểm soát mọi thay đổi.
- Trước khi sửa (trừ sửa 1–2 dòng hiển nhiên): nêu kế hoạch — file nào, vì sao, kiểm bằng gì — rồi chờ đồng ý.
- Sau khi sửa: liệt kê file đã đổi, mỗi file một dòng giải thích; nói rõ phần chưa kiểm.
- Không commit/push, không mở phiên phụ hay subagent khi chưa được yêu cầu.

## Tiết kiệm token
- Code `.java` / `.ts` / `.tsx`: dùng Serena. `get_symbols_overview` → `find_symbol` (`include_body` chỉ cho phần cần) → `find_referencing_symbols` để tìm nơi gọi. Sửa bằng `replace_symbol_body` / `replace_content`. Không Read cả file lớn (`ZabbixMonitoringProvider`, `ZabbixClient`, `DeviceService`, `ProviderConnections.tsx`, `Dashboard.tsx`).
- File không phải code (`.yml`, `.sql`, `.md`): Read có `offset`/`limit`.
- Gom các tool call độc lập vào một lượt.
- Lệnh shell: lọc output (`grep`, `tail`), không in log dài.
- Test: chạy module liên quan trước (`-pl <module> -am`); cả bộ chỉ chạy trước khi commit.
- Ponytail (hook bật sẵn mức `full`): thay đổi nhỏ nhất mà đủ. Trước khi commit chạy `/ponytail-review` trên diff.

## Git và build
- `.gitignore` loại `target/`, `node_modules/`, `frontend/dist/`, `.idea/`: build Maven và chạy Vite ngay trong repo được. Không `git add -f` các thư mục này.
- JDK 21: `C:/Users/THIS-PC/.jdks/ms-21.0.12.1`. Maven: `~/.m2/wrapper/dists/apache-maven-3.9.15/*/bin/mvn -o`. Thiếu surefire 3.1.2 → gọi `org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test`.
- `SubscriptionAuthorizationTest` đã pass; mọi test fail là lỗi thật.
- Không đụng Vite/backend người dùng đang chạy (kiểm cổng 5173/8080 trước khi tự chạy).
- Thử nghiệm dùng DB tạm `msp_portal_e2e` (container `msp_v2-postgres`, cổng 5434), không dùng DB dev `msp_portal`.

## Quy tắc code của dự án
- Mọi API mới phải chặn ở backend: `@PreAuthorize` theo vai trò và/hoặc `@entitlement.has('KEY')`. Frontend chỉ ẩn/hiện.
- `findById` không lọc tenant → tự so `tenantId`. Hàm `...Native` bỏ qua bộ lọc tenant. `TenantContext` phải đặt trước khi mở transaction: `?tenantId=` của platform chỉ xử lý ở `JwtAuthenticationFilter`, không đổi tenant trong service.
- Một host Zabbix chỉ thuộc một tenant tại một thời điểm: kiểm qua `HostOwnership` (theo `hostid` + `base_url` chuẩn hóa), không tự chuyển quyền sở hữu.
- Test về thời gian: H2 đọc `Instant` lệch theo múi giờ JVM, nên surefire của `application` ghim `-Duser.timezone=UTC`; mốc thời gian quan trọng thì kiểm thêm trên PostgreSQL (`*PostgresTest`).
- Không sửa migration đã chạy; thêm file `V<n>` mới (mới nhất: V53).
- Không thêm phụ thuộc giữa các module nghiệp vụ (`docs/ARCHITECTURE.md`); cần thì hỏi trước.
- Credential thử nghiệm lấy từ `lab/zabbix/.lab-credentials-*.json` và `frontend/src/pages/Login.tsx`; không in ra chat.
- Đổi kiến trúc, luồng, hoặc phát hiện/sửa lỗi đã biết → cập nhật `docs/ARCHITECTURE.md` và tài liệu provider liên quan trong `docs/providers/`.
