# phrase-match backend

The local PoC backend: the loopback HTTP API of `docs/plan/poc-plan.md` (§4's
contract, §5's lookup flow), one Spring Boot service over PostgreSQL.

## Running

- `docker compose up --wait db` from the repository root starts the local
  PostgreSQL (loopback `127.0.0.1:55432`, credentials matching
  `src/main/resources/application.yml`).
- `./gradlew bootRun` starts the API on `127.0.0.1:8080`.
- `./gradlew test` runs the suites; the integration suites start their own
  PostgreSQL through Testcontainers.

## Database

Every card and lookup history row lives in one local PostgreSQL database. The
compose service in `compose.yaml` provides it; `PHRASEMATCH_DB_URL` overrides
the JDBC URL (default
`jdbc:postgresql://127.0.0.1:55432/phrasematch`), and `PHRASEMATCH_DB_PORT`
moves the compose service's published port. Flyway migrates the schema at
startup (`src/main/resources/db/migration`), so every start either migrates a
blank database or finds its schema current.

### The web slice's separate database

The browser companion slice runs this same backend in reviewed-only mode
(`PHRASEMATCH_LOOKUP_MODE=reviewed-only`, #34): a lookup is answered only
from an authored reference card, and a miss, a generated card, or a corrected
seed ends in the coverage error, so the web slice can be used with clear
coverage limits and never invokes the provider.

Run that backend against its own database, separate from the one the native
PoC clients use — poc-plan §2's "one local workspace per backend/database".
From the repository root, start the web database:

```sh
PHRASEMATCH_DB_PORT=55433 docker compose -p phrasematch-web up -d --wait db
```

The distinct Compose project gives the web database its own volume. Set
`PHRASEMATCH_DB_URL=jdbc:postgresql://127.0.0.1:55433/phrasematch` for the
reviewed-only backend.
