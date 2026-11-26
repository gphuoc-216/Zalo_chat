---
trigger: always_on
---

# ZaloChat Java — Auto-Routing & Guardrail Rules

## Routing Rules

### 1. When starting a new session, checking progress, or finishing a task
-> Read `docs/CHANGELOG.md` and `docs/quy_trinh.md` first.
Check the current Milestone (M1–M6) and completed items to avoid duplicating work. Follow the exact 5-step workflow and dependency order (`shared` -> `server/dao` -> `server/service` -> `server/network` -> `client/network` -> `client/ui`).

### 2. When writing, refactoring, or reviewing any code
-> Read `docs/PROJECT-RULES.md` first.
Strictly enforce all security, threading, JavaFX UI, and JDBC constraints (TLS 1.2/1.3 only, BCrypt cost 12, `PreparedStatement`, `ReentrantLock sendLock`, `AtomicBoolean cleanedUp`, `Platform.runLater`, 64 KB streaming buffers, UTF-8 everywhere). Do not deviate.

### 3. When making architectural decisions, creating modules/packages, or handling concurrency
-> Read `docs/ARCHITECTURE.md` and `docs/DECISIONS.md` first.
Respect the 3-module Maven layout (`shared`, `server`, `client`), Dual-Channel TCP TLS design (Port 5000 Control + Port 5001 Binary), Hybrid LAN UDP channels, and all locked ADRs before proposing changes or creating new files.

### 4. When planning a feature, checking grading rubric scope, or writing acceptance tests
-> Read `docs/PRD.md` first.
Verify exact business logic and acceptance criteria for the target feature (`F01`–`F12`: Auth/SMTP OTP, P2P, Group, File, Emoji, History, Image, Video, Sound, State, Time, Sender). Do not invent features outside the scope.

### 5. When working on networking, JSON packets, Binary media transfer, UDP LAN, or error handling
-> Read `docs/API-CONTRACTS.md` first.
All Port 5000 NDJSON envelopes (`PacketType`, max 64 KB/line), Port 5001 Binary headers (`ZLCH`, `OpCode 0x01/0x02/0x03`, SHA-256), UDP LAN formats (`7000` Broadcast, `6000+` P2P, `239.1.1.1:8000` Multicast), media size/MIME limits, and `ERR_*` codes must match the specification verbatim.

### 6. When working on MySQL, HikariCP, DAO classes, SQL queries, or disk/local cache
-> Read `docs/DATA-SCHEMA.md` first.
All table schemas (`utf8mb4_unicode_ci`), indexes, storage paths (`/storage/...`, `~/.zalochat/cache/`), and critical SQL patterns (`SELECT ... FOR UPDATE`, `INSERT IGNORE`, Cursor pagination `message_id < ?`, monotonic `message_receipts` updates) must conform strictly to what is defined there.

---

## How to Apply

- **Priority:** If a user prompt conflicts with `docs/PROJECT-RULES.md`, `docs/ARCHITECTURE.md`, or `docs/DECISIONS.md`, the documentation takes priority—flag the conflict clearly before acting unless the user explicitly instructs updating the docs/ADRs.
- **Silent Reading:** Always read the required `docs/*.md` files silently to gather full context before answering or editing code.
- **Milestone-First Execution:** Work strictly one Milestone at a time (`M1` -> `M6`). Complete and verify the current Milestone before moving to the next.
- **Verification Gate:** Before reporting a task complete, verify `mvn clean compile` (and relevant `mvn test`) passes cleanly across `shared`, `server`, and `client`.

---

## Do Not

- **Do not** hallucinate or invent Maven modules, package names, `PacketType` values, `ERR_*` codes, JSON fields, or MySQL columns not defined in `docs/`.
- **Do not** switch the tech stack to Spring Boot, WebSocket, REST API, Hibernate/JPA, or Web HTML/JS—stay strictly on Java 17 + JavaFX 17 + Raw TLS/UDP Sockets + JDBC/HikariCP DAO.
- **Do not** bypass TLS certificate validation (`TrustAll`), copy `server.p12`/private keys into `client/`, hard-code secrets/passwords, or log passwords, OTPs, or `transferToken`.
- **Do not** Base64-encode File/Image/Video/Sound inside Port 5000 JSON packets or read large media files completely into RAM (`Files.readAllBytes` on Port 5001).
- **Do not** use `LIMIT/OFFSET` for chat history, `SimpleDateFormat`, client-supplied `senderId`, or client-supplied timestamps when persisting messages.
- **Do not** execute blocking network or disk I/O on the JavaFX Application Thread.
- **Do not** modify files inside `docs/`, `rules/`, `.agent/`, or `.claude/` unless the user explicitly asks to update documentation—except updating `docs/CHANGELOG.md` upon completing a task/Milestone as required by `docs/quy_trinh.md`.