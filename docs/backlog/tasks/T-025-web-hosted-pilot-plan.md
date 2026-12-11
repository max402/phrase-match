# T-025 — Hosted web pilot plan

## Goal

Turn an approved hosted pilot choice into an implementable plan for named testers.

## Context

Depends on T-024 and Maxim's approval of a hosted pilot and its access method. Keep this task deferred for local-only use. [D5](../../plan/decisions-for-maxim.md#d5-web-hosting) · [D6](../../plan/decisions-for-maxim.md#d6-web-authentication)

## Exact scope

- Write `docs/plan/web-hosted-pilot.md` for the one approved target. Specify the HTTPS origin, sign-in boundary, how tester access is granted and revoked, and the private backend and database paths. List the public routes and carry forward reviewed-only lookup.
- Document SSE behavior through the chosen ingress, readiness checks, input and log retention, secret handling, and rollback. Specify how to verify preview flushing with a test fixture, outside the reviewed-only pilot.
- Split provisioning, access and ingress setup, and staging verification into follow-up work that can each be assigned to one worker.

## Out of scope

Account creation, provisioning, deployment, tester onboarding, public registration, sync and live drafting.

## Acceptance criteria

- [ ] The plan identifies a concrete check for each of signed-out access, revoked access, allowed lookup, direct backend reachability, stream flushing and rollback.
- [ ] The planned external surface contains only app assets and lookup after sign-in. History, card writes and model endpoints have no external route.

## How to test

Walk the route and access matrix for signed-out, allowlisted and revoked access. Trace each expected result to a staging verification step and record the commands or browser checks for the worker setting up the pilot.

## Branch name

`task/T-025-web-hosted-pilot-plan`

## Definition of done

- [ ] The plan and its scoped implementation follow-ups match Maxim's recorded hosting and access choices.
- [ ] Commit the task on its branch with message `T-025: plan the approved hosted web pilot`.
