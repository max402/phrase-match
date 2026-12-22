# Web slice acceptance record — reviewed-only browser pass

GH-43 records a real-browser pass of the reviewed-only web slice on Maxim's Mac: the browser companion (`web/`, served by `node web/server.mjs`) against an isolated reviewed-only backend and its own disposable PostgreSQL database. Everything under **Observed browser check** below is observation evidence recorded interactively on 2026-12-22, not harness output; the automated PoC records live in [poc-acceptance.md](poc-acceptance.md).

The fake-provider browser evidence — the recorded evidence of the streamed `preview` path — belongs to poc-manual-client-acceptance and is filed under [Manual acceptance (GH-115) → Observed browser check](poc-acceptance.md#observed-browser-check) in that document. This ticket links to it instead of repeating it, because the reviewed-only mode never emits a preview: its one answer per phrase is the stored reference card or the coverage error.

## Coverage limit

The reviewed-only backend (`PHRASEMATCH_LOOKUP_MODE=reviewed-only`, #34) answers a lookup from an authored reference card alone: the two seeded fixtures of `contract/fixtures/seed/` — `Закручивание гаек` and `копаться в грязном белье` — each a `SeedProvenance` card at revision 1. A miss, a generated card, or a corrected seed all end in the same non-retryable coverage error, `unsupported_phrase` with the pinned message "No reviewed card is available for this phrase." The provider, the generation slots and every history write never run in this mode, so the web slice covers exactly those two cards, and its database stays at zero `lookup_history` rows however many lookups it serves.

## Stack and commands

Run on Maxim's Mac on 2026-12-22 (macOS 27.2.1, arm64; Temurin JDK 21.0.11 on the PATH; Node v24.14.1; Docker 29.9.3-rd with Compose v5.7.0). Build under test: this branch's commit `65a9bef0d63be18789a97582b9e8f7544e887f43`. The machine's unrelated `ssh` tunnel held ports 55432, 55443, 55446 and 5432, so the disposable database took port 55444; the backend took 18081 and the proxy its default 4173.

From the repository root, the exact commands of the pass:

```console
$ (cd backend && ./gradlew bootJar)
$ PHRASEMATCH_DB_PORT=55444 docker compose -p phrasematch-web-43 up -d --wait db
$ PHRASEMATCH_DB_URL=jdbc:postgresql://127.0.0.1:55444/phrasematch \
    PHRASEMATCH_LOOKUP_MODE=reviewed-only \
    PHRASEMATCH_PORT=18081 \
    java -jar backend/build/libs/backend-0.1.0.jar
$ PHRASEMATCH_BASE_URL=http://127.0.0.1:18081 node web/server.mjs
```

The database is its own Compose project (`phrasematch-web-43`), so it owns a volume no other stack shares, and the backend points at it through the isolated `PHRASEMATCH_DB_URL` while `PHRASEMATCH_LOOKUP_MODE=reviewed-only` selects the mode; the proxy reaches the backend only through `PHRASEMATCH_BASE_URL`. The backend answered `GET /health` with `{"status":"ok"}` after 4 one-second probes, and the proxy logged `Phrase Match browser companion serving http://127.0.0.1:4173` / `Forwarding POST /api/v1/lookups to http://127.0.0.1:18081`.

The browser pass drove real Google Chrome over raw CDP: `--headless=new --remote-debugging-port=9333` with a scratch user-data directory, driven from a scratch Node script (Node 24's global `WebSocket`, no npm dependencies) that also owned the backend and proxy lifecycles for the connection-loss step. The script was scratch and was removed; this PR touches only this file.

Cleanup: press Ctrl-C in the terminal running `node web/server.mjs` and in the one running the backend `java -jar`, then, from the repository root:

```console
$ docker compose -p phrasematch-web-43 down -v --remove-orphans
```

## Observed browser check

**Identity and viewport.** Google Chrome 159.0.8154.113 (`--headless=new`), user agent `Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) HeadlessChrome/159.0.0.0 Safari/537.36`, opened against the proxy-served page `http://127.0.0.1:4173/`. Viewport widths recorded from the page itself: the windowed headless window reported `window.innerWidth` 1280 (client width 1280, scroll width 1280), and an explicit 1280×800 emulation override reported `innerWidth` 1280 with scroll width 1280 — no horizontal overflow in either observation. Only the 1280 width was exercised; no narrow or wrapping layout was observed.

Every action below was performed in that browser against the stack above; a `MutationObserver` on the page's `#status` and `#result` surfaces recorded what appeared, and the browser's own network log recorded every request (see the allowlist verification at the end).

- **Example inputs.** Clicking `Закручивание гаек` filled the phrase field with exactly that phrase and focused it; clicking `копаться в грязном белье` did the same for the second seed. Neither click made a request: the network log attributes all six `POST /api/v1/lookups` of the pass to the six submitted lookups below.
- **Keyboard submission, first seed.** With the field focused, Enter submitted through the page's own handler. The status surface went `Looking up…` → `Lookup complete (stored card).` with no provisional surface between. The result rendered the card under the heading `Закручивание гаек` (marked `lang="ru"`) with **German leading `die Daumenschrauben anziehen`** (register "idiomatic, vivid"), then `die Zügel straffer ziehen` (milder) and `Verschärfung` (neutral, noun); **English leading `to tighten the screws`**, then `to crack down` and `to tighten the reins`; both **Warnings** sections rendered — `eine Schraube anziehen` under German and `to screw someone over` under English, each with its note; then Usage notes and `Origin: imagery`.
- **Keyboard submission, second seed.** Same route for `копаться в грязном белье`: `Looking up…` → `Lookup complete (stored card).`, the card under its heading with **German leading `in fremder schmutziger Wäsche wühlen`**, then `im Dreck wühlen` and `in privaten Angelegenheiten schnüffeln`; **English leading `dig into someone's dirty laundry`**, then `to dig up dirt on someone` and `to pry into private affairs`; both Warnings sections rendered — `schmutzige Wäsche in der Öffentlichkeit waschen` under German and the prying-versus-airing warning **`to air one's dirty laundry`** under English, explaining that airing one's dirty laundry means exposing one's own problems and fits a different situation; then Usage notes and `Origin: unknown`.
- **Copying.** A real mouse click on the first variant's `Copy German variant 1` control made the mounted live region announce `Copied to clipboard.`, and `navigator.clipboard.readText()` returned exactly `die Daumenschrauben anziehen`.
- **Uncovered phrase.** Typing `делать из мухи слона` — the fake-only fixture, which reviewed-only does not cover — and submitting with Enter produced `Lookup failed: No reviewed card is available for this phrase. (unsupported_phrase.)` as the last thing in the status region. The failure is non-retryable, so no Retry control appeared; the result surface emptied; and the field kept the phrase, editable and usable for the next submission.
- **Connection loss.** With the backend process stopped, submitting `Закручивание гаек` produced `Lookup failed: The lookup backend at http://127.0.0.1:18081 could not be reached. (backend_unavailable. This can be retried.)` — the proxy's own 502 envelope, never a bare HTTP error — and the page offered the Retry control while the field still held the failed phrase.
- **Explicit manual resubmission.** After relaunching the backend against the same database (`/health` 200 again after 4 probes), clicking Retry submitted the failed phrase once: exactly one new `POST /api/v1/lookups` in the network log, then `Lookup complete (stored card).` with `die Daumenschrauben anziehen` leading again. Nothing replayed automatically. The Look up button was then exercised through the same submission path (`копаться в грязном белье` → `Lookup complete (stored card).`).

**Proxy allowlist.** The page's entire network log for the pass is 15 requests, all to `http://127.0.0.1:4173` and no other origin: the page load plus the seven allowlisted module and style routes (`/styles.css`, `/app.mjs`, `/card.mjs`, `/lookup-client.mjs`, `/sse.mjs`, `/contract-validate.mjs`, `/schemas.gen.mjs`), one `/favicon.ico` that the proxy refuses locally, and the six lookup POSTs. Direct probes against the running proxy confirmed the same boundary: every allowlisted pathname (`/`, `/index.html` and the seven above) answered 200; `/server.mjs`, `/favicon.ico`, `/package.json` and the encoded traversal `/..%2fserver.mjs` all answered the contract's 404 `not_found` without reaching the upstream; `/api/v1/history` answered 404; and `GET /api/v1/lookups` answered 405 — the lookup route accepts POST only.

## Test evidence

Run on the same machine and commit, before the database query below:

- `npm ci --prefix contract`: **exit 0**.
- `npm --prefix contract test`: **exit 0** — `tests 104`, `suites 14`, `pass 104`, `fail 0`.
- `node --test web/*.test.mjs`: **exit 0** — `tests 189`, `suites 44`, `pass 189`, `fail 0`.
- The three focused #34 backend suites, `(cd backend && ./gradlew test --tests 'app.phrasematch.lookup.LookupModeConfigTest' --tests 'app.phrasematch.lookup.LookupServiceTest' --tests 'app.phrasematch.http.LookupControllerTest')`: **exit 0**, `BUILD SUCCESSFUL in 37s` — 59 tests, none failing: `LookupControllerTest` 23 (including its nested `ReviewedOnlyMode` suite's 2), `LookupModeConfigTest` 4, `LookupServiceTest` 32, among them `reviewed-only answers a miss, a generated card, and a corrected seed with the exact coverage error()`.

Database evidence, queried after the whole browser pass and before teardown, through the disposable stack's own container:

```console
$ docker compose -p phrasematch-web-43 exec -T db psql -U phrasematch -d phrasematch \
    -c 'SELECT count(*) AS history_rows FROM lookup_history;' -c 'SELECT count(*) AS card_rows FROM card_documents;'
 history_rows
--------------
            0
(1 row)

 card_rows
-----------
         2
(1 row)
```

Zero `lookup_history` rows after the pass, although the pass made six lookup POSTs, five of which reached the backend: the reviewed-only mode records no history at all, and `card_documents` holds exactly the two seeded reference cards — no generated card and no correction. The preview evidence this slice does not produce is the one filed under [Manual acceptance (GH-115) → Observed browser check](poc-acceptance.md#observed-browser-check).

## Cleanup evidence

After the pass the backend, the proxy and headless Chrome were stopped. `docker compose -p phrasematch-web-43 down -v --remove-orphans` removed the container, its volume and the network, and `docker ps -a`, `docker volume ls` and `docker network ls` filtered on `phrasematch-web-43` were all empty afterwards, with nothing listening on 4173 or 18081.