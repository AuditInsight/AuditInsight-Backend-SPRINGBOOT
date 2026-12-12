# AuditInsight — Backend

REST API for AuditInsight: bookkeeping, evidence management, e-signatures, subscriptions and audit review for small businesses (MSEs) and NGOs in Rwanda.

- **Production API:** https://api.auditinsight.tech/api
- **API docs:** [Swagger UI](https://api.auditinsight.tech/swagger-ui/index.html) (OpenAPI JSON at `/v3/api-docs`)
- **Frontend:** [AuditInsight-Frontend](https://github.com/AuditInsight/AuditInsight-Frontend), live at https://www.auditinsight.tech

## Tech stack

- **Java 21**, **Spring Boot 4** with **WebFlux** (reactive, Netty)
- **PostgreSQL** through **R2DBC**; schema managed by **Flyway** (`src/main/resources/db/migration`, `V1`–`V31`)
- **JWT** authentication, plus Google sign-in (OAuth2)
- **Cloudinary** for file storage, **Brevo** for email
- **pawaPay** for MTN Mobile Money, **Flutterwave** for cards
- **Gotenberg** to convert Word/Excel documents to PDF for signing
- **springdoc-openapi** for Swagger UI

## Project structure

Package `com.diana.auditinsightbackendspringboot`:

| Package | Contents |
|---|---|
| `Controllers` | REST endpoints: `Auth`, `Organisation`, `Transaction`, `Evidence`, `Signature`, `DocumentIntegrity`, `ReviewQueue`, `Subscription`, `Plan`, `PlatformAccess`, `PublicOffer`, `ClientProfile`, `AuditorProfile` |
| `Services` | Business logic (payments, signatures, email, storage, conversions, schedulers) |
| `Admin` | Admin panel: organisations, users, plans, subscriptions, free access and trials, payments ledger, audit log, super-admin seeding |
| `Authentication` | `SecurityConfig` (JWT filter, CORS), OAuth2 |
| `Models`, `Repositories`, `DTOs`, `Enum` | R2DBC entities, repositories, request/response objects |
| `Exceptions` | Custom exceptions and the global error handler, which turns them into HTTP errors with a message |
| `config` | Spring configuration |

## Running locally

### With Docker Compose (Postgres + backend)

```bash
cp .env.example .env    # fill in the values, see below
docker compose up --build
```

Postgres is exposed on `localhost:5433`, and the API on `http://localhost:8080`.

### With Maven

Start a PostgreSQL 16 database, set the environment variables, then:

```bash
./mvnw spring-boot:run
```

### Tests

```bash
./mvnw test
```

If you only have Java 17 installed, Spring Boot 4 also runs on it:

```bash
JAVA_HOME=/path/to/jdk-17 ./mvnw -Djava.version=17 test
```

## Configuration

All settings come from environment variables (see `.env.example`). Spring profile: `SPRING_PROFILES_ACTIVE=production` in production (`dev` by default).

| Variable | Required | Description |
|---|---|---|
| `SPRING_DATABASE_URL` | yes | R2DBC URL, e.g. `r2dbc:postgresql://host:5432/db` |
| `FLYWAY_URL` | yes | JDBC URL to the same database, e.g. `jdbc:postgresql://host:5432/db` |
| `SPRING_DATABASE_USERNAME`, `SPRING_DATABASE_PASSWORD` | yes | Database login |
| `JWT_SECRET` | yes | Signs login tokens. Changing it logs everyone out. |
| `ADMIN_USERNAME`, `ADMIN_PASSWORD` | yes | Super admin created at startup if it doesn't exist |
| `CLOUDINARY_CLOUD_NAME`, `CLOUDINARY_API_KEY`, `CLOUDINARY_API_SECRET` | yes | File storage |
| `CLOUDINARY_DELIVERY_TYPE` | no | `upload` (default) |
| `BREVO_API_KEY`, `BREVO_SENDER_EMAIL`, `BREVO_SENDER_NAME` | yes | Outgoing email |
| `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET` | yes | Google sign-in |
| `PAWAPAY_API_TOKEN` | yes | pawaPay token. It must match `PAWAPAY_API_BASE_URL`: a sandbox token fails on live, and the reverse. |
| `PAWAPAY_API_BASE_URL` | no | `https://api.pawapay.io` (live, default) or `https://api.sandbox.pawapay.io` |
| `PAWAPAY_PROVIDER` | no | `MTN_MOMO_RWA` (default) |
| `FLUTTERWAVE_SECRET_KEY`, `FLUTTERWAVE_WEBHOOK_SECRET_HASH`, `FLUTTERWAVE_REDIRECT_URL` | yes | Card payments |
| `FLUTTERWAVE_BASE_URL` | no | `https://api.flutterwave.com/v3` (default) |
| `EXCHANGE_RATE_API_KEY` | yes | Currency conversion |
| `EXCHANGE_RATE_API_BASE_URL` | no | `https://v6.exchangerate-api.com/v6` (default) |
| `GOTENBERG_URL` | no | Gotenberg address for Word/Excel → PDF. Empty disables conversion. |
| `GOTENBERG_TIMEOUT_SECONDS` | no | `90` (default) |
| `FRONTEND_URL` | no | Website address used in email links; `https://www.auditinsight.tech` (default) |
| `PAYMENT_RECONCILIATION_INTERVAL_MS`, `..._STALE_AFTER_MINUTES`, `..._EXPIRE_AFTER_HOURS` | no | Pending-payment sweep: every `600000` ms, payments older than `15` min re-checked, expired after `24` h |
| `STORAGE_MAKE_PRIVATE` | no | One-off startup job that makes stored files private. Leave empty normally. |
| `PORT` | no | `8080` (default) |

Allowed website origins (CORS) are set in `cors.allowed-origins` in `src/main/resources/application-production.properties`.

## How the main flows work

### Accounts
- **Sign-up:** owners (`CLIENT`) and auditors register and verify their email with a 6-digit code (`/api/auth/verify-otp`, `/api/auth/resend-otp`).
- **Forgot password:** `POST /api/auth/forgot-password` emails a reset code (valid 10 minutes), and `POST /api/auth/reset-password` sets the new password.
- **Inviting members:** `POST /api/organisations/{orgId}/members/invite`. For a new email, the account is created and an email sends a temporary password, the invitation token and a **Log in** button (`<FRONTEND_URL>/log-in?inviteToken=…`). For an existing account, an invitation email with the same kind of button is sent.

### Evidence and signatures
- Uploaded files are stored on Cloudinary with a SHA-256 hash, and every action is written to an audit trail.
- `POST /api/evidence/{id}/signatures` signs a document after a one-time email code (`/signatures/verification-code`).
- `POST /api/evidence/{id}/signature-requests` asks active members of the same organisation to sign. Each one gets an email with a **Log in to sign** button.
- `GET /api/signature-requests/pending` lists what the logged-in user has been asked to sign, and `POST /api/signature-requests/{id}/decline` declines a request.
- `POST /api/signature-requests/{id}/cancel` withdraws a pending request (the sender or the organisation owner).

### Guest signing (people outside the organisation)
- Any active member can ask someone outside the organisation to sign: send `guests: [{ "email", "name" }]` to `POST /api/evidence/{id}/signature-requests`. An email that belongs to an active member becomes a normal member request instead.
- The guest gets an email with a **Review & sign** button to `<FRONTEND_URL>/sign/{token}`. The link works for 14 days and needs no account. Only the SHA-256 of the token is stored.
- Public endpoints under `/api/public/guest-signing/{token}`: `GET` (details and state), `GET /document` (the PDF to sign), `POST /verification-code`, `POST /sign`, `POST /decline`, `GET /signed-copy`.
- Before signing, the guest confirms their email with a 6-digit code, the same as members. Signing is refused if the link expired or was cancelled, or if the organisation currently has no platform access.
- Guest signatures are stored with `signer_email` and no `signer_id`. Their actions appear in the document's activity history as "Name (email) — guest".

### Payments
- **MTN Mobile Money (pawaPay):** checkout creates a deposit, and the customer approves the MTN prompt on their phone. The result arrives at the callback `POST /api/subscriptions/webhooks/pawapay`, which must be set as the deposit callback URL in the pawaPay dashboard (`https://api.auditinsight.tech/api/subscriptions/webhooks/pawapay`). The callback is only a trigger: the status is always re-checked with pawaPay before a subscription is activated.
- **Cards (Flutterwave):** built (`/webhooks/flutterwave`), but currently disabled in the frontend.
- At startup the log prints a `[payments-setup]` summary (live or sandbox, token set, provider), which is the quickest way to spot a misconfiguration.

### Scheduled jobs
- `PaymentReconciliationScheduler`: re-checks pending payments and expires stale ones.
- `SubscriptionExpiryScheduler` (hourly): ends expired subscriptions and emails expiry and trial reminders.
- `ReviewQueueScheduler` (hourly): flags transactions that have waited in the review queue for more than 24 hours.

## Deployment

- Hosted on **Railway**: project `loving-bravery`, environment `production`, with three services:
  - `AuditInsight-Backend-SPRINGBOOT`: this repo, built with the `Dockerfile` and **redeployed automatically on every push to `master`**
  - `Postgres`: the backend's database settings use Railway references (`${{Postgres.PGHOST}}` and similar), so no password is copied by hand
  - `gotenberg`: the `gotenberg/gotenberg:8` image on port 3000, reached privately through `GOTENBERG_URL=http://${{gotenberg.RAILWAY_PRIVATE_DOMAIN}}:3000`
- Custom domain **`api.auditinsight.tech`**: a CNAME to the Railway target plus a `_railway-verify.api` TXT record, both at the domain's DNS provider.
- Release flow: feature branch → PR to `master` → merge → Railway redeploys.
- Inspect it with the Railway CLI: `railway login`, then `railway link`, `railway logs`, `railway variables`.

## Known gaps

- `docker-compose.yml` health-checks `/actuator/health`, but Spring Boot Actuator isn't a dependency, so that check fails locally.
