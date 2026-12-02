# Zabbix lab

Lab Zabbix chạy cục bộ để phát triển và kiểm thử phần tích hợp Zabbix của MSP_V2. Lab gồm Zabbix server, giao diện web, PostgreSQL và 2 container agent2.

## Chạy lab

Bash:

```bash
cd lab/zabbix
ZBX_TAG=7.0 ZBX_WEB_PORT=8081 docker compose -p zbx70 up -d
python -I setup_lab.py --url http://localhost:8081
```

PowerShell: `$env:ZBX_TAG="7.0"; $env:ZBX_WEB_PORT="8081"; docker compose -p zbx70 up -d`

`setup_lab.py` chạy lại nhiều lần được. Script sẽ:

- tạo host group `MSP Lab` với 3 host: `lab-agent-1`, `lab-agent-2` và `lab-offline-host`. Host cuối cố tình không kết nối được, để có trạng thái "unavailable";
- thêm 2 trigger thử (mức Warning và High) trên `lab-agent-1` để có sẵn problem;
- tạo user API chỉ đọc `msp-api` và một API token, rồi ghi vào `lab/zabbix/.lab-credentials-<phiên bản>.json`. File này nằm trong `.gitignore`, không commit;
- dùng token đó gọi API và lưu JSON thật vào `backend/monitoring/src/test/resources/zabbix/<phiên bản>/` để làm fixture cho test.

Giao diện web: http://localhost:8081, đăng nhập `Admin` / `zabbix`. Đây là mật khẩu mặc định của image, chỉ dùng cho lab.

Nếu script bị timeout ở bước `host.create`: database vừa tạo chưa có thống kê bảng, nên PostgreSQL chọn kế hoạch truy vấn rất chậm khi liên kết template. Chạy lệnh dưới đây rồi chạy lại script:

```bash
docker exec zbx70-postgres-1 psql -U zabbix -d zabbix -c ANALYZE
```

Để thử bản 7.4, chạy song song một stack khác:

```bash
ZBX_TAG=7.4 ZBX_WEB_PORT=8082 docker compose -p zbx74 up -d
python -I setup_lab.py --url http://localhost:8082
```

Dọn lab (xóa luôn dữ liệu): `docker compose -p zbx70 down -v`

## Kết nối từ MSP_V2

- Base URL: `http://localhost:8081`
- Form Zabbix hiện tại chỉ có username/password: nhập `msp-api` và `password` lấy từ file `.lab-credentials-7.0.json`.
- Backend đã nhận được API token: secret là chuỗi token trơn, hoặc JSON dạng `{"token": "..."}`. Ô nhập token trên giao diện sẽ làm ở Phase 4.

## Quyết định tạm thời (chờ team chốt)

1. Mô hình MSP: chưa có chỗ lưu phạm vi host group cho connection. Client đã nhận tham số `groupIds`, nhưng chưa nơi nào truyền vào.
2. Phiên bản: bắt buộc chạy được trên 7.0 LTS, tương thích 7.4. Các bản dưới 6.4 dùng `auth` trong body; nhánh này đã có code nhưng chưa thử trên Zabbix thật.
3. Lịch sử metric: lưu snapshot 5 phút một lần, giữ 30 ngày. Phần này làm ở Phase 2.
4. Host mới xuất hiện bên Zabbix: import thủ công. Tùy chọn tự import làm ở Phase 2.
