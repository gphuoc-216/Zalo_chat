# ZaloChat Java — AI Coding Agent Entrypoint

File này là điểm vào (entrypoint) bắt buộc cho **Claude Code**, **Antigravity** và mọi AI Coding Agent làm việc trên repository **ZaloChat Java**.

## 1. Tài liệu nguồn sự thật (Source of Truth)
Trước khi viết hoặc sửa bất kỳ dòng code nào, Agent **BẮT BUỘC** đọc các file sau trong thư mục `docs/`:
1. `docs/PROJECT-RULES.md` — Quy tắc cứng: việc ĐƯỢC PHÉP làm và CẤM làm.
2. `docs/quy_trinh.md` — Quy trình triển khai 6 Milestone và checklist kiểm thử.
3. `docs/ARCHITECTURE.md` — Kiến trúc hệ thống, cấu trúc 3 module Maven và mô hình đa luồng.
4. `docs/API-CONTRACTS.md` — Hợp đồng gói tin JSON (Port 5000), Binary Stream (Port 5001), UDP LAN và mã lỗi.
5. `docs/DATA-SCHEMA.md` — DDL MySQL 8.0 (`utf8mb4`), ràng buộc, index và câu SQL mẫu.
6. `docs/PRD.md` — Yêu cầu nghiệp vụ 12 chức năng gắn với bảng điểm môn học.
7. `docs/DECISIONS.md` — Các quyết định kiến trúc đã chốt (ADR) — không tự ý đảo ngược.
8. `docs/CHANGELOG.md` — Nhật ký tiến độ hiện tại để biết Milestone nào đã xong, đang làm dở ở đâu.

## 2. Tóm tắt ngăn xếp công nghệ (Locked Tech Stack)
- **Language & Build:** Java 17 LTS, Maven Multi-Module (`shared`, `server`, `client`).
- **UI Client:** JavaFX 17+ Desktop Application (KHÔNG chuyển sang Web/React/Spring Web).
- **Networking:**
  - Port `5000`: TCP + TLS 1.2/1.3 (`SSLServerSocket`/`SSLSocket`) — NDJSON UTF-8 (max 64 KB/frame).
  - Port `5001`: TCP + TLS 1.2/1.3 — Binary Media Streaming (chunk 64 KB + SHA-256).
  - Port `7000`: UDP Broadcast (`DISCOVER_CHAT`) | Port `6000..6999`: UDP Unicast P2P | `239.1.1.1:8000`: UDP Multicast (`TTL=1`).
- **Database:** MySQL 8.0 (`utf8mb4_unicode_ci`) + JDBC (`mysql-connector-j`) + HikariCP + DAO Pattern (KHÔNG dùng Hibernate/JPA/Spring Data).
- **Mail:** SMTP Port 587 (STARTTLS) / 465 (SMTPS) + `AUTH LOGIN` (Base64) gửi OTP.
- **Security:** `server.p12` (chỉ ở Server), `server.crt` (TrustStore ở Client), `BCrypt` (cost 12), Zero-Trust `senderId`, Server Authoritative UTC Timestamp.

## 3. Lệnh kiểm tra nhanh (Build & Verify)
```bash
# Biên dịch toàn bộ 3 module
mvn clean compile

# Chạy test
mvn test

# Chạy Server
mvn -pl server exec:java

# Chạy Client JavaFX
mvn -pl client javafx:run
```

## 4. Nguyên tắc phản hồi của Agent
- Luôn kiểm tra `docs/CHANGELOG.md` trước khi bắt đầu task mới.
- Làm gọn từng Milestone theo `docs/quy_trinh.md`, không nhảy cóc, không xóa tính năng cũ khi thêm tính năng mới.
- Sau khi hoàn thành mỗi task/Milestone, bắt buộc cập nhật `docs/CHANGELOG.md` và xác nhận `mvn clean compile` không có lỗi.