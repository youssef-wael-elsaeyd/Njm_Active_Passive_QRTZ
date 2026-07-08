# Running NJM-AA-MISSION as Docker Containers

This runs the **active/active site-toggling** demo as three containers: one PostgreSQL
database and two application instances (`SITE_A`, `SITE_B`). Only the instance whose
site is flagged `is_active = true` in the `njm_qrtz_sites` control table runs the Quartz
scheduler and fires `HelloJob`. Flip the flag and the job fails over to the other
instance within one poll interval (~5s).

---

## 1. Prerequisites

- Docker Engine + Docker Compose v2 (`docker compose`, not the old `docker-compose`).
- Nothing else — the jars are built **inside** the image, so you don't need Maven or a
  JDK installed locally.

> **Port note:** the database publishes host port **5433**. If you already have another
> container using 5433 (e.g. a standalone `quartz-postgres`), stop it first:
> ```bash
> docker stop quartz-postgres
> ```

---

## 2. What gets started

| Container | Role | Site | Behavior |
|---|---|---|---|
| `quartz-postgres-sites` | PostgreSQL 17 | — | Auto-creates the Quartz + `njm_qrtz_sites` tables and seeds `SITE_A`/`SITE_B` on first start |
| `njm-app-site-a` | App instance | `SITE_A` | **Active** by seed → fires `HelloJob` every 10s |
| `njm-app-site-b` | App instance | `SITE_B` | **Passive** → scheduler in stand-by, idle |

The site name is **baked into each image** at build time (via the `siteA` / `siteB`
Maven profiles), so the two containers differ without any per-instance config files.

---

## 3. Start both instances

From this directory (`src/main/resources/docker`):

```bash
docker compose -f docker-compose.sites.yml up --build
```

- `--build` is only needed the **first time** or after a code change.
- Add `-d` to run in the background:
  ```bash
  docker compose -f docker-compose.sites.yml up --build -d
  ```

You should see `njm-app-site-a` logging every 10 seconds:

```
>>> HelloJob FIRED  |  site=SITE_A  |  quartzInstanceId=...
```

and `njm-app-site-b` staying silent (scheduler in stand-by).

---

## 4. Watch the logs

```bash
# both apps together
docker compose -f docker-compose.sites.yml logs -f app-site-a app-site-b

# just one
docker logs -f njm-app-site-a
```

---

## 5. Health checks

Each app exposes Spring Boot Actuator:

- SITE_A → http://localhost:8081/actuator/health
- SITE_B → http://localhost:8082/actuator/health

---

## 6. Test the failover

Flip the active flag on the shared database. Within ~5s (one poll interval) SITE_A
stands down and SITE_B takes over:

```bash
docker exec quartz-postgres-sites psql -U postgres -d quartz_demo -c \
 "UPDATE njm_qrtz_sites SET is_active=false WHERE site_name='SITE_A'; \
  UPDATE njm_qrtz_sites SET is_active=true  WHERE site_name='SITE_B';"
```

Expected:
- `njm-app-site-a` logs `Site 'SITE_A' PASSIVE -> scheduler STOOD DOWN` and stops firing.
- `njm-app-site-b` logs `Site 'SITE_B' ACTIVE -> scheduler STARTED` and begins firing
  `HelloJob | site=SITE_B`.

Flip it back to return control to SITE_A:

```bash
docker exec quartz-postgres-sites psql -U postgres -d quartz_demo -c \
 "UPDATE njm_qrtz_sites SET is_active=false WHERE site_name='SITE_B'; \
  UPDATE njm_qrtz_sites SET is_active=true  WHERE site_name='SITE_A';"
```

> The control table has a partial unique index (`ux_njm_qrtz_sites_one_active`) allowing
> at most one active site, so you must clear the current active row before setting the
> new one — the paired `UPDATE`s above do exactly that.

### Inspect the state directly

```bash
# who is flagged active?
docker exec quartz-postgres-sites psql -U postgres -d quartz_demo \
  -c "SELECT site_name, is_active FROM njm_qrtz_sites ORDER BY site_name;"

# both instances check in to the Quartz cluster:
docker exec quartz-postgres-sites psql -U postgres -d quartz_demo \
  -c "SELECT instance_name, last_checkin_time FROM qrtz_scheduler_state;"
```

---

## 6b. Inspect the actual properties of each container

Three ways, from quickest to most complete.

### a) Effective values from the logs (no setup)
The resolved site name is printed at startup and on every fire:
```bash
docker logs njm-app-site-a | grep -E "Watchdog started|HelloJob FIRED"
# Watchdog started for site 'SITE_A' ...
```

### b) Environment variables passed to the container
Shows only what the compose file injects (e.g. the DB URL override):
```bash
docker exec njm-app-site-a env | grep -i spring
# or the raw list:
docker inspect njm-app-site-a --format '{{range .Config.Env}}{{println .}}{{end}}'
```

### c) Actuator `/env` — the *actual resolved* properties (recommended)
The `env` and `configprops` endpoints are exposed (see `application.properties`).
They show the effective value **and which property source won** — the best way to
confirm the baked site name.

```bash
# one property (value + winning source + the override chain):
curl -s http://localhost:8081/actuator/env/app.site.name        # SITE_A
curl -s http://localhost:8082/actuator/env/app.site.name        # SITE_B
curl -s http://localhost:8081/actuator/env/spring.datasource.url

# everything, grouped by source:
curl -s http://localhost:8081/actuator/env

# all @ConfigurationProperties beans:
curl -s http://localhost:8081/actuator/configprops
```

Example (`.../env/app.site.name` on SITE_A) — note the source is `deployment.properties`:
```json
{"property":{"source":"Config resource 'class path resource [deployment.properties]' ...",
             "value":"SITE_A"}, ...}
```

> Pretty-print with `| python -m json.tool` or `| jq` if available.
>
> **Security:** `/env` can reveal credentials, so these endpoints are for
> non-production only. Remove the `management.endpoints.web.exposure.include`
> line (or restrict it to `health`) before deploying for real.

---

## 7. Stop / clean up

```bash
# stop and remove containers, keep the database data
docker compose -f docker-compose.sites.yml down

# also wipe the database volume (next start re-seeds SITE_A active, SITE_B passive)
docker compose -f docker-compose.sites.yml down -v
```

---

## 8. Rebuild after code changes

```bash
docker compose -f docker-compose.sites.yml up --build -d
```

Only the changed layers rebuild; Maven dependencies stay cached.

---

## 9. How it maps to the source

| Concern | Where |
|---|---|
| Site name per image | `deployment.properties` (`@deployment.site.name@`), filled by the `siteA`/`siteB` Maven profiles in `pom.xml` |
| Scheduler boots in stand-by | `spring.quartz.auto-startup=false` in `application.properties` |
| Start/stand-down decision | `SiteAwareSchedulerWatchdog` (own thread, polls `njm_qrtz_sites`) |
| The test job | `HelloJob` (fires every 10s when active) |
| DB URL for containers | `SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/quartz_demo` (set in the compose file — `localhost` won't reach the DB from inside a container) |
| Schema + seed | `../db/*.sql`, mounted into the DB's `/docker-entrypoint-initdb.d` |

---

## 10. Troubleshooting

| Symptom | Fix |
|---|---|
| `bind: address already in use` on 5433 | Another container owns the port — `docker stop quartz-postgres` (or whatever holds it). |
| Both apps idle, nothing fires | No site is active. Check `SELECT * FROM njm_qrtz_sites;` — exactly one row should have `is_active = true`. |
| App can't connect to DB | The apps use `postgres:5432` over the compose network; confirm all three are on the same compose project and the DB is `healthy` (`docker compose ... ps`). |
| Job fires ~1 interval late after a failover | Expected — the trigger fires on its schedule after `start()`. |
| Tables missing on a reused volume | Init scripts only run on a **fresh** volume. Recreate with `down -v` then `up`. |
