# Deploying cmpose-app

The app runs as one container behind the server repository's shared nginx and PostgreSQL. This folder holds the parts
that the server repository takes in; nothing shared is edited by hand to add an app.

| File | Goes to (server repository) |
|------|-----------------------------|
| `docker-compose.cmpose-app.yml` | `apps/docker-compose.cmpose-app.yml` |
| `nginx/cmpose-app.conf` | `/etc/nginx/apps/cmpose-app.conf` (the nginx config folder the server repository mounts) |
| `nginx/cmpose-app-limits.conf` | `/etc/nginx/conf.d/cmpose-app-limits.conf` (a folder nginx's `http` block includes) |
| `.env.example` | filled in as `apps/cmpose-app.env` |
| `sql/create-cmpose-app.sql` | copied to the server and run once (step 1), then deleted |
| `Dockerfile` | used by CI only; the image is `ghcr.io/<owner>/cmpose-app` |

The `Dockerfile` pins its base images by digest (`<image>:<tag>@sha256:…`), so a rebuild uses the same bytes until
Dependabot's `docker` updates (configured for `/deploy`) open a pull request that moves the digest.

All values below (`<owner>`, `<domain>`, passwords, project ids) are placeholders.

## Server repository contract

- nginx's main server block contains `include /etc/nginx/apps/*.conf;`. It owns TLS and HSTS.
- nginx's `http` block includes a folder for the apps' request and connection zones, for example
  `include /etc/nginx/conf.d/*.conf;` (the default of the official nginx image).
- The main compose file defines the external networks `proxy` (nginx and the apps) and `db` (PostgreSQL and the
  apps). PostgreSQL is reachable on `db` as host `postgres`.
- App fragments are added with `docker compose -f docker-compose.yml -f apps/docker-compose.<app>.yml …` (paths then
  resolve from the server repository's root), or with `include:` and `project_directory: .` (Compose ≥ 2.20).
- Secrets live in `apps/<app>.env`. The server repository's `.gitignore` covers `apps/*.env`; the real files exist only
  on the server, with a copy in the owner's password manager.
- The top-level `.env` of the server repository sets `IMAGE_OWNER` (the GitHub owner, lower case) and optionally
  `IMAGE_TAG` and `CMPOSE_APP_MEM_LIMIT` (default `512m`).
- `JAVA_OPTS` (default `-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError`): the process exits on
  OutOfMemoryError, so the container's restart policy brings it back; an override must keep that flag.
- The compose file caps the app's logs with Docker's `json-file` driver (`max-size: 10m`, `max-file: 3`), so they
  never use more than about 30 MB of the server's disk.
- The image is `ghcr.io/${IMAGE_OWNER}/cmpose-app:${IMAGE_TAG:-latest}`. CI pushes `:<short sha>`, `:latest` (from
  `develop`) and `:<tag>` (from `v*` tags). If the package is private, log the server in once with
  `docker login ghcr.io` and a read-only (`read:packages`) token.
- `TRUSTED_PROXIES` defaults to Docker's whole private range (`172.16.0.0/12`). Narrow it to nginx alone: give the
  nginx container a fixed address on the `proxy` network (an `ipam` subnet on the network, `ipv4_address` on the
  service) and set `TRUSTED_PROXIES` to that address (`/32`) or to the `proxy` subnet. Otherwise another container
  on the same range could set `X-Forwarded-For` and pick the address the rate limiter counts.

## First deployment

Run from the server repository's root.

1. Create the database and its role, once. Copy the script to the server first (from your machine:
   `scp deploy/sql/create-cmpose-app.sql <server>:`), then on the server type the password into the shell instead of
   the command line or the shell history, and keep it for step 2:

   ```sh
   read -rs CMPOSE_APP_DB_PASSWORD
   export CMPOSE_APP_DB_PASSWORD
   docker exec -i -e CMPOSE_APP_DB_PASSWORD postgres psql -U postgres -f - < create-cmpose-app.sql
   unset CMPOSE_APP_DB_PASSWORD
   rm create-cmpose-app.sql
   ```

   `-e CMPOSE_APP_DB_PASSWORD` without a value hands the variable over from the shell, so the password never appears
   in a process list; the script reads it with `\getenv` (psql 15 or newer, as in the PostgreSQL 15+ images) and stops
   with an error, creating nothing, when it is empty. `postgres` is the PostgreSQL container's name; use yours.
   PostgreSQL must not log statements with their text (`log_statement` other than `ddl` / `all`), or the password
   ends up in its log.

2. Write the secrets: copy `.env.example` to `apps/cmpose-app.env`, fill in `DATABASE_PASSWORD` and
   `FIREBASE_PROJECT_ID` (see the Firebase checklist below), `chmod 600 apps/cmpose-app.env`, and store a copy in the
   password manager.
3. Copy the three files. The location file applies limits whose zones the limits file defines, so nginx needs both:

   ```sh
   cp <template>/deploy/docker-compose.cmpose-app.yml apps/
   cp <template>/deploy/nginx/cmpose-app.conf <nginx apps folder>/
   cp <template>/deploy/nginx/cmpose-app-limits.conf <nginx conf.d folder>/
   ```

4. Start the app and wait for it to become healthy (Flyway migrates the database at startup):

   ```sh
   docker compose -f docker-compose.yml -f apps/docker-compose.cmpose-app.yml pull cmpose-app
   docker compose -f docker-compose.yml -f apps/docker-compose.cmpose-app.yml up -d cmpose-app
   docker compose -f docker-compose.yml -f apps/docker-compose.cmpose-app.yml ps cmpose-app
   ```

5. Load the nginx part:

   ```sh
   docker compose exec nginx nginx -t
   docker compose exec nginx nginx -s reload
   ```

6. Check it from outside: `curl -i https://<domain>/cmpose-app/health` answers `200` with
   `{"status":"ok","version":"<APP_VERSION>"}` and an `X-App-Version` header; `/cmpose-app/ready` answers `200`.

## Updating

Steps 4 and 6. Pin a release with `IMAGE_TAG=<tag or short sha>` in the top-level `.env`; `latest` follows `develop`.

## Rollback

1. Set `IMAGE_TAG` to the previous good tag or short sha (`docker image ls ghcr.io/<owner>/cmpose-app` shows what the
   server has pulled).
2. `docker compose -f docker-compose.yml -f apps/docker-compose.cmpose-app.yml up -d cmpose-app`, then step 6.

Flyway migrations only move forward: an older image refuses to start on a database that a newer image has migrated
(`/ready` stays down). Before a release with a migration, take a database dump
(`docker compose exec -T postgres pg_dump -U postgres -Fc cmpose_app > cmpose_app.dump`); rolling back such a release
means restoring that dump.

## Firebase token verification checklist

- The only setting is `FIREBASE_PROJECT_ID`: Firebase console → Project settings → "Project ID" (for example
  `my-app-1a2b3`). It is not a secret, but it is server specific, so it lives in the `.env`. The app's clients must sign
  in with the same Firebase project.
- No service account key, Admin SDK credential or API key is needed: the server only checks signatures.
- What is checked: `alg` = `RS256` and a `kid` that matches one of Google's public keys; `aud` = `FIREBASE_PROJECT_ID`;
  `iss` = `https://securetoken.google.com/<FIREBASE_PROJECT_ID>`; `exp` in the future and `iat` / `auth_time` in the
  past, with `JWT_CLOCK_SKEW_SECONDS` (default 60) of tolerance; a non-empty `sub`.
- The keys come from
  `https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com` and are cached. A
  `kid` never seen before is looked up there; after a lookup that found nothing, the next unknown `kid` waits a
  minute (it is a `401` until then), so made-up kids cannot use up the fetch budget that real keys need. Each such
  lookup reads Google's whole key set, so a newly published key is learned even during a flood of made-up kids.
- Network: the container needs outgoing HTTPS to `www.googleapis.com` (port 443). If it cannot reach it (or a fetch
  takes more than a few seconds) and holds no cached key, authenticated requests answer `503 AUTH_UNAVAILABLE` instead
  of `401`.
- The server's clock must be synchronised (NTP); a clock off by more than the tolerance rejects valid tokens.
- Revocation: as the server only checks signatures and claims, it does not ask Firebase whether a user still exists or
  is enabled. A token of a user disabled or deleted in Firebase, or a token copied from a device, keeps working until
  its `exp`, at most one hour after it was issued (Firebase sets that lifetime; the server cannot shorten it). To cut a
  user off, disable them in Firebase (Authentication → Users), which stops new tokens, and wait out that hour. Blocking
  a user at once would need a server-side list of blocked Firebase uids checked on every request; the template does
  not ship one.

## Privacy notes

- Account deletion (`DELETE /api/v1/me`) removes the user, their sign-in mappings, their records and their files, for
  good. Only a record that the account was deleted is kept (table `deleted_identities`): a SHA-256 hash of each
  sign-in id (provider and Firebase uid) and the deletion time, no user id, email or name. It stops a token of the
  deleted session from creating a new, empty account (401 `ACCOUNT_DELETED`); a later sign-in removes it. Say so in the
  app's privacy policy.
<!-- cmpose:sharing -->
- Records and files a user added to someone else's space stay in that space after the user deletes their account:
  they belong to the space. Who added them is erased (the uploader becomes empty), so nothing left points at the
  deleted person. Say so in the app's privacy policy.
<!-- /cmpose:sharing -->
- Only an email the sign-in provider marks as verified is stored and shown; an unverified one is never kept.
<!-- cmpose:sharing -->
- By default only a space's owners see the other members' verified emails in its members list (the others get
  `null`; each member still sees their own). `MEMBER_EMAILS_VISIBLE_TO=members` shows them to every member of the
  space. Say in the app's privacy policy who sees a member's email.
<!-- /cmpose:sharing -->
- An unexpected error (500) is logged with its exception classes and stack frames, never their messages, which may
  quote personal data. An `ErrorReporter` passed in `AppDeps` (Sentry, OpenTelemetry) gets the whole exception: it
  must scrub the messages before sending them anywhere, and the privacy policy must name that service.

## App Links and Universal Links

Https links that open the app (once it sets `APP_LINK_HOST`) need two files on that domain, served by the server
repository's nginx. The app's README ("App Links and Universal Links") says what goes in them.
Put them in `/srv/app-links/.well-known/` in a folder the nginx container mounts read-only, and add to the domain's
server block:

```nginx
location = /.well-known/assetlinks.json {
    root /srv/app-links;
    default_type application/json;
}
location = /.well-known/apple-app-site-association {
    root /srv/app-links;
    default_type application/json;
}
```

Both must answer `200` over https on the exact host, with no redirect; Android and iOS do not follow one. Check with
`curl -sI https://<domain>/.well-known/apple-app-site-association` (`content-type: application/json`).

## Quotas

- A write that would pass a quota is refused with `409 QUOTA_EXCEEDED`, whose body names the quota (`quota`); the
  limit itself is not sent. `0` turns a quota off. Lowering one deletes nothing: only new writes are refused.
- `MAX_STORAGE_BYTES_PER_USER` (default 104857600, 100 MB) caps the total size of a user's files (`quota`: `storage`).
- `MAX_FILES_PER_USER` (default 10000) caps how many files a user has (`quota`: `files`).
<!-- cmpose:sample -->
- The sample feature's items have a count quota too (default 10000, `quota`: `items`); `.env.example` names it.
<!-- /cmpose:sample -->

## Orphan files

A file whose row is gone but which is still on disk (a delete that failed after the rows went, a crash between
writing an upload and adding its row) is removed by the orphan sweep: every `ORPHAN_SWEEP_INTERVAL_MINUTES` (default
60, the first one an interval after the start; `0` turns it off) it removes the stored files that no row points at
and that were written at least `ORPHAN_SWEEP_MIN_AGE_MINUTES` ago (default 60; an upload adds its row right after
writing its file, so a younger file may be one in progress). It logs counts only. Files in `FILES_DIR` that the server
did not name (anything but its random names) and folders are left alone.

The sweep trusts the database: a file without a row there is removed. So `FILES_DIR` (the files volume) must belong
to this app's database alone, never shared with another app or another database. Set
`ORPHAN_SWEEP_INTERVAL_MINUTES=0` before restoring a dump or pointing the app at another database, and set it back
once the rows are in place. As a guard against such a mistake, a sweep removes nothing and logs a warning
(`Orphan file sweep skipped: …; is FILES_DIR this database's?`) when the `files` table has no rows at all, or when more
than 100 of the files it checked, and more than half of them, have no row. Real orphans are a few failed deletions.

<!-- cmpose:sharing -->
## Sharing

- `INVITE_TTL_DAYS` (default 7) is how long an invite token stays valid.
- Quotas: a file counts against the owner of its space, also when an editor uploaded it. `MAX_SPACES_PER_USER`
  (default 20) caps the spaces a user owns besides the personal one (`spaces`), `MAX_MEMBERS_PER_SPACE` (default 50)
  the members of a space, owner included, checked when an invite is accepted (`members`), and
  `MAX_PENDING_INVITES_PER_SPACE` (default 20) the valid invites of a space (`invites`).
<!-- cmpose:sample -->
- `MAX_ITEMS_PER_SPACE` (default 10000) caps the sample feature's items in one space, whoever adds them (`items`).
<!-- /cmpose:sample -->
- `MEMBER_EMAILS_VISIBLE_TO` (default `owners`) is who sees other members' emails in a members list: `members` (every
  member) or `owners` (the space's owners; the others get `null` in place of other members' emails). Each member
  always sees their own. A server-wide setting rather than one per space: who sees an email is a privacy policy
  statement, made once for the app.
<!-- /cmpose:sharing -->
