# PulseWallet deployment guide

This repository contains a Vite SPA, a Spring Boot API, a FastAPI fraud model
service, and PostgreSQL migrations. Vercel hosts the frontend only; deploy the
Java API and fraud service to Java/container-compatible hosts and use a
reachable PostgreSQL instance.

## 1. Vercel frontend

Import the repository in Vercel and set **Root Directory** to `frontend`.
In the project build settings use:

- Install command: `npm ci`
- Build command: `npm run build`
- Output directory: `dist`

`frontend/vercel.json` also declares the build/output settings and rewrites
client-side routes to the SPA entry point so refreshes and direct navigation
work.

Set `VITE_API_BASE_URL` in the Vercel project's Production environment to the
public HTTPS origin of the Spring API, for example `https://api.example.com`.
Do not append `/api`; the API client appends paths such as `/api/auth/login`.
Vite embeds this value into browser JavaScript, so it must be a URL, never a
secret. Set the value for Preview separately if previews use a different API.

## 2. Spring Boot API

The root `Dockerfile` builds the existing Java 25 Spring Boot application.
Deploy it as a container from the repository root, or build a JAR with
`.\mvnw.cmd package` on Windows (`./mvnw package` on macOS/Linux) and run it
with `SPRING_PROFILES_ACTIVE=prod`.

Configure these values in the Java host's secret/environment settings:

| Variable | Required | Purpose |
|---|---:|---|
| `SPRING_PROFILES_ACTIVE` | Yes | Set to `prod`. |
| `JWT_SECRET` | Yes | Unique random secret, at least 32 bytes. Generate with `openssl rand -base64 48`; do not reuse the example or a development secret. |
| `DB_USERNAME` | Yes | PostgreSQL user. |
| `DB_PASSWORD` | Yes | PostgreSQL password; store as a host secret. |
| `DATABASE_URL`, `SPRING_DATASOURCE_URL` | One required, or use fields below | JDBC URL, e.g. `jdbc:postgresql://HOST:5432/DB?sslmode=require`. |
| `RENDER_DATABASE_URL` | Render only; alternative to JDBC URLs | Render's private `postgresql://...` connection string; the production profile adds the JDBC prefix. |
| `DB_HOST`, `DB_PORT`, `DB_NAME` | If no URL is supplied | PostgreSQL connection components. `DB_PORT` defaults to `5432`. |
| `CORS_ALLOWED_ORIGINS` | Yes | Comma-separated exact browser origins, with scheme and no path. Include `https://pulsewallet-wheat.vercel.app` and any production custom domain. Do not use `*`. |
| `FRAUD_API_URL` | Yes | Reachable fraud-service origin, e.g. `https://fraud.example.com`; the API appends `/fraud-check`. |
| `PORT` or `SERVER_PORT` | Host-dependent | The app honors platform `PORT` first; otherwise it uses `SERVER_PORT` (default `8080`). |

Optional variables already read by the application:

| Variable | Default / purpose |
|---|---|
| `JWT_EXPIRATION_MINUTES` | `60`. |
| `DB_POOL_MAX`, `DB_POOL_MIN` | Production Hikari pool limits (`5`, `1`). |
| `FRAUD_API_CONNECT_TIMEOUT_MS`, `FRAUD_API_READ_TIMEOUT_MS`, `FRAUD_API_MAX_RETRIES` | Fraud service timeouts/retries (`3000`, `5000`, `2`). |
| `FRAUD_SCORE_THRESHOLD` | Risk threshold (`0.5`). |
| `PULSEWALLET_BASE_CURRENCY`, `PULSEWALLET_EXCHANGE_RATE_CACHE_MS`, `EXCHANGE_RATE_BASE_URL` | Currency behavior and exchange-rate source. |
| `GEMINI_API_KEY`, `GEMINI_MODEL`, `GEMINI_BASE_URL` | Optional server-side AI assistant configuration. Never use a `VITE_` name for this key. |
| `PULSEWALLET_BANK_SYNC_AA_CLIENT_ID`, `PULSEWALLET_BANK_SYNC_AA_CLIENT_SECRET`, `PULSEWALLET_BANK_SYNC_AA_BASE_URL` | Optional Account Aggregator readiness settings. The current component does not perform live provider API calls. |
| `CARD_BIN_LOOKUP_URL`, `CARD_BIN_LOOKUP_API_KEY` | Optional server-side BIN provider settings; the current provider is a stub and does not issue lookup requests. |
| `SPRING_SERVLET_MULTIPART_MAX_FILE_SIZE`, `SPRING_SERVLET_MULTIPART_MAX_REQUEST_SIZE` | Statement upload request limits (`10MB`, `11MB`). The parser also enforces a 10 MB PDF limit. |

Production properties intentionally require the database credentials, CORS
origins, and fraud-service URL instead of silently using development defaults.
Flyway applies the versioned migrations at startup; take a database backup
before deploying schema changes. Hibernate validates the migrated schema and
does not modify it.

The API uses stateless JWT bearer authentication. Registration and login are
`POST /api/auth/register` and `POST /api/auth/login`; other `/api` operations
require `Authorization: Bearer <token>` except the public health and market
routes. Production Actuator exposes health/info only. Check
`GET /actuator/health` and `GET /api/health` after deployment.

## 3. Render deployment (Spring, FastAPI, PostgreSQL)

The root `render.yaml` defines the production branch `main`, a public Spring
web service, a private FastAPI service, and a private managed PostgreSQL
database, all in Singapore. Auto-deploy is disabled for future Git changes.
Applying the Blueprint still provisions the resources and triggers their
initial deployments. The backend runs Flyway migrations at startup before
Hibernate validates the schema. Review the Blueprint and its resources in
Render before applying it.

To create the services, push the reviewed deployment configuration to `main`
only after approving that Git operation, then in Render choose **New +
> Blueprint**, connect `devansh13-tech/PulseWallet`, select `main`, and review
the resources and prices before applying. Applying it provisions paid
resources and performs initial deploys; do not confirm until you approve the
estimated charges. This repository configuration does not provision or deploy
anything by itself.

The Blueprint uses Render's current paid plans for the backend (`1c-2g`),
private fraud service (`0.5c-512mb`), and PostgreSQL (`0.1c-256mb`). At the
currently listed prices this is about **$38/month** before storage, bandwidth,
taxes, or other usage; confirm current prices in Render before approving.
Free services are not a production substitute: free web services can sleep,
and free Postgres expires after 30 days. See
[Render pricing](https://render.com/pricing) and
[Render Blueprint reference](https://render.com/docs/blueprint-spec).

Render's private service reference supplies FastAPI's internal `host:port`
without a URL scheme. Spring now accepts either that format or a full `http(s)`
URL for `FRAUD_API_URL`; the request remains private within the Render region.
Render uses a TCP readiness check for private services; verify FastAPI's
`/health` response from the Render service shell or verify inference through
Spring. The Spring web service uses `/actuator/health` as its HTTP health-check
path.

After applying the Blueprint, monitor the initial deployments. The desired
verification order is:

1. Confirm PostgreSQL is available. The Spring Blueprint references its
   private connection string, username, database, and password; keep the
   database private (`ipAllowList: []`).
2. Verify `pulsewallet-fraud` is accepting private TCP connections. From its
   service shell, check `/health` reports `model_loaded: true` and
   `scaler_loaded: true`; it is not publicly addressable. Test inference
   through the Spring API as well.
3. Check `pulsewallet-api` at `/actuator/health`, then `/api/health`
   (database status), and confirm Flyway migration completion in logs.
4. Copy the actual public HTTPS origin assigned to `pulsewallet-api`; do not
   guess or hardcode a sample URL. Set it as Vercel's Production
   `VITE_API_BASE_URL`, with no `/api` suffix, then trigger a fresh Vercel
   deployment. No Vercel setting is changed by this repository.
5. Test CORS preflight from `https://pulsewallet-wheat.vercel.app`, then
   registration, login, authenticated transactions, and fraud scoring.

Set the Vercel environment variable only after the backend URL exists:
`VITE_API_BASE_URL=https://<actual-render-api-host>`. It is public browser
configuration, not a secret.

## 4. Python fraud service

Deploy `fraud-detection/Dockerfile` with the build context set to
`fraud-detection`. It installs the pinned inference dependencies from
`requirements-prod.txt`, packages the committed model/scaler artifacts from
`models/`, binds to `0.0.0.0`, and honors the host-provided `PORT` (default
`8000`).

Configure `FRAUD_SCORE_THRESHOLD` consistently with the Spring service. Verify
`GET /health` reports `model_loaded: true` and `scaler_loaded: true`. The Spring
host's `FRAUD_API_URL` must be the fraud service's reachable HTTPS origin; the
inter-service call is `POST /fraud-check`. The public Spring endpoint
`POST /api/fraud/check` remains protected by JWT.

The inference artifacts are tracked in `fraud-detection/models/`; the Docker
build does not train a model or download a dataset. Retraining uses the
separate development/training dependencies in `requirements.txt`.

## 5. PostgreSQL

Use a persistent PostgreSQL database. For managed databases, configure the
provider's host, database, user, password, and TLS-required JDBC URL as
environment values. Do not put credentials in the frontend or source control.
For the bundled Docker Compose database, the persistent named volume survives
container restarts; it is not a substitute for off-host backups.

The production profile accepts JDBC `DATABASE_URL`, then JDBC
`SPRING_DATASOURCE_URL`, then Render's `RENDER_DATABASE_URL`, or the
`DB_HOST`/`DB_PORT`/`DB_NAME` components. `DB_USERNAME` and `DB_PASSWORD`
remain required in all cases. Compose's production example uses the bundled
PostgreSQL service and applies the same Flyway migrations.

## 6. Connect the services

1. Provision PostgreSQL and deploy the fraud service.
2. Deploy Spring Boot with the database credentials, a freshly generated
   `JWT_SECRET`, `FRAUD_API_URL`, and `CORS_ALLOWED_ORIGINS`.
3. Confirm Spring's `/actuator/health` is `UP` and `/api/health` reports the
   database as `UP`.
4. Set Vercel's `VITE_API_BASE_URL` to the Spring API origin and deploy the
   frontend. The frontend variable is public; Gemini/database/JWT credentials
   belong only in the backend host's secret store.
5. Test login, an authenticated API request, a statement PDF upload under
   10 MB, and fraud scoring through Spring. Check that the backend can reach
   the fraud service from its network.

For a single self-managed Docker host, copy `.env.production.example` to
`.env.production`, replace every placeholder, set the exact public frontend
origin in `CORS_ALLOWED_ORIGINS`, then validate and start the full stack:

```powershell
docker compose -f docker-compose.prod.yml --env-file .env.production config --quiet
docker compose -f docker-compose.prod.yml --env-file .env.production up -d --build
```

## 7. Production verification checklist

- [ ] Vercel Root Directory is `frontend`; production build completes and `/`,
  `/login`, and a refreshed nested route load the SPA.
- [ ] `VITE_API_BASE_URL` is the HTTPS Spring API origin and contains no secret
  or `/api` suffix.
- [ ] Spring runs with the `prod` profile; health is `UP`, migrations completed,
  and PostgreSQL is persistent and backed up.
- [ ] `JWT_SECRET`, database credentials, and any Gemini key are unique live
  secrets stored only in backend/provider secret settings.
- [ ] CORS permits only the deployed frontend origin(s).
- [ ] Fraud `/health` confirms model/scaler loaded; Spring can call
  `/fraud-check` over the private or authenticated service network.
- [ ] Upload, login, and authenticated API checks pass against production.
- [ ] Logs and alerts are configured for failed health checks, database
  connection failures, and fraud-service fallback events.

## Known production limitations

- The Account Aggregator integration currently models readiness/consent
  responses; it is not a live provider connector. The external BIN lookup
  component is also a stub. Configure real approved providers before claiming
  those features are live.
- If the fraud service is unavailable, Spring deliberately returns its existing
  safe fallback result instead of blocking the transaction. This preserves
  availability but is not equivalent to a successful fraud check; monitor it
  and decide the operational risk policy before production use.
- A JWT value was present in older committed development instructions. It has
  been removed from the current files, but Git history is preserved; rotate any
  secret that may have been used and do not reuse it.
