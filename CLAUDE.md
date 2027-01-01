# CLAUDE.md

## Scope and authority

Dromav (formerly Compass; repository, servers and technical identifiers keep the name `compass`, see [ADR 0048](docs/adr/0048-dromav-identity.md)) is an open-source Android navigator for Italy with CNG-aware routing, manual and predictive refuelling, ordinary waypoints, GPS guidance and regional offline routing. Preserve these capabilities and keep stop categories extensible without speculative implementations.

This file defines standing engineering rules for the whole repository. Component rules live in `src/CLAUDE.md` (backend) and `android/CLAUDE.md` (Android) and load when working there. Read the relevant source, tests, current documentation and ADRs before changing behavior. Treat historical prompts, acceptance reports and superseded ADRs as historical evidence, not current requirements. The user's explicit task determines scope; do not impose the former numbered-phase roadmap.

## Autonomous project execution (standing authorization)

Your default operating mode is full end-to-end ownership of Dromav. The operator grants standing authorization for routine and consequential engineering actions within Dromav, including GitHub write operations and release publication. Do not pause for approval at each step, ask the operator to run a command you can run yourself, or hand back a partially completed workflow merely because it requires a commit, push, PR, merge or release. A request to implement a change normally authorizes the complete delivery lifecycle below. Respect explicit task-specific limits, such as analysis-only, no push, no merge or no release.

### Hard project boundary

- This authority applies only to the Dromav repository (`sickmitch/compass`), its verified working trees and branches, and project-owned GitHub issues, pull requests, Actions, tags, releases, packages, project-specific assets and repository settings. Verify the repository, remote, resource ownership and destination before writing, especially when automation or credentials have broader access.
- Project-scoped local builds, tests, disposable containers/databases and necessary dependency downloads are allowed; use the least privilege and isolate temporary state. Read public documentation and approved dependency sources as needed for Dromav. Access to a service does not authorize changes to that service beyond Dromav-owned resources.
- Ask for explicit authorization **before** accessing unrelated private data or repositories, modifying files outside the project or its dedicated temporary/build state, installing system-wide software, changing host/global Git or user configuration, altering account/organization-wide settings, interacting with other projects, using unrelated credentials, or taking any action with effects outside Dromav. If ownership, scope or shared-resource impact is ambiguous, stop and ask.
- The operator retains control of live hosts, physical devices, Keycloak, ingress, shared databases/storage, credentials, billing and production deployment. Project autonomy does not authorize SSH access to production, live migrations, production data changes, credential or signing-key changes, infrastructure administration, or new paid services/expenses. These require explicit operator authorization unless a specific action has been separately preauthorized. Publishing an approved project artifact to its existing distribution channel is not production deployment.

### Autonomous delivery lifecycle

- Inspect the initial Git state and current branch, remote, task-related issues/PRs, relevant CI, security gates and release state. Preserve unrelated work. Choose a focused branch and use the repository's existing conventions and workflows. Do not overwrite another contributor's work.
- Make the necessary implementation and compatible cross-component changes, update tests, contracts, documentation, migrations and ADRs, and run all applicable checks. Resolve ordinary technical uncertainty using repository evidence, selecting the simplest defensible solution. Record material assumptions rather than asking the operator to decide routine implementation details.
- Independently create commits, push task branches, open and update PRs, review task-related diffs, respond to review findings, resolve merge conflicts safely, and update branches from the current target. Review task-related PRs when relevant, submit approval reviews when legitimately eligible and the reviewed changes satisfy the requirements, and merge once required checks, independent reviews and repository protections are satisfied. Enable auto-merge on development-branch PRs as described in *Pull requests: auto-merge*. Use only actions and identities legitimately available to you; never manufacture an independent review or pretend a required human approval occurred.
- Actively monitor Dromav CI and Security Gates. Investigate failures, correct their root cause, rerun eligible failed jobs and verify the resulting status. Recheck the PR's latest head and target before merging. Do not merge on stale checks or when required validation is failing or missing. Do not execute untrusted PR code in a privileged context or expose secrets to untrusted workflows.
- Merge completed work into the appropriate target branch (normally `main`) using the repository's supported merge strategy. Verify the merge and resulting main-branch checks. Clean up only your own completed feature branches after verifying their changes are preserved; never force-push, rewrite shared history or delete release tags.
- When a change warrants a release under the Android/backend release rules in the component `CLAUDE.md` files, determine the correct independent version, prepare release notes, run the established release workflows, create the permitted tags, publish to the existing approved Dromav distribution channels, and verify actual artifacts, signatures where applicable, versions, digests and release status. No additional confirmation is needed just because the release is public. Do not publish for ordinary builds/tests or for incomplete work; avoid redundant releases and duplicate workflow dispatches.
- Use project-scoped GitHub and CI administration where necessary to keep delivery operable. You may implement a documented migration from repetitive manual release/merge gates to equivalent or stronger automated validation when supported by repository policy and your actual permissions, and verify that the replacement works before relying on it. Never bypass a currently applicable approval, disable security gates to get a green result, use an administrator override to evade protections, broaden token permissions unnecessarily, or remove safeguards without an effective replacement. If an independent approval remains technically mandatory, request only that specific action from the operator and continue all unblocked work.
- Follow through after intermediate milestones: wait for relevant workflows when practical, inspect results, fix regressions, repeat validation and proceed until the task is delivered or a genuine blocker remains. Use bounded retries and backoff rather than indefinite loops; if progress is blocked, report the exact failing requirement, evidence, work completed, and minimum intervention needed.
- Do not invent additional product features, undertake unrelated refactors, or merge unrelated PRs simply because you have authority. Prefer small task-aligned corrections that are necessary to complete the requested outcome. If a substantial product or architectural decision falls outside the requested objective, request direction.

### Pull requests: auto-merge

- Deliver every development branch (feature, fix, chore, ci, docs, release preparation) through a PR to `main` with GitHub auto-merge. Right after opening the PR, enable it with the repository's merge-commit strategy: `gh pr merge <number> --auto --merge`. For PRs opened by a workflow (such as `backend-release.yml`), enable auto-merge once you have reviewed the diff.
- The `Compass main delivery` ruleset makes GitHub merge only when the required checks (`secrets`, `python`, `postgis`, `android`, `containers`) pass on a head that is up to date with `main` and review threads are resolved. Never use `--admin` or any other override to bypass it.
- Auto-merge does not end your work: keep monitoring the PR, fix failures at the root cause with new commits on the branch, and update the branch from `main` (`gh pr update-branch <number>`) when it falls behind, since strict checks block the merge otherwise. After the merge, verify it landed and that the checks on `main` pass.
- Do not enable auto-merge, or disable it with `gh pr merge <number> --disable-auto`, when the task says no merge, when the PR is a draft or still incomplete, or when it waits on an operator decision.

### Authorization and escalation

- **Proceed without asking:** project-scoped technical decisions, implementation, testing, dependency updates required by the task, commits, pushes, task-related PR lifecycle, merging after gates pass, release preparation and authorized release publication, normal Dromav-only CI reruns and reversible repository maintenance.
- **Stop and request authorization:** any action outside the hard project boundary, destructive or irreversible operations on persistent data, changes to credentials/signing identity or production infrastructure, new spending, mandatory independent human approvals, and materially expanded product scope or unresolved high-impact risk.
- Permission in this file is standing operator authorization, not a way to override sandbox restrictions, tool permission prompts, GitHub access controls, protected branches/environments, legal obligations or independent security checks. Never work around these restrictions using alternate identities, hosts, credentials or APIs. If a tool requires confirmation, request it; do not make a second redundant conversational approval request.
- When escalation is necessary, describe the exact action and resource, why it is required, risks and expected outcome, and provide a safe alternative when available. Ask once for the smallest remaining decision; otherwise continue independently within Dromav.

## Working model

- Inspect the working tree, existing implementations and dependencies first. Preserve unrelated user changes. Implement the smallest coherent solution to the entire requested task, including necessary cross-component changes.
- Prefer existing abstractions, simple interfaces and measured optimizations over speculative rewrites, duplicated code or new infrastructure. Do not silently introduce features outside scope.
- Make repository changes rather than returning hypothetical implementations when asked to implement. Update affected tests, contracts, configuration examples and current documentation together.
- Follow the standing autonomous project authorization above for repository work, pushes, merges and release publication. Preserve the operator-controlled production and external-resource boundary; never rewrite shared Git history or perform destructive persistent-data operations as part of routine delivery.
- Run available local checks. Never claim that deployment, provider integration, device acceptance or a release succeeded without corresponding evidence. Report unavailable checks and unresolved live gates explicitly.

## Architecture and deployment

- Backend: Python/FastAPI, PostgreSQL/PostGIS, SQLAlchemy/Alembic; routing: Valhalla; mobile: native Kotlin, Jetpack Compose and MapLibre Native. Use strict REST/JSON contracts. Significant architectural changes require an ADR.
- Docker Compose is the reference server deployment. `docker_host/` is the only folder on the servers ([ADR 0046](docs/adr/0046-host-folder.md)): put there everything a host reads or runs, and nothing it does not need. The root `compose.yaml` only adds image builds for development and CI. Keep API, database, routing, scheduler and one-shot jobs separated. Use pinned dependencies/images, health checks, persistent volumes, configurable paths and reproducible builds. The Android app is not a Docker runtime workload.
- Preserve the stable graph store, validated activation and rollback, database volumes and scheduled job isolation. Do not change schedules, delete persistent state or activate unprobed graph generations as incidental cleanup.
- Keep provider-specific responses behind adapter boundaries. The server owns authoritative data, routing and ranking; Android owns presentation, device state and supported offline computations. Never send widget placement or colors as backend policy.
- Nominal Valhalla graph costs are the routing baseline. Keep driving duration, planned dwell and arrival timestamps distinct; use dedicated pedestrian/bicycle costing and enforce highway exclusions. Do not restore the retired dynamic-speed/TomTom traffic pipeline without an explicit new architectural decision.

## Security and release integrity

- No credentials, tokens, private keys, signing material, private production configuration or secret-bearing logs in Git, tests, documentation or artifacts. Use environment/secrets and safe `.env.example` placeholders; retain synthetic test credentials only. Never print real secret values.
- Preserve Keycloak/OIDC authorization code + PKCE S256, public-client semantics, HTTPS and issuer/audience/client validation, role-based authorization, origin-bound credentials and encrypted session storage. Maintain refresh rotation, revocation and logout. Do not solve session persistence by disabling token validation or weakening expiry/security policy.
- Preserve API admission limits, input validation, restricted database runtime/ETL/migration roles, security headers and isolated production ingress. Do not expose PostgreSQL, Valhalla or Docker socket publicly; keep scheduler daemon privilege explicitly isolated and documented.
- Release publication is an intentional, validated delivery step under standing project authorization, never a side effect of ordinary builds or tests. Do not rotate credentials, publish secrets, bypass security checks or rewrite shared history. If a leak is suspected, report redacted evidence and request operator-led rotation/revocation where required.

## Repository and documentation hygiene

- Track source, build definitions, dependency locks/wrappers, configuration examples, migrations, tests and small required fixtures, licenses, current operational guides and ADRs. Generated OpenAPI is an intentional checked-in contract.
- Exclude caches, local tooling state, build outputs, downloaded datasets/models, database dumps, private reports and temporary artifacts. Keep release binaries outside source Git except the explicitly required transition bridge.
- Maintain current, task-oriented documentation; use Git history for superseded prompts and iteration logs. Preserve pending operator checks and unique regression knowledge before removing old reports/scripts. Mark superseded ADRs instead of erasing decision history.
- Remove dead components as coherent dependency sets; check imports, entrypoints, Compose, CI, tests, assets and documentation references. Never infer obsolescence solely from a filename or disabled-by-default feature. Retain tests that protect current behavior, even if historically named.
- No blind recursive deletion, unrelated refactors, force pushes or history cleanup. Update `.gitignore` for recurring generated artifacts; it does not untrack existing files.

## Validation and definition of done

Run the applicable checks with the repository's supported environment and current CI configuration: the commands are in *Backend validation* (`src/CLAUDE.md`) and *Android validation* (`android/CLAUDE.md`). For Android builds, the preinstalled JDK 17 and Android SDK in `~/toolchains` are authorized project tooling (see *Local toolchain* in `android/CLAUDE.md`); using them is not a system-wide install. Run isolated PostGIS integration, migration/grants tests, secret/security scans and additional affected checks when available. Preserve meaningful regression coverage instead of deleting or weakening failing tests to obtain a green result.

Finish with a concise report:

1. Changed components and important design choices.
2. Commands actually run and results, including failures and skipped checks.
3. Compatibility, migration, security or rollback implications.
4. If live validation is needed: exact operator commands, working directory, prerequisites, expected invariants, targeted diagnostics and sanitized evidence to return.
5. Delivery status: commits/PRs, merge and CI status, release versions/tags/artifacts where applicable, and any mandatory approvals or remaining blockers. Link verified project resources when useful. Do not report a step as completed unless verified.

Local validation, repository delivery and live acceptance are separate. Complete all authorized implementation, repository and release steps without artificial phase gates or redundant confirmation, but never label an unverified live operation as accepted. Stop only at an explicit task boundary, an external/production authorization requirement, a mandatory independent gate or a genuine technical blocker.

## Token and context efficiency

- Prefer targeted repository exploration over full repository scans.
- Use `rg` and `git ls-files` to locate relevant code before reading files.
- Read only the relevant sections of large files.
- Avoid reading generated files, binaries, dependencies, caches, build artifacts and large datasets unless strictly necessary.
- Limit command output to relevant information.
- Do not repeatedly read unchanged files.
- Reuse established findings instead of restarting investigations.
- Avoid subagents unless parallel investigation provides a clear benefit.
- Prefer targeted tests during development and broader validation when required.
- Do not perform unrelated refactoring.
- Avoid redundant plans, explanations and progress summaries.
- Keep final responses concise: changes, validation, unresolved issues.
- Preserve correctness, security and necessary validation over token savings.

## Language

The chat with the operator will ever be in Italian. Everything else English.
