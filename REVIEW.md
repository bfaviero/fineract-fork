# Code Review Rules

All pull requests must satisfy the rules below. Items marked [CI] are
enforced by the build; reviewers should still verify intent, not just
green checks.

## 1. Command processing (FSIP-5)
- In features already migrated to the typed command infrastructure
  (`fineract-command`), new write paths must use:
  - request/response DTOs in the feature's `data` package
  - a `Command<Request>` subclass in its `command` package
  - a `CommandHandler<Request, Response>` in its `handler` package
  - a REST resource that injects `CommandDispatcher` and returns
    `dispatcher.dispatch(command).get()`
- Reject new uses of the legacy API in migrated features:
  `NewCommandSourceHandler`, `@CommandType`, `CommandWrapper`,
  `CommandWrapperBuilder`, `PortfolioCommandSourceWritePlatformService`,
  `JsonCommand`, `FromJsonHelper`.
- Business services must take the typed request, never `JsonCommand`.
- See `AGENTS.md` for the full migration guidance.

## 2. Module boundaries [CI]
- A feature module may only depend on `fineract-core`,
  `fineract-command`, and `fineract-querydsl`.
- Cross-feature access must go through core read-contracts/DTOs,
  command/event boundaries, or by-id references — never direct class
  references into another `fineract-*` feature module.
- Enforced by `AllModulesCrossFeatureBoundaryTest`; do not add
  exemptions without an architecture discussion.

## 3. Database changes
- All schema and seed data changes go through Liquibase changelogs
  (see `.agents/skills/fineract-database/SKILL.md`).
- Verify changelog placement, tenant-awareness, and rollback safety.
- No direct DDL in code, migrations, or tests bypassing Liquibase.

## 4. API compatibility [CI]
- REST changes must not break the OpenAPI contract; the build runs
  Swagger-Brake against `config/swagger/fineract-baseline.json`.
- Flag removed/renamed endpoints, changed response shapes, or altered
  required parameters. Breaking changes need explicit sign-off.

## 5. Licensing [CI]
- Every new source file must carry the Apache license header
  (RAT-enforced).

## 6. Financial correctness
- Monetary amounts use `BigDecimal`/`Money` types — never
  `double`/`float`.
- Date handling must respect tenant timezone and the configured date
  format; no `java.util.Date`/default-timezone assumptions in new code.

## 7. Multi-tenancy & security
- New queries and endpoints must respect tenant isolation.
- New endpoints must enforce permissions consistent with the feature's
  existing permission codes.
- Consult `SECURITY.md` for the threat model and known non-findings
  before reporting or accepting security-relevant changes.

## 8. Testing
- New business logic requires tests chosen per
  `.agents/skills/fineract-testing/SKILL.md` (unit vs. integration vs.
  e2e in `integration-tests/` or `fineract-e2e-tests-*`).
- Bug fixes should include a regression test.

## 9. Style & static analysis [CI]
- Code must pass Spotless/Checkstyle/Error Prone. Do not leave
  formatting comments — CI owns style.

## 10. Dependencies
- New dependencies and versions go through the centralized dependency
  management in `buildSrc` (`org.apache.fineract.dependencies.gradle`
  and related files). No ad-hoc versions in module `build.gradle`
  files.
