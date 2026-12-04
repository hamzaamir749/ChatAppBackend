# Chirp — Real-time Chat Backend

Chirp is the backend for a real-time messaging app (Android / iOS clients). It is written in **Kotlin** on **Spring Boot 4**, structured as a **modular monolith**: the code is split into independent Gradle modules (`user`, `chat`, `notification`, `common`) that are assembled and deployed as a single Spring Boot application (`app`).

It provides:

- **Authentication**: registration, email verification, login, JWT access + refresh tokens with rotation, logout, forgot / reset / change password
- **Chats**: 1-to-1 and group chats, adding and removing participants, cursor-paginated message history
- **Real-time messaging** over raw **WebSockets**: new messages, deletions, participant changes, profile-picture updates, heartbeat ping/pong
- **Profile pictures** uploaded straight from the client to **Supabase Storage** using pre-signed URLs
- **Push notifications** through **Firebase Cloud Messaging**, with retry and backoff
- **Transactional emails** (verification, password reset) through **Mailgun SMTP** and **Thymeleaf** HTML templates
- **Rate limiting** per IP and per email, backed by **Redis + Lua scripts**
- **Caching** of recent chat messages in **Redis**
- **Event-driven communication** between modules over **RabbitMQ**

---

## Table of Contents

1. [Tech Stack](#1-tech-stack)
2. [High-Level Architecture](#2-high-level-architecture)
3. [Module Architecture](#3-module-architecture)
4. [How Things Communicate](#4-how-things-communicate)
5. [Flow Diagrams](#5-flow-diagrams)
6. [Security](#6-security)
7. [REST API Reference](#7-rest-api-reference)
8. [WebSocket API](#8-websocket-api)
9. [Error Responses](#9-error-responses)
10. [Database Architecture](#10-database-architecture)
11. [Caching](#11-caching)
12. [Scheduled Jobs](#12-scheduled-jobs)
13. [Configuration (YAML files)](#13-configuration-yaml-files)
14. [Getting Started](#14-getting-started)
15. [Running in IntelliJ IDEA (environment variables)](#15-running-in-intellij-idea-environment-variables)
16. [Build & Deployment](#16-build--deployment)
17. [Project Structure](#17-project-structure)
18. [Known Issues / TODO](#18-known-issues--todo)

---

## 1. Tech Stack

| Concern | Technology | Where it is used |
|---|---|---|
| Language | Kotlin 2.4 (JVM 21) | All modules |
| Framework | Spring Boot 4.1 (Web MVC) | All modules |
| Build | Gradle 9.9 (Kotlin DSL), version catalog (`gradle/libs.versions.toml`), convention plugins in `build-logic/` | Root |
| Database | PostgreSQL (hosted on **Supabase**) | `user`, `chat`, `notification` |
| ORM | Spring Data JPA / Hibernate | `user`, `chat`, `notification` |
| Connection pool | HikariCP | `app` (config) |
| Authentication | Spring Security (stateless) + JWT (`jjwt` 0.12, HS256) | `common` (`JwtService`), `user` (`JwtAuthFilter`), `app` (`SecurityConfig`) |
| Password hashing | BCrypt (`spring-security-crypto`) | `user` |
| Message broker | RabbitMQ (hosted on **CloudAMQP**, TLS) via Spring AMQP | `common` (config, publisher), `chat`, `notification` (listeners) |
| Cache & rate limiting | Redis (Redis Cloud) via Spring Data Redis / Lettuce, Lua scripts | `app` (`RedisConfig`), `user` (rate limiters), `chat` (`@Cacheable`) |
| Real-time | Spring WebSocket (raw `TextWebSocketHandler`, not STOMP) | `chat` |
| File storage | Supabase Storage (REST API via Spring `RestClient`) | `chat` |
| Push notifications | Firebase Admin SDK 9.5 (FCM) | `notification` |
| Email | Spring Mail (Mailgun SMTP) + Thymeleaf templates | `notification` |
| JSON | Jackson 3 (`tools.jackson`) + Kotlin module | All modules |
| Validation | Jakarta Bean Validation | `user`, `chat`, `notification` |
| Scheduling | Spring `@Scheduled` | `user`, `chat`, `notification` |
| Reverse proxy (prod) | Nginx (expected in front of the app; supplies `X-Real-IP`) | `user` (`IpResolver`) |

---

## 2. High-Level Architecture

```mermaid
flowchart LR
    subgraph Clients
        A[Android app]
        I[iOS app]
    end

    subgraph Edge
        N[Nginx reverse proxy<br/>sets X-Real-IP]
    end

    subgraph Chirp["Chirp Spring Boot application (single JVM)"]
        direction TB
        U[user module<br/>auth, tokens, rate limiting]
        C[chat module<br/>chats, messages, WebSocket, profile pictures]
        NO[notification module<br/>email + push, device tokens]
        CO[common module<br/>JWT, events, RabbitMQ config]
    end

    PG[(PostgreSQL<br/>Supabase)]
    R[(Redis<br/>cache + rate limits)]
    MQ{{RabbitMQ<br/>CloudAMQP}}
    SS[(Supabase Storage<br/>profile-pictures bucket)]
    MG[Mailgun SMTP]
    FCM[Firebase Cloud Messaging]

    A & I -- "HTTPS REST /api/**" --> N
    A & I -- "WSS /ws/chat" --> N
    N --> Chirp

    U --> PG
    C --> PG
    NO --> PG
    U --> R
    C --> R

    U -- "publish user.*" --> MQ
    C -- "publish chat.new_message" --> MQ
    MQ -- "user.*" --> C
    MQ -- "user.*" --> NO
    MQ -- "chat.new_message" --> NO

    C -- "signed upload URL / delete" --> SS
    A & I -. "PUT image directly" .-> SS
    NO --> MG
    NO --> FCM
    FCM -.-> A & I
```

**In short:**

- Clients talk to the backend over **REST** (`/api/**`) and one **WebSocket** endpoint (`/ws/chat`).
- The three feature modules **do not call each other directly**. They exchange **domain events over RabbitMQ** and share only the `common` module (JWT, event classes, queue names).
- Inside the `chat` module, database changes are pushed to WebSocket clients through **Spring application events** (`@TransactionalEventListener(AFTER_COMMIT)`), so clients are only told about changes that were actually committed.
- Each module owns its **own Postgres schema** (`user_service`, `chat_service`, `notification_service`). Because the boundaries are already in place, any module could later be moved out into its own microservice.

---

## 3. Module Architecture

### 3.1 Gradle modules

```mermaid
flowchart TB
    app["app<br/>(Spring Boot entry point, SecurityConfig, RedisConfig, application*.yml)"]
    user["user"]
    chat["chat"]
    notification["notification"]
    common["common"]

    app --> user
    app --> chat
    app --> notification
    app --> common
    user --> common
    chat --> common
    notification --> common
```

| Module | Responsibility |
|---|---|
| `app` | Bootable application (`ChirpApplication`, `@EnableScheduling`). Holds the Spring Security filter chain, the Redis cache manager and all `application*.yml` files. `bootJar` also copies the `user` and `notification` resources (Lua scripts, email templates) into the JAR. |
| `user` | Users, registration, email verification, login, refresh/logout, password reset/change, JWT auth filter, IP and email rate limiting. |
| `chat` | Chat participants (a read-model of users), chats, messages, WebSocket handler, profile pictures (Supabase). |
| `notification` | Device-token registry, FCM push notifications with retry, verification and reset emails. |
| `common` | Shared code: `JwtService`, `ChirpEvent` / `UserEvent` / `ChatEvent`, RabbitMQ exchanges/queues/bindings, `EventPublisher`, the `requestUserId` helper, shared exceptions, type aliases (`UserId`, `ChatId`, `ChatMessageId` = `UUID`). |
| `build-logic` | Gradle convention plugins: `chirp.kotlin-common`, `chirp.spring-boot-service`, `chirp.spring-boot-app`. |

### 3.2 Layers inside each module (Clean Architecture-style)

Every feature module uses the same package layout:

```
com.backend.chirp
├── api/            ← Presentation layer: controllers, DTOs, DTO mappers, exception handlers, WebSocket handler
├── service/        ← Application layer: use cases / business logic, transactions
├── domain/         ← Domain layer: pure Kotlin models, domain exceptions, events
└── infra/          ← Infrastructure layer: JPA entities & repositories, RabbitMQ listeners,
                      Redis rate limiters, Supabase / Firebase / mail clients
```

```mermaid
flowchart LR
    Client --> API["api<br/>Controller / WebSocketHandler<br/>DTO ⇄ Domain mappers"]
    API --> SVC["service<br/>business rules, @Transactional"]
    SVC --> DOM["domain<br/>models, exceptions, events"]
    SVC --> INFRA["infra<br/>Entities, Repositories,<br/>external clients"]
    INFRA --> DB[(Postgres / Redis / MQ / HTTP)]
```

Each layer has its own data types, mapped at the boundaries: **Entity ⇄ Domain model** (`infra/.../mappers`) and **Domain model ⇄ DTO** (`api/mappers`).

---

## 4. How Things Communicate

There are four communication channels:

| # | Channel | Between | Technology |
|---|---|---|---|
| 1 | Synchronous request/response | Client ⇄ backend | REST over HTTP(S), JSON |
| 2 | Real-time bidirectional | Client ⇄ `chat` module | WebSocket `/ws/chat`, JSON envelope |
| 3 | Asynchronous, cross-module | `user` → `chat`, `notification`; `chat` → `notification` | RabbitMQ topic exchanges |
| 4 | In-process, intra-module | `chat` services → `ChatWebSocketHandler` | Spring `ApplicationEventPublisher` + `@TransactionalEventListener(AFTER_COMMIT)` |

### 4.1 RabbitMQ topology

All of it is declared in `common/.../RabbitMqConfig.kt`. Exchanges and queues are **durable**. Messages are serialised as JSON with type information (`JacksonJsonMessageConverter` + `ChirpEventTypeMapper`). The type mapper **refuses to deserialise any class that does not implement `ChirpEvent`**, which protects against deserialisation attacks.

```mermaid
flowchart LR
    subgraph Publishers
        US[user module<br/>AuthService / EmailVerificationService / PasswordResetService]
        CS[chat module<br/>ChatMessageService]
    end

    UX{{"user.events<br/>(topic exchange)"}}
    CX{{"chat.events<br/>(topic exchange)"}}

    Q1[["notification.user_events"]]
    Q2[["chat.user_events"]]
    Q3[["notification.chat_events"]]

    L1[NotificationUserEventListener<br/>→ EmailService]
    L2[ChatUserEventListener<br/>→ ChatParticipantService]
    L3[NotificationChatEventListener<br/>→ PushNotificationService]

    US --> UX
    CS --> CX
    UX -- "user.*" --> Q1 --> L1
    UX -- "user.*" --> Q2 --> L2
    CX -- "chat.new_message" --> Q3 --> L3
```

| Exchange | Routing key | Event class | Published when | Consumed by → effect |
|---|---|---|---|---|
| `user.events` | `user.created` | `UserEvent.Created` | User registers | `notification` → sends verification email |
| `user.events` | `user.verified` | `UserEvent.Verified` | Email verified | `chat` → creates a `ChatParticipant` row (user becomes chattable) |
| `user.events` | `user.request_resend_verification` | `UserEvent.RequestResendVerification` | Resend-verification requested | `notification` → sends verification email again |
| `user.events` | `user.request_reset_password` | `UserEvent.RequestResetPassword` | Forgot password requested | `notification` → sends password-reset email |
| `chat.events` | `chat.new_message` | `ChatEvent.NewMessage` | Message persisted | `notification` → FCM push to every participant except the sender |

**Listener settings** (`application.yml` → `spring.rabbitmq.listener.simple`): auto-ack, concurrency 1–3, prefetch 10, failed messages requeued, retry enabled (3 attempts, 1 s → 10 s, multiplier 2). Listener containers are **channel-transacted** and bound to the JPA transaction manager.

Example message body on `user.events` / `user.created`:

```json
{
  "userId": "8f1c2a3e-5b6d-4e7f-9a0b-1c2d3e4f5a6b",
  "email": "test2@test.com",
  "username": "test2",
  "verificationToken": "dGhpcy1pcy1hLXNlY3VyZS10b2tlbg",
  "eventKey": "user.created",
  "eventId": "e7b1d3a0-...",
  "exchange": "user.events",
  "occurredAt": "2026-12-04T17:53:00Z"
}
```

### 4.2 In-process Spring events (chat module)

| Event | Fired by | Listener (in `ChatWebSocketHandler`) | WebSocket message sent |
|---|---|---|---|
| `ChatParticipantsJoinedEvent` | `ChatService.addParticipantsToChat` | `onJoinChat` (updates in-memory subscriptions) | `CHAT_PARTICIPANTS_CHANGED` |
| `ChatParticipantLeftEvent` | `ChatService.removeParticipantFromChat` | `onLeftChat` | `CHAT_PARTICIPANTS_CHANGED` |
| `MessageDeleteEvent` | `ChatMessageService.deleteMessage` | `onDeleteMessage` | `MESSAGE_DELETED` |
| `ProfilePictureUpdatedEvent` | `ProfilePictureService.confirm…/delete…` | `onProfilePictureUpdated` | `PROFILE_PICTURE_UPDATED` (to everyone sharing a chat with the user) |

All of these run **after the DB transaction commits**, so clients never see a change that was rolled back.

---

## 5. Flow Diagrams

### 5.1 Registration → email verification → becoming a chat participant

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant Auth as AuthController (user)
    participant AS as AuthService
    participant EVS as EmailVerificationService
    participant DB as Postgres (user_service)
    participant MQ as RabbitMQ
    participant NL as NotificationUserEventListener
    participant Mail as Mailgun
    participant CL as ChatUserEventListener (chat)
    participant CDB as Postgres (chat_service)

    Client->>Auth: POST /api/auth/register {email, username, password}
    Auth->>Auth: IP rate limit (10/hour) + bean validation
    Auth->>AS: register()
    AS->>DB: check user exists, insert user (BCrypt hash)
    AS->>EVS: createVerificationToken(email)
    EVS->>DB: invalidate old tokens, insert token (expires in 24h)
    AS->>MQ: publish user.created
    Auth-->>Client: 200 UserDto (hasVerifiedEmail=false)
    MQ->>NL: user.created
    NL->>Mail: HTML email with link {chirp.email.url}/api/auth/verify?token=…

    Client->>Auth: GET /api/auth/verify?token=…
    Auth->>EVS: verifyEmail(token)
    EVS->>DB: mark token used, user.hasVerifiedEmail = true
    EVS->>MQ: publish user.verified
    Auth-->>Client: 200
    MQ->>CL: user.verified
    CL->>CDB: insert chat_participants row
```

### 5.2 Login, authenticated requests and token refresh (rotation)

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant F as JwtAuthFilter
    participant Auth as AuthController
    participant AS as AuthService
    participant J as JwtService
    participant DB as Postgres (refresh_tokens)

    Client->>Auth: POST /api/auth/login {email, password}
    Auth->>AS: login()
    AS->>AS: BCrypt match, require verified email
    AS->>J: generate access (type=access) + refresh (type=refresh, 30 days)
    AS->>DB: store SHA-256 hash of refresh token
    Auth-->>Client: 200 {user, accessToken, refreshToken}

    Client->>F: GET /api/chat  (Authorization: Bearer <access>)
    F->>J: validateAccessToken + getUserIdFromToken
    F->>F: SecurityContext principal = userId (UUID)
    F-->>Client: 200 (or 401 if missing or invalid)

    Client->>Auth: POST /api/auth/refresh {refreshToken}
    AS->>J: validateRefreshToken
    AS->>DB: find hash → delete it (one-time use)
    AS->>J: issue new access + refresh pair
    AS->>DB: store new hash
    Auth-->>Client: 200 {user, accessToken, refreshToken}
```

### 5.3 Sending a message over WebSocket

```mermaid
sequenceDiagram
    autonumber
    actor Sender
    participant WS as ChatWebSocketHandler
    participant CMS as ChatMessageService
    participant DB as Postgres (chat_service)
    participant Redis as Redis cache
    participant MQ as RabbitMQ
    participant PN as PushNotificationService
    participant FCM as Firebase
    actor Others as Other participants

    Sender->>WS: connect /ws/chat (Authorization: Bearer <access>)
    WS->>WS: resolve userId, register session,<br/>subscribe session to all the user's chats
    Sender->>WS: {"type":"NEW_MESSAGE","payload":"{chatId, content, messageId?}"}
    WS->>WS: check sender is a member of chatId (in-memory)
    WS->>CMS: sendMessage()
    CMS->>DB: insert chat_messages
    CMS->>Redis: evict "messages::chatId"
    CMS->>MQ: publish chat.new_message
    WS-->>Sender: NEW_MESSAGE (ChatMessageDto)
    WS-->>Others: NEW_MESSAGE (ChatMessageDto)
    MQ->>PN: chat.new_message
    PN->>FCM: sendEach (all recipients' devices except the sender's)
    FCM-->>PN: per-device results
    PN->>PN: permanent failure → delete token<br/>temporary failure → schedule retry
```

### 5.4 Profile picture upload (direct-to-storage)

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant PC as ChatParticipantController
    participant PS as ProfilePictureService
    participant SS as Supabase Storage
    participant DB as Postgres
    participant WS as ChatWebSocketHandler

    Client->>PC: POST /api/participants/profile-picture-upload?mimeType=image/jpeg
    PC->>PS: generateUploadCredentials
    PS->>SS: POST /storage/v1/object/upload/sign/profile-pictures/user_<id>_<uuid>.jpeg (service key)
    SS-->>PS: signed URL (valid 300s)
    PC-->>Client: {uploadUrl, publicUrl, headers, expiresAt}
    Client->>SS: PUT image bytes to uploadUrl (with headers)
    Client->>PC: POST /api/participants/confirm-profile-picture {publicUrl}
    PC->>PS: confirmProfilePictureUpload
    PS->>PS: publicUrl must start with supabase.url
    PS->>DB: update profile_picture_url
    PS->>SS: delete old picture (best effort)
    PS-->>WS: ProfilePictureUpdatedEvent (after commit)
    WS-->>Client: PROFILE_PICTURE_UPDATED to everyone sharing a chat
```

### 5.5 Forgot / reset password

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant Auth as AuthController
    participant PRS as PasswordResetService
    participant DB as Postgres
    participant MQ as RabbitMQ
    participant Mail as EmailService → Mailgun

    Client->>Auth: POST /api/auth/forgot-password {email}
    Auth->>PRS: requestPasswordReset (silently returns if the email is unknown)
    PRS->>DB: invalidate old reset tokens, insert new one (30 min)
    PRS->>MQ: publish user.request_reset_password
    Auth-->>Client: 200
    MQ->>Mail: send email with {chirp.email.url}/api/auth/reset-password?token=…
    Client->>Auth: POST /api/auth/reset-password {token, newPassword}
    Auth->>PRS: resetPassword
    PRS->>DB: update hash, mark token used,<br/>delete ALL refresh tokens (logs out every device)
    Auth-->>Client: 200
```

### 5.6 Push notification retry strategy

```mermaid
flowchart TD
    S[sendWithRetry attempt n] --> F[FCM sendEach]
    F --> R{per-device result}
    R -- success --> OK[log]
    R -- "UNREGISTERED / SENDER_ID_MISMATCH /<br/>INVALID_ARGUMENT / THIRD_PARTY_AUTH_ERROR" --> DEL[delete device token]
    R -- "INTERNAL / QUOTA_EXCEEDED /<br/>UNAVAILABLE / unknown" --> T{"attempt < 5?"}
    T -- yes --> Q["put in in-memory retry queue<br/>delays: 30s, 60s, 120s, 300s, 600s"]
    T -- no --> DROP[give up]
    Q --> P["@Scheduled every 15s: processRetries()"]
    P --> AGE{older than 30 min?}
    AGE -- yes --> DROP
    AGE -- no --> S
```

---

## 6. Security

### 6.1 JWT

| Property | Value |
|---|---|
| Algorithm | HS256 (HMAC-SHA256) |
| Secret | `jwt.secret` = env `JWT_SECRET_BASE64` (Base64, decoded to at least 32 bytes) |
| Subject (`sub`) | User ID (UUID) |
| Custom claim | `type`: `access` or `refresh` (an access token cannot be used to refresh, and the reverse) |
| Access token lifetime | `jwt.expiration-minutes`: **1000 min in `dev`**, **15 min in `prod`** |
| Refresh token lifetime | 30 days (hard-coded) |
| Refresh token storage | Only the **SHA-256 hash** is stored (`user_service.refresh_tokens`) |
| Rotation | Each refresh deletes the old token and issues a new pair |
| Revocation | Logout deletes one token; password reset or change deletes all of the user's tokens |

### 6.2 Spring Security chain (`app/.../SecurityConfig.kt`)

- CSRF disabled, **stateless** sessions.
- `/api/auth/**` is public, **except** `/api/auth/change-password`, which requires auth.
- Everything else, including `/ws/chat`, requires a valid access token; otherwise the response is **401** (`HttpStatusEntryPoint`).
- `JwtAuthFilter` runs before `UsernamePasswordAuthenticationFilter` and puts the `UserId` into the `SecurityContext`. Controllers read it with the `requestUserId` helper (`common/api/util`).

### 6.3 Rate limiting (Redis + Lua, atomic)

| Limiter | Applied to | Rule | Redis keys | On limit |
|---|---|---|---|---|
| **IP** (`@IpRateLimit` + `IpRateLimitInterceptor`) | register, login, refresh, resend-verification, forgot-password | 10 requests / hour / IP (annotation default: 60/min) | `rate-limit:ip:<ip>` | `429` (empty body) |
| **Email backoff** (`EmailRateLimiter`) | resend-verification | 1st wait 60 s, 2nd 5 min, then 1 h; counter resets after 24 h | `rate-limit:email:<email>`, `email_attempt_count:<email>` | `429 RATE_LIMIT_EXCEEDED` |

The IP limiter is only active when `chirp.rate-limit.ip.apply-limit=true` (the **prod** profile).

### 6.4 Client IP resolution behind Nginx (`IpResolver`)

- `nginx.trusted-ips`: CIDRs of proxies that are allowed to set `X-Real-IP`.
- If a request comes from a trusted proxy, the client IP is taken from `X-Real-IP` (validated and normalised).
- If `nginx.require-proxy=true` (**prod**) and the request does **not** come from a trusted proxy, it is rejected (`SecurityException`). In **dev** the socket address is used.

### 6.5 Other measures

- Passwords: BCrypt. Rule: at least 8 characters, including at least one digit or special character (`@Password`).
- Verification and reset tokens: 32 random bytes from `SecureRandom`, Base64URL-encoded, single-use, with expiry.
- `forgot-password` gives the same response whether or not the email exists, so it cannot be used to discover accounts.
- WebSocket: the server takes the sender ID from the authenticated session, never from the payload, and checks chat membership before saving.
- RabbitMQ deserialisation is restricted to `ChirpEvent` subtypes. Redis cache deserialisation is restricted to `java.util.*`, `kotlin.collections.*`, `com.backend.chirp.*`.
- Profile picture confirm only accepts URLs that start with your `supabase.url`. Accepted MIME types: `image/jpeg`, `image/jpg`, `image/png`, `image/webp`.

---

## 7. REST API Reference

Base URL (dev): `http://localhost:8080`
Authenticated endpoints need: `Authorization: Bearer <accessToken>`
All bodies are JSON (`Content-Type: application/json`). Endpoints that return nothing respond with **200 and an empty body**.
Timestamps are ISO-8601 UTC strings (for example `2026-12-04T17:53:00Z`). IDs are UUIDs.

### Endpoint overview

| Method | Path | Auth | Rate limit | Description |
|---|---|---|---|---|
| POST | `/api/auth/register` | – | 10/h/IP | Create account |
| GET | `/api/auth/verify?token=` | – | – | Verify email |
| POST | `/api/auth/resend-verification` | – | 10/h/IP + email backoff | Resend verification email |
| POST | `/api/auth/login` | – | 10/h/IP | Login |
| POST | `/api/auth/refresh` | – | 10/h/IP | Rotate tokens |
| POST | `/api/auth/logout` | – | – | Revoke a refresh token |
| POST | `/api/auth/forgot-password` | – | 10/h/IP | Send reset email |
| POST | `/api/auth/reset-password` | – | – | Set new password with reset token |
| POST | `/api/auth/change-password` | ✅ | – | Change password while logged in |
| GET | `/api/chat` | ✅ | – | List my chats |
| POST | `/api/chat` | ✅ | – | Create chat |
| GET | `/api/chat/{chatId}` | ✅ | – | Get one chat |
| GET | `/api/chat/{chatId}/messages?before=&pageSize=` | ✅ | – | Paginated messages |
| POST | `/api/chat/{chatId}/add` | ✅ | – | Add participants |
| DELETE | `/api/chat/{chatId}/leave` | ✅ | – | Leave chat |
| DELETE | `/api/messages/{messageId}` | ✅ | – | Delete own message |
| GET | `/api/participants?query=` | ✅ | – | Get myself, or find a user by username/email |
| POST | `/api/participants/profile-picture-upload?mimeType=` | ✅ | – | Get signed upload URL |
| POST | `/api/participants/confirm-profile-picture` | ✅ | – | Save uploaded picture |
| DELETE | `/api/participants/profile-picture` | ✅ | – | Remove picture |
| POST | `/api/notification/register` | ✅ | – | Register FCM device token |
| DELETE | `/api/notification/{token}` | ✅ | – | Unregister device token |
| WS | `/ws/chat` | ✅ (header) | – | Real-time channel |

### How to send the token

1. Call `POST /api/auth/login` (or `/api/auth/refresh`). The response contains `accessToken` and `refreshToken`.
2. Send the **access token** in the `Authorization` header on every protected request, with the `Bearer ` prefix (one space):

```http
GET /api/chat HTTP/1.1
Host: localhost:8080
Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiI4ZjFj...
```

```bash
curl http://localhost:8080/api/chat \
  -H "Authorization: Bearer $ACCESS_TOKEN"
```

Android (OkHttp interceptor, applies to all Retrofit calls):
```kotlin
class AuthInterceptor(private val tokenStore: TokenStore) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request().newBuilder()
            .header("Authorization", "Bearer ${tokenStore.accessToken}")
            .build()
        return chain.proceed(request)
    }
}
```

What the server does with it (`JwtAuthFilter`):
- Reads the `Authorization` header. If it starts with `Bearer `, the prefix is removed and the JWT signature, expiry and `type = access` claim are checked.
- If the token is valid, the user ID from `sub` is stored as the authenticated principal; controllers read it with `requestUserId`.
- If the header is missing, the token is invalid or expired, or a **refresh** token is sent here, the request stays unauthenticated and protected endpoints return **401**.
- When you get a 401, call `POST /api/auth/refresh` with the refresh token **in the JSON body** (not in the header), store the new pair and retry the request.
- The same `Authorization: Bearer <accessToken>` header is used for the WebSocket handshake on `/ws/chat` (see [§8](#8-websocket-api)).

---

### Testing with Postman

The Postman workspace **ChirpBackend** has two collections, **Auth** and **Chat**. All requests point at `http://localhost:8080` (run the app with the `dev` profile).

| Collection | Postman request | Method & path | Body / params | Auth header |
|---|---|---|---|---|
| Auth | Register | `POST /api/auth/register` | `{ "email", "password", "username" }` | – |
| Auth | Verify | `GET /api/auth/verify?token=` | `token` query param from the email | – |
| Auth | Resend Verification | `POST /api/auth/resend-verification` | `{ "email" }` | – |
| Auth | Login | `POST /api/auth/login` | `{ "email", "password" }` | – |
| Auth | Refresh | `POST /api/auth/refresh` | `{ "refreshToken" }` | – |
| Auth | Logout | `POST /api/auth/logout` | `{ "refreshToken" }` | – |
| Auth | Forgot Password | `POST /api/auth/forgot-password` | `{ "email" }` | – |
| Auth | Reset Password / Reset Password Email Link | `POST /api/auth/reset-password` | `{ "token", "newPassword" }` | – |
| Chat | Create Chat | `POST /api/chat` | `{ "otherUserIds": [UUID] }` | Bearer |
| Chat | Get Chat by User | `GET /api/chat` | – | Bearer |
| Chat | Get Chat by Chat id | `GET /api/chat/{chatId}` | – | Bearer |
| Chat | Add Chat Participant | `POST /api/chat/{chatId}/add` | `{ "userIds": [UUID] }` | Bearer |
| Chat | Leave Chat | `DELETE /api/chat/{chatId}/leave` | – | Bearer |
| Chat | Create upload profile picture url | `POST /api/participants/profile-picture-upload?mimeType=image/jpeg` | – | Bearer |
| Chat | Upload Picture | `PUT <uploadUrl>` (Supabase) | binary image file | – (signed URL) |
| Chat | Confirm uploaded profile picture url | `POST /api/participants/confirm-profile-picture` | `{ "publicUrl" }` | Bearer |
| Chat | Delete uploaded profile picture url | `DELETE /api/participants/profile-picture` | – | Bearer |

Not in the collections yet: `POST /api/auth/change-password`, `GET /api/chat/{chatId}/messages`, `DELETE /api/messages/{messageId}`, `GET /api/participants`, `POST /api/notification/register`, `DELETE /api/notification/{token}`, and the WebSocket `/ws/chat` (Postman supports it under **New → WebSocket**).

**Typical test run:**
1. **Register** → **Verify** (open the link from the email, or copy its `token` into Verify).
2. **Login** → copy `accessToken` and `refreshToken`.
3. On the Chat requests, set **Authorization → Bearer Token** to the `accessToken` (Postman adds the `Bearer ` prefix itself). If you write the header by hand instead, the value must be `Bearer <accessToken>`.
4. **Create Chat** with another verified user's ID → use the returned `id` as `{chatId}` in Get / Add / Leave.
5. Profile picture: **Create upload profile picture url** → **Upload Picture** (PUT the file to `uploadUrl`) → **Confirm uploaded profile picture url** with `publicUrl`.
6. When the access token expires (401), call **Refresh** and update the token.

---

### 7.1 Auth (`/api/auth`)

#### `POST /api/auth/register`

Request:
```json
{
  "email": "test2@test.com",
  "username": "test2",
  "password": "Test@123"
}
```
Validation: valid email, username 3–20 characters, password at least 8 characters with at least one digit or special character.

Response `200`:
```json
{
  "id": "8f1c2a3e-5b6d-4e7f-9a0b-1c2d3e4f5a6b",
  "email": "test2@test.com",
  "username": "test2",
  "hasVerifiedEmail": false
}
```
Errors: `400 VALIDATION_ERROR`, `409 USER_EXISTS`, `429`.

#### `GET /api/auth/verify?token={token}`

This is the link sent in the verification email. Response `200` (empty).
Errors: `401` with message "Email verification token is invalid." / "...already used." / "...already expired." (see [§18](#18-known-issues--todo) about the error code).

#### `POST /api/auth/resend-verification`
```json
{ "email": "test4@test.com" }
```
Response `200` (empty). Errors: `404 USER_NOT_FOUND`, `429 RATE_LIMIT_EXCEEDED`:
```json
{ "code": "RATE_LIMIT_EXCEEDED", "message": "Rate limit exceeded. Please try again in 287 seconds." }
```

#### `POST /api/auth/login`
```json
{ "email": "test2@test.com", "password": "Test@123" }
```
Response `200`:
```json
{
  "user": {
    "id": "8f1c2a3e-5b6d-4e7f-9a0b-1c2d3e4f5a6b",
    "email": "test2@test.com",
    "username": "test2",
    "hasVerifiedEmail": true
  },
  "accessToken": "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiI4ZjFj...",
  "refreshToken": "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiI4ZjFj..."
}
```
Errors: `401 INVALID_CREDENTIALS`, `401` email not verified, `429`.

#### `POST /api/auth/refresh`
```json
{ "refreshToken": "eyJhbGciOiJIUzI1NiJ9..." }
```
Response `200`: same shape as login, with a **new** access and refresh token. The old refresh token is now invalid.
Errors: `401` "Invalid refresh token", `404 USER_NOT_FOUND`.

#### `POST /api/auth/logout`
```json
{ "refreshToken": "eyJhbGciOiJIUzI1NiJ9..." }
```
Response `200` (empty). Deletes this refresh token only.

#### `POST /api/auth/forgot-password`
```json
{ "email": "test4@test.com" }
```
Response `200` (empty), always, even if the email is unknown.

#### `POST /api/auth/reset-password`
```json
{ "token": "<token from the reset email link>", "newPassword": "Test@1234" }
```
Response `200` (empty). All sessions are logged out.
Errors: `401` invalid/used/expired token, `409 SAME_PASSWORD`, `400 VALIDATION_ERROR`.

#### `POST /api/auth/change-password` 🔒
```json
{ "oldPassword": "Test@123", "newPassword": "Test@1234" }
```
Response `200` (empty). All refresh tokens are revoked.
Errors: `401 INVALID_CREDENTIALS`, `409 SAME_PASSWORD`, `400 VALIDATION_ERROR`.

---

### 7.2 Chats (`/api/chat`) 🔒

**`ChatDto`** (returned by every chat endpoint):
```json
{
  "id": "f626cec8-4528-4116-9222-27e399de2630",
  "participants": [
    { "userId": "8f1c2a3e-...", "username": "test2", "email": "test2@test.com", "profilePictureUrl": null },
    { "userId": "b7e4d1c0-...", "username": "sara", "email": "sara@example.com",
      "profilePictureUrl": "https://<project>.supabase.co/storage/v1/object/public/profile-pictures/user_b7e4..._a1b2.png" }
  ],
  "lastActivityAt": "2026-12-04T17:53:00Z",
  "lastMessage": {
    "id": "c1d2e3f4-...",
    "chatId": "3d6c9b52-...",
    "content": "Hey!",
    "createdAt": "2026-12-04T17:53:00Z",
    "senderId": "8f1c2a3e-..."
  },
  "creator": { "userId": "8f1c2a3e-...", "username": "test2", "email": "test2@test.com", "profilePictureUrl": null }
}
```
`lastActivityAt` = time of the last message, or the chat's creation time if it has no messages. `lastMessage` can be `null`.

#### `GET /api/chat`
Returns `ChatDto[]` for every chat the caller belongs to, sorted by `lastActivityAt` (newest first).

#### `POST /api/chat`
```json
{ "otherUserIds": ["b7e4d1c0-...", "a9f8e7d6-..."] }
```
Response `200`: `ChatDto`. The caller becomes the creator and a participant. Only IDs of **verified** users (existing chat participants) are added.
Errors: `400 VALIDATION_ERROR` (empty list), invalid chat size (fewer than 2 unique participants).

#### `GET /api/chat/{chatId}`
Response `200`: `ChatDto`. `404` if the chat does not exist **or the caller is not a participant**.

#### `GET /api/chat/{chatId}/messages?before={ISO-instant}&pageSize={n}`

Cursor-based pagination. `before` is optional (defaults to now). `pageSize` defaults to 20.
Returns the `pageSize` most recent messages created **before** `before`, in **ascending** order (oldest → newest):
```json
[
  { "id": "a1...", "chatId": "3d6c...", "content": "Hi", "createdAt": "2026-12-04T17:50:00Z", "senderId": "b7e4..." },
  { "id": "c1...", "chatId": "3d6c...", "content": "Hey!", "createdAt": "2026-12-04T17:53:00Z", "senderId": "8f1c..." }
]
```
To load older messages, call again with `before` = the `createdAt` of the first (oldest) item. The first page (`before` absent, `pageSize` ≤ 50) is served from the Redis cache.

#### `POST /api/chat/{chatId}/add`
```json
{ "userIds": ["e4740758-2dec-4689-a39f-c67988df4d0c"] }
```
Response `200`: updated `ChatDto`. Connected clients receive `CHAT_PARTICIPANTS_CHANGED`.
Errors: `403 FORBIDDEN` (caller not in chat), chat or participant not found.

#### `DELETE /api/chat/{chatId}/leave`
Response `200` (empty). If the last participant leaves, the chat is deleted. Others receive `CHAT_PARTICIPANTS_CHANGED`.

---

### 7.3 Messages (`/api/messages`) 🔒

#### `DELETE /api/messages/{messageId}`
Only the sender may delete. Response `200` (empty). Chat members receive `MESSAGE_DELETED`; the message cache for that chat is cleared.
Errors: `403 FORBIDDEN`, message not found.

> Messages are **sent** over the WebSocket, not REST. See [§8](#8-websocket-api).

---

### 7.4 Participants & profile pictures (`/api/participants`) 🔒

#### `GET /api/participants` / `GET /api/participants?query=sara`
- Without `query`: returns **your own** participant profile.
- With `query`: exact, case-insensitive match on **username or email** (used for "start a chat with…").

Response `200`:
```json
{ "userId": "b7e4d1c0-...", "username": "sara", "email": "sara@example.com", "profilePictureUrl": null }
```
`404` if not found.

#### `POST /api/participants/profile-picture-upload?mimeType=image/jpeg`
Response `200`:
```json
{
  "uploadUrl": "https://<project>.supabase.co/storage/v1/object/upload/sign/profile-pictures/user_e4740758-2dec-4689-a39f-c67988df4d0c_36d0c421-9cad-491a-82d4-4b85375e6aa4.jpeg?token=eyJ...",
  "publicUrl": "https://<project>.supabase.co/storage/v1/object/public/profile-pictures/user_e4740758-2dec-4689-a39f-c67988df4d0c_36d0c421-9cad-491a-82d4-4b85375e6aa4.jpeg",
  "headers": { "Content-Type": "image/jpeg" },
  "expiresAt": "2026-12-04T17:58:00Z"
}
```
The client then uploads the file **directly to Supabase** with `PUT uploadUrl`, sending the returned `headers`, before `expiresAt` (5 minutes). This is the **Upload Picture** request in the Postman collection:

```bash
curl -X PUT "<uploadUrl from the response>" \
  -H "Content-Type: image/jpeg" \
  --data-binary @IMG_0600.jpeg
```

In Postman: method `PUT`, URL = `uploadUrl`, Body → **binary** → select the image file. No `Authorization` header is needed, because the signed URL's `token` query parameter authorises the upload.
Errors: `400` invalid MIME type.

#### `POST /api/participants/confirm-profile-picture`
```json
{ "publicUrl": "https://<project>.supabase.co/storage/v1/object/public/profile-pictures/user_e4740758-2dec-4689-a39f-c67988df4d0c_36d0c421-9cad-491a-82d4-4b85375e6aa4.jpeg" }
```
Response `200` (empty). The old picture is deleted from storage. Other users receive `PROFILE_PICTURE_UPDATED`.

#### `DELETE /api/participants/profile-picture`
Response `200` (empty). Removes the picture (DB + storage) and broadcasts `PROFILE_PICTURE_UPDATED` with `newUrl: null`.

---

### 7.5 Notifications (`/api/notification`) 🔒

#### `POST /api/notification/register`
```json
{ "token": "fcm-device-registration-token", "platform": "ANDROID" }
```
`platform`: `ANDROID` or `IOS`. New tokens are first validated with Firebase (dry-run send). If the token already exists, it is reassigned to the current user.

Response `200`:
```json
{ "userId": "8f1c2a3e-...", "token": "fcm-device-registration-token", "createdAt": "2026-12-04T17:53:00Z" }
```
Errors: `400 INVALID_DEVICE_TOKEN`.

#### `DELETE /api/notification/{token}`
Response `200` (empty). Call this on logout.

**Push payload received by the device:**
- notification title: `New message from <senderUsername>`, body: message text
- data: `{ "chatId": "<uuid>", "type": "new_message" }`
- Android: high priority, collapse key = chatId, restricted package `com.android.chirp`
- iOS: default sound, thread-id = chatId

---

## 8. WebSocket API

**Endpoint:** `ws://localhost:8080/ws/chat` (prod: `wss://<your-domain>/ws/chat`)

**Handshake:** send the JWT access token in the **`Authorization: Bearer <accessToken>`** header. On Android, OkHttp lets you set it:
```kotlin
val request = Request.Builder()
    .url("wss://api.example.com/ws/chat")
    .header("Authorization", "Bearer $accessToken")
    .build()
okHttpClient.newWebSocket(request, listener)
```
Allowed origin: `chirp.web-socket.allowed-origin`.

After connecting, the session is automatically subscribed to **all chats the user belongs to**. Chats joined later are added through `CHAT_PARTICIPANTS_CHANGED` handling on the server side.

### 8.1 Message envelope

Every frame is a JSON text message. **`payload` is itself a JSON string** (double-encoded):

```json
{ "type": "<TYPE>", "payload": "<JSON-encoded string>" }
```

### 8.2 Client → Server

| type | payload |
|---|---|
| `NEW_MESSAGE` | `{ "chatId": UUID, "content": String, "messageId": UUID? }` |

`messageId` is optional. The client can generate it for optimistic UI or offline-first syncing (the server uses it as the primary key).

```json
{
  "type": "NEW_MESSAGE",
  "payload": "{\"chatId\":\"3d6c9b52-1a2b-4c3d-8e9f-0a1b2c3d4e5f\",\"content\":\"Hello!\",\"messageId\":\"0f9e8d7c-6b5a-4f3e-2d1c-0b9a8f7e6d5c\"}"
}
```

### 8.3 Server → Client

| type | payload | When |
|---|---|---|
| `NEW_MESSAGE` | `ChatMessageDto` | A message was saved in one of your chats (the sender gets it too) |
| `MESSAGE_DELETED` | `{ "chatId": UUID, "messageId": UUID }` | A message was deleted |
| `CHAT_PARTICIPANTS_CHANGED` | `{ "chatId": UUID }` | Someone joined or left; refetch `GET /api/chat/{chatId}` |
| `PROFILE_PICTURE_UPDATED` | `{ "userId": UUID, "newUrl": String? }` | A user you share a chat with changed or removed their picture |
| `ERROR` | `{ "code": String, "message": String }` | E.g. `INVALID_JSON`: "Incoming JSON or UUID is invalid" |

Example:
```json
{
  "type": "NEW_MESSAGE",
  "payload": "{\"id\":\"0f9e8d7c-...\",\"chatId\":\"3d6c9b52-...\",\"content\":\"Hello!\",\"createdAt\":\"2026-12-04T17:53:00Z\",\"senderId\":\"8f1c2a3e-...\"}"
}
```

### 8.4 Heartbeat

- The server sends a WebSocket **Ping** frame every **30 s**.
- If no **Pong** arrives within **60 s**, the server closes the session (`GOING_AWAY`, "Ping timeout"). OkHttp and most clients answer pings automatically.
- Multiple simultaneous connections (devices) per user are intended to be supported.

---

## 9. Error Responses

Errors handled by `@RestControllerAdvice` classes return:
```json
{ "code": "ERROR_CODE", "message": "Human readable message" }
```
Validation errors return a list:
```json
{ "code": "VALIDATION_ERROR", "error": ["Password must be at least 8 characters and contain at least one digit or special character"] }
```

| HTTP | code | Cause |
|---|---|---|
| 400 | `VALIDATION_ERROR` | Bean validation failed (auth endpoints) |
| 400 | `PASSWORD_HASHING_ISSUE` | BCrypt failed |
| 400 | `INVALID_CHAT_SIZE` | Fewer than 2 participants |
| 400 | `INVALID_PROFILE_PICTURE` | Bad MIME type or foreign URL |
| 400 | `INVALID_DEVICE_TOKEN` | FCM rejected the token |
| 401 | (empty body) | Missing or invalid access token |
| 401 | `UNAUTHORIZED` | No authenticated user in context |
| 401 | `INVALID_CREDENTIALS` | Wrong email/password |
| 401 | `EMAIL_NOT_VERIFIED` / `INVALID_TOKEN` | See [§18](#18-known-issues--todo): these two codes are currently swapped |
| 403 | `FORBIDDEN` | Not allowed (not in chat, not message owner) |
| 404 | `USER_NOT_FOUND` / `NOT_FOUND` | Resource not found |
| 409 | `USER_EXISTS` | Email+username already registered |
| 409 | `SAME_PASSWORD` | New password equals old |
| 429 | `RATE_LIMIT_EXCEEDED` / (empty) | Email backoff / IP limit |
| 500 | `STORAGE_ERROR` | Supabase storage failure |

---

## 10. Database Architecture

PostgreSQL with **one schema per module**. Tables are created by Hibernate (`ddl-auto: update` in dev, `validate` in prod), but **the schemas themselves must exist first** (see [§14.3](#143-create-the-database-schemas)).

### 10.1 ER diagram

```mermaid
erDiagram
    %% ---------- user_service ----------
    USERS {
        uuid id PK
        varchar email UK
        varchar username UK
        varchar hashed_password
        boolean has_verified_email
        timestamptz created_at
        timestamptz updated_at
    }
    EMAIL_VERIFICATION_TOKENS {
        bigint id PK
        varchar token UK
        timestamptz expires_at
        uuid user_id FK
        timestamptz used_at "nullable"
        timestamptz created_at
    }
    PASSWORD_RESET_TOKENS {
        bigint id PK
        varchar token UK
        uuid user_id FK
        timestamptz expires_at
        timestamptz used_at "nullable"
        timestamptz created_at
    }
    REFRESH_TOKENS {
        bigint id PK
        uuid user_id "no FK"
        timestamptz expires_at
        varchar hashed_token "SHA-256, Base64"
        timestamptz created_at
    }
    USERS ||--o{ EMAIL_VERIFICATION_TOKENS : has
    USERS ||--o{ PASSWORD_RESET_TOKENS : has
    USERS ||--o{ REFRESH_TOKENS : "has (logical)"

    %% ---------- chat_service ----------
    CHAT_PARTICIPANTS {
        uuid user_id PK "= users.id (copied via user.verified event)"
        varchar username UK
        varchar email UK
        varchar profile_picture_url "nullable"
        timestamptz created_at
    }
    CHATS {
        uuid id PK
        uuid creator_id FK
        timestamptz created_at
    }
    CHAT_PARTICIPANTS_CROSS_REF {
        uuid chat_id FK
        uuid user_id FK
    }
    CHAT_MESSAGES {
        uuid id PK "client- or server-generated"
        varchar content
        uuid chat_id FK "ON DELETE CASCADE"
        uuid sender_id FK
        timestamptz created_at
    }
    CHAT_PARTICIPANTS ||--o{ CHATS : creates
    CHATS ||--o{ CHAT_PARTICIPANTS_CROSS_REF : has
    CHAT_PARTICIPANTS ||--o{ CHAT_PARTICIPANTS_CROSS_REF : "member of"
    CHATS ||--o{ CHAT_MESSAGES : contains
    CHAT_PARTICIPANTS ||--o{ CHAT_MESSAGES : sends

    %% ---------- notification_service ----------
    DEVICE_TOKENS {
        bigint id PK
        uuid user_id
        varchar token UK
        varchar platform "ANDROID | IOS"
        timestamptz created_at
    }
```

> There are **no foreign keys across schemas**. `chat_service.chat_participants` and `notification_service.device_tokens` only refer to users by UUID. The `chat` module keeps its own copy of the user data it needs (username, email, picture), filled from the `user.verified` event. This is the usual "data per service" pattern and makes it easy to split the modules into microservices later.

### 10.2 Tables & indexes

| Schema.Table | Purpose | Indexes |
|---|---|---|
| `user_service.users` | Accounts | `idx_users_email`, `idx_users_username` (+ unique constraints) |
| `user_service.email_verification_tokens` | Email verification (24 h) | `idx_email_verification_token_token` |
| `user_service.password_reset_tokens` | Password reset (30 min) | `idx_password_reset_token_token` |
| `user_service.refresh_tokens` | Hashed refresh tokens | `idx_refresh_tokens_user_id`, `idx_refresh_tokens_user_token (user_id, hashed_token)` |
| `chat_service.chat_participants` | Chat-side user profile | `idx_chat_participant_username`, `idx_chat_participant_email` |
| `chat_service.chats` | Chats | PK |
| `chat_service.chat_participants_cross_ref` | Chat ⇄ participant (many-to-many) | unique `(chat_id, user_id)` ("who is in chat X"), unique `(user_id, chat_id)` ("which chats is user X in") |
| `chat_service.chat_messages` | Messages | `idx_chat_message_chat_id_created_at (chat_id, created_at DESC)`, used for pagination and latest message |
| `notification_service.device_tokens` | FCM tokens | `idx_device_tokens_user_id`, unique `idx_device_tokens_token` |

### 10.3 Notable queries

- **Chat by ID, only if the caller is a member**: one JPQL query with `JOIN FETCH` participants + creator and an `EXISTS` membership check (avoids N+1 queries and leaks no information).
- **Latest message per chat** (for the chat list): a correlated subquery on `(created_at, id)`, run once for all chats.
- **Message pagination**: `WHERE chat_id = ? AND created_at < :before ORDER BY created_at DESC` returning a `Slice` (no `COUNT` query).

---

## 11. Caching

Configured in `app/.../RedisConfig.kt` (`@EnableCaching`, `RedisCacheManager`, JSON values with type info, transaction-aware).

| Cache | Key | TTL | Filled by | Evicted by |
|---|---|---|---|---|
| default | – | 1 h | – | – |
| `messages` | `chatId` | 30 min | `ChatService.getChatMessages` (only when `before == null` and `pageSize ≤ 50`, i.e. the first page) | `sendMessage`, `deleteMessage` |

Redis also stores the rate-limit counters ([§6.3](#63-rate-limiting-redis--lua-atomic)).

---

## 12. Scheduled Jobs

| Job | Schedule | What it does |
|---|---|---|
| `EmailVerificationService.cleanUpExpiredTokens` | daily 03:00 | Delete expired verification tokens |
| `PasswordResetService.cleanUpExpiredTokens` | daily 03:00 | Delete expired reset tokens |
| `ChatWebSocketHandler.pingClients` | every 30 s | Ping sessions and close dead ones |
| `PushNotificationService.processRetries` | every 15 s | Re-send queued push notifications that are due |

---

## 13. Configuration (YAML files)

All YAML files live in `app/src/main/resources/`.

| File | Loaded | Purpose |
|---|---|---|
| `application.yml` | always | Shared config: Redis, Postgres/Hikari, JPA, mail, RabbitMQ, JWT secret, email settings, nginx trusted IPs, Supabase, Firebase |
| `application-dev.yml` | profile `dev` | Local development |
| `application-prod.yml` | profile `prod` | Production |

> ⚠️ **A profile must be active.** `jwt.expiration-minutes`, `chirp.rate-limit.ip.apply-limit`, `chirp.web-socket.allowed-origin` and `chirp.email.url` are only defined in the `dev` / `prod` files, so the app **will not start** without `spring.profiles.active=dev` (or `prod`).

### 13.1 Environment variables (secrets)

`application.yml` reads these with `${...}`. They must be set before the app starts:

| Variable | YAML key | What it is | Where to get it |
|---|---|---|---|
| `POSTGRES_PASSWORD` | `spring.datasource.password` | Postgres password | Supabase → Project Settings → Database |
| `REDIS_PASSWORD` | `spring.data.redis.password` | Redis password | Redis Cloud → Database → Security |
| `RABBITMQ_PASSWORD` | `spring.rabbitmq.password` | RabbitMQ password | CloudAMQP → Instance → Details |
| `MAILGUN_PASSWORD` | `spring.mail.password` | SMTP password | Mailgun → Sending → Domain settings → SMTP credentials |
| `JWT_SECRET_BASE64` | `jwt.secret` | Base64 HMAC key (at least 32 bytes) | Generate: `openssl rand -base64 32` |
| `SUPABASE_SERVICE_KEY` | `supabase.service-key` | Supabase **service_role** key (server-side only, never put it in the app) | Supabase → Project Settings → API |
| `SPRING_PROFILES_ACTIVE` | `spring.profiles.active` | `dev` or `prod` | – |

### 13.2 Values that are hard-coded in YAML (change them for your own setup)

| Key | File | Meaning |
|---|---|---|
| `spring.data.redis.host` / `port` / `username` | `application.yml` | Redis Cloud endpoint |
| `spring.datasource.url` / `username` | `application.yml` | `jdbc:postgresql://db.<project-ref>.supabase.co:5432/postgres` |
| `spring.rabbitmq.host` / `username` / `virtual-host` / `ssl.enabled` | `application.yml` | CloudAMQP instance |
| `spring.mail.host` / `username` | `application-dev.yml`, `application-prod.yml` | Mailgun SMTP host & login |
| `chirp.email.from` | `application.yml` | Sender address |
| `chirp.email.verification.expiry-hours` | `application.yml` | 24 |
| `chirp.email.reset-password.expiry-minutes` | `application.yml` | 30 |
| `chirp.email.url` | dev / prod | Base URL used in email links |
| `chirp.web-socket.allowed-origin` | dev / prod | Allowed WebSocket origin |
| `chirp.rate-limit.ip.apply-limit` | dev `false` / prod `true` | Turn IP rate limiting on/off |
| `jwt.expiration-minutes` | dev `1000` / prod `15` | Access-token lifetime |
| `nginx.require-proxy` | dev `false` / prod `true` | Reject requests that bypass Nginx |
| `nginx.trusted-ips` | `application.yml` | Proxy CIDRs |
| `spring.jpa.hibernate.ddl-auto` | dev `update` / prod `validate` | Schema management |
| `supabase.url` | `application.yml` | `https://<project-ref>.supabase.co` |
| `firebase.credentials-path` | `application.yml` | `classpath:firebase-credentials/chirp-firebase-adminsdk.json` |

**Tip:** to keep these out of Git, you can turn any of them into placeholders with defaults, e.g.
```yaml
spring:
  datasource:
    url: ${DB_URL:jdbc:postgresql://localhost:5432/postgres}
    username: ${DB_USERNAME:postgres}
```

### 13.3 Example: a local-only `dev` setup with Docker

To run without cloud services, start local containers and override the hosts:

```bash
docker run -d --name chirp-postgres -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:17
docker run -d --name chirp-redis -p 6379:6379 redis:7
docker run -d --name chirp-rabbit -p 5672:5672 -p 15672:15672 rabbitmq:4-management
```

Then override the properties (for example in IntelliJ, see [§15](#15-running-in-intellij-idea-environment-variables)). Spring maps env vars to properties automatically (`SPRING_DATASOURCE_URL` → `spring.datasource.url`):

```
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/postgres
SPRING_DATA_REDIS_HOST=localhost
SPRING_DATA_REDIS_PORT=6379
SPRING_DATA_REDIS_USERNAME=
SPRING_RABBITMQ_HOST=localhost
SPRING_RABBITMQ_USERNAME=guest
SPRING_RABBITMQ_VIRTUAL_HOST=/
SPRING_RABBITMQ_SSL_ENABLED=false
RABBITMQ_PASSWORD=guest
POSTGRES_PASSWORD=postgres
REDIS_PASSWORD=
```

Supabase Storage, Mailgun and Firebase still need real credentials (or the related features will fail).

---

## 14. Getting Started

### 14.1 Prerequisites

- **JDK 21** (Temurin / Corretto, etc.)
- No Gradle install needed; use the wrapper (`./gradlew`, Gradle 9.9.1)
- Accounts / instances for: **Supabase** (Postgres + Storage), **Redis**, **RabbitMQ** (CloudAMQP), **Mailgun**, **Firebase** project
- IntelliJ IDEA (Ultimate has the Spring Boot run configuration; Community works with an Application or Gradle configuration)

### 14.2 Clone

```bash
git clone https://github.com/hamzaamir749/ChatAppBackend.git
cd ChatAppBackend
```

### 14.3 Create the database schemas

Hibernate creates the tables but **not** the schemas. Run this once (Supabase → SQL Editor, or `psql`):

```sql
CREATE SCHEMA IF NOT EXISTS user_service;
CREATE SCHEMA IF NOT EXISTS chat_service;
CREATE SCHEMA IF NOT EXISTS notification_service;
```

Start once with the `dev` profile (`ddl-auto: update`) so the tables are generated. `prod` uses `validate`, so the tables must already exist there.

### 14.4 Supabase Storage bucket

Create a **public** bucket named **`profile-pictures`** (Storage → New bucket → Public). The backend signs uploads with the service key; clients read images through the public URL.

### 14.5 Firebase credentials

1. Firebase Console → Project settings → **Service accounts** → *Generate new private key*.
2. Save the file as:
   ```
   app/src/main/resources/firebase-credentials/chirp-firebase-adminsdk.json
   ```
3. This folder is already in `app/.gitignore`. **Never commit it.**

> The Android config uses `setRestrictedPackageName("com.android.chirp")`. Change it in `FirebasePushNotificationService` if your app's package name is different.

### 14.6 Run from the terminal

```bash
export SPRING_PROFILES_ACTIVE=dev
export POSTGRES_PASSWORD=...
export REDIS_PASSWORD=...
export RABBITMQ_PASSWORD=...
export MAILGUN_PASSWORD=...
export JWT_SECRET_BASE64=$(openssl rand -base64 32)   # generate once and keep it, or every token becomes invalid
export SUPABASE_SERVICE_KEY=...

./gradlew :app:bootRun
```

The app starts on **http://localhost:8080**.

---

## 15. Running in IntelliJ IDEA (environment variables)

The secrets in `application.yml` (`${POSTGRES_PASSWORD}`, `${REDIS_PASSWORD}`, `${RABBITMQ_PASSWORD}`, `${MAILGUN_PASSWORD}`, `${JWT_SECRET_BASE64}`, `${SUPABASE_SERVICE_KEY}`) are read from **environment variables of the run configuration**. Set them up once like this:

### Option A: Spring Boot run configuration (IntelliJ Ultimate)

1. Open the project (`File → Open` → select the root folder → *Open as Gradle project*). Wait for the Gradle sync to finish.
2. Set the project SDK to **21**: `File → Project Structure → Project → SDK`.
3. Open `app/src/main/kotlin/com/backend/chirp/ChirpApplication.kt` and click the ▶ gutter icon next to `fun main` → *Modify Run Configuration…*
   (or `Run → Edit Configurations… → + → Spring Boot`).
4. Fill in:
   - **Main class:** `com.backend.chirp.ChirpApplicationKt`
   - **Module / classpath:** `chirp.app.main`
   - **Active profiles:** `dev`
5. Click **Modify options → Environment variables** (if the field isn't visible), then click the 📄 icon on the **Environment variables** field and add one row per variable:

   | Name | Value |
   |---|---|
   | `POSTGRES_PASSWORD` | `your-supabase-db-password` |
   | `REDIS_PASSWORD` | `your-redis-password` |
   | `RABBITMQ_PASSWORD` | `your-cloudamqp-password` |
   | `MAILGUN_PASSWORD` | `your-mailgun-smtp-password` |
   | `JWT_SECRET_BASE64` | output of `openssl rand -base64 32` |
   | `SUPABASE_SERVICE_KEY` | `your-supabase-service-role-key` |

   Or paste them into the single-line field, separated by `;`:
   ```
   POSTGRES_PASSWORD=xxx;REDIS_PASSWORD=xxx;RABBITMQ_PASSWORD=xxx;MAILGUN_PASSWORD=xxx;JWT_SECRET_BASE64=xxx;SUPABASE_SERVICE_KEY=xxx
   ```
6. **Apply → Run** ▶.

### Option B: Application run configuration (IntelliJ Community)

Same as above, but choose `+ → Application`:
- **Main class:** `com.backend.chirp.ChirpApplicationKt`
- **Module:** `chirp.app.main`
- **VM options** (`Modify options → Add VM options`): `-Dspring.profiles.active=dev`
- **Environment variables:** as in step 5 (you can also add `SPRING_PROFILES_ACTIVE=dev` here instead of the VM option)

### Option C: Gradle run configuration

`+ → Gradle`:
- **Run:** `:app:bootRun`
- **Gradle project:** `ChatAppBackend`
- **Environment variables:** as in step 5, plus `SPRING_PROFILES_ACTIVE=dev`

### Option D: `.env` file

1. Install the **EnvFile** plugin (`Settings → Plugins → Marketplace → "EnvFile"`).
2. Create `.env` in the project root (**add `.env` to `.gitignore`!**):
   ```dotenv
   SPRING_PROFILES_ACTIVE=dev
   POSTGRES_PASSWORD=xxx
   REDIS_PASSWORD=xxx
   RABBITMQ_PASSWORD=xxx
   MAILGUN_PASSWORD=xxx
   JWT_SECRET_BASE64=xxx
   SUPABASE_SERVICE_KEY=xxx
   ```
3. In the run configuration → **EnvFile** tab → *Enable EnvFile* → `+` → select `.env`.

### Check that it worked

The console should show something like:
```
The following 1 profile is active: "dev"
FirebaseApp admin sdk initialized successfully
HikariPool... - Start completed.
Tomcat started on port 8080 (http)
Started ChirpApplicationKt in ... seconds
```

Common startup errors:

| Error | Fix |
|---|---|
| `Could not resolve placeholder 'POSTGRES_PASSWORD'` (or another variable) | The environment variable isn't set in this run configuration |
| `Could not resolve placeholder 'jwt.expiration-minutes'` / `chirp.rate-limit.ip.apply-limit` | No active profile; set `dev` |
| `FileNotFoundException ... chirp-firebase-adminsdk.json` | Firebase key missing (see [§14.5](#145-firebase-credentials)) |
| `schema "user_service" does not exist` | Run the SQL in [§14.3](#143-create-the-database-schemas) |
| `WeakKeyException` / `IllegalArgumentException` from JWT | `JWT_SECRET_BASE64` isn't valid Base64 or is shorter than 32 bytes |
| `SecurityException: No valid client IP in proxy headers` | You're running `prod` without Nginx; use `dev` locally |

---

## 16. Build & Deployment

### Build

```bash
./gradlew clean :app:bootJar
# → app/build/libs/app-0.0.1-SNAPSHOT.jar
```

### Run the JAR

```bash
SPRING_PROFILES_ACTIVE=prod \
POSTGRES_PASSWORD=... REDIS_PASSWORD=... RABBITMQ_PASSWORD=... \
MAILGUN_PASSWORD=... JWT_SECRET_BASE64=... SUPABASE_SERVICE_KEY=... \
java -jar app/build/libs/app-0.0.1-SNAPSHOT.jar
```

Before going to production:
- Set `chirp.email.url` (`application-prod.yml`) to your public API URL; email links are built from it.
- Set `chirp.web-socket.allowed-origin` to your real origin.
- Make sure the tables exist (`ddl-auto: validate`).
- Put the app behind Nginx, and list Nginx's IP in `nginx.trusted-ips`.

### Nginx example (REST + WebSocket, sets `X-Real-IP`)

```nginx
server {
    listen 443 ssl;
    server_name api.example.com;

    # ssl_certificate ...; ssl_certificate_key ...;

    location /ws/ {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_read_timeout 120s;   # > 60s pong timeout
    }

    location / {
        proxy_pass http://127.0.0.1:8080;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

> Retry queues for push notifications and WebSocket sessions are kept **in memory**. Running several instances needs sticky sessions for WebSockets and a shared pub/sub (e.g. Redis or RabbitMQ fan-out) to broadcast across nodes.

---

## 17. Project Structure

```
ChatAppBackend/
├── app/                                   # Bootable Spring Boot application
│   └── src/main/
│       ├── kotlin/com/backend/chirp/
│       │   ├── ChirpApplication.kt        # @SpringBootApplication @EnableScheduling
│       │   ├── api/security/SecurityConfig.kt
│       │   └── infra/caching/RedisConfig.kt
│       └── resources/
│           ├── application.yml
│           ├── application-dev.yml
│           ├── application-prod.yml
│           └── firebase-credentials/      # (git-ignored) chirp-firebase-adminsdk.json
├── common/                                # Shared kernel
│   └── src/main/kotlin/com/backend/chirp/
│       ├── api/  (CommonExceptionHandler, requestUserId)
│       ├── domain/ (events: ChirpEvent, UserEvent, ChatEvent; exceptions; type aliases)
│       ├── infra/message_queue/ (RabbitMqConfig, EventPublisher, MessageQueues, ChirpEventTypeMapper)
│       └── service/JwtService.kt
├── user/                                  # Auth & users
│   └── src/main/
│       ├── kotlin/com/backend/chirp/
│       │   ├── api/ (AuthController, DTOs, JwtAuthFilter, IpRateLimit*, WebMvcConfig, AuthExceptionHandler)
│       │   ├── domain/ (User, AuthenticatedUser, EmailVerificationToken, exceptions)
│       │   ├── infra/ (entities, repositories, rate_limiting, security, NginxConfig)
│       │   └── service/ (AuthService, EmailVerificationService, PasswordResetService)
│       └── resources/ (ip_rate_limit.lua, email_rate_limit.lua)
├── chat/                                  # Chats, messages, WebSocket, profile pictures
│   └── src/main/kotlin/com/backend/chirp/
│       ├── api/ (ChatController, ChatMessageController, ChatParticipantController,
│       │         websocket/ChatWebSocketHandler, WebSocketConfig, DTOs, ws DTOs)
│       ├── domain/ (Chat, ChatMessage, ChatParticipant, events, exceptions)
│       ├── infra/ (entities, repositories, messaging/ChatUserEventListener, storage/Supabase*)
│       └── service/ (ChatService, ChatMessageService, ChatParticipantService, ProfilePictureService)
├── notification/                          # Email + push
│   └── src/main/
│       ├── kotlin/com/backend/chirp/
│       │   ├── api/ (DeviceTokenController, DTOs)
│       │   ├── domain/ (DeviceToken, PushNotification, PushNotificationSendResult)
│       │   ├── infra/ (DeviceTokenEntity/Repository, message_queue listeners, FirebasePushNotificationService)
│       │   └── service/ (EmailService, EmailTemplateService, PushNotificationService)
│       └── resources/templates/emails/ (layout, header, footer, account-verification, reset-password)
├── build-logic/                           # Gradle convention plugins
├── gradle/libs.versions.toml              # Version catalog
├── build.gradle.kts
└── settings.gradle.kts
```

---

## 18. Known Issues / TODO

Found while reviewing the code for this README:

- [ ] **`ChatExceptionHandler` is missing `@RestControllerAdvice`**, so `ChatNotFoundException`, `InvalidChatSizeException`, `InvalidProfilePictureException`, `StorageException`, etc. currently come back as **500** instead of the documented 400/404.
- [ ] **`PasswordResetService.changePassword`** checks `newPassword` against the stored hash; it should check **`oldPassword`**. As written, a correct old password is rejected with `INVALID_CREDENTIALS`.
- [ ] **Swapped error codes** in `AuthExceptionHandler`: `InvalidTokenException` returns `EMAIL_NOT_VERIFIED`, and `EmailNotVerifiedException` returns `INVALID_TOKEN`.
- [ ] **Register duplicate check** uses `findByEmailAndUsername` (both must match). An existing email with a new username (or the reverse) reaches the DB unique constraint and fails with a 500 instead of `409 USER_EXISTS`. Use `existsByEmailOrUsername` instead.
- [ ] **WebSocket multi-device**: in `afterConnectionEstablished`, `userToSessions.compute` only adds the session ID when the set is new, so a second connection from the same user is not registered. In addition, `broadcastToChat` calls `sendToUser` once per session, so after that fix a multi-device user would get duplicate frames. Collect the target user IDs into a `Set` first.
- [ ] **WebSocket handshake** uses `getUserIdFromToken`, which does not check the token type or handle invalid tokens. Call `validateAccessToken` first and close with `POLICY_VIOLATION` when it fails.
- [ ] `application-prod.yml` still points `chirp.email.url` and `chirp.web-socket.allowed-origin` at `localhost`.
- [ ] Infrastructure hostnames and usernames (Supabase project ref, Redis host, CloudAMQP user, Mailgun login) are committed in YAML. Consider moving them to environment variables too.
- [ ] `RabbitMqConfig` TODO: handle failures that happen after an event is published (e.g. a transactional outbox).
- [ ] Push retry queue and WebSocket session registry are in memory and are lost on restart / not shared between instances.
- [ ] No database migrations (Flyway/Liquibase) yet; schemas are created manually and tables through Hibernate.
- [ ] Tests: only the default context-load test exists.

---

## License

_Add your license here._
