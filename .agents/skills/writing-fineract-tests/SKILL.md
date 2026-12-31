---
name: writing-fineract-tests
description: How to write and run tests in Apache Fineract. Use when adding or changing a unit, integration or Cucumber test, or when a code change here needs test coverage.
---

# Writing Fineract tests

Line numbers refer to release 1.16.1. If a line has moved, search for the name.

## Choose the test type

| You changed | Write |
|---|---|
| A calculation, validator or service method | A JUnit 5 unit test in the same module's `src/test/java` |
| An API contract, or behaviour across the API, database and ledger | An integration test in `integration-tests`, using the Feign client |
| A business scenario that spans several dates or steps | A Cucumber scenario in `fineract-e2e-tests-runner/src/test/resources/features/` |

Start with the unit test. The other two need a running server, and the build does not start one (`fineract-doc/src/docs/en/chapters/testing/integration.adoc:46`).

## Unit tests

- Look for an existing test of the same class and extend it.
- Use JUnit 5 and Mockito (`build.gradle:760`). Compare amounts with AssertJ's `isEqualByComparingTo`, so that `160.00` equals `160.000000` (`fineract-loan/src/test/java/org/apache/fineract/portfolio/loanaccount/service/LoanChargeServiceTaxTest.java:111`).
- Build `BigDecimal` values from strings, not doubles.
- Let exceptions propagate from the test method. Use `assertThrows` only when the exception is what you are testing (`CONTRIBUTING.md:280`).

`MoneyHelper` throws if the tenant's rounding mode isn't set (`fineract-core/src/main/java/org/apache/fineract/organisation/monetary/domain/MoneyHelper.java:78`). Mock it, and close the mock:

```java
private static MockedStatic<MoneyHelper> moneyHelper;

@BeforeAll
static void setUp() {
    moneyHelper = Mockito.mockStatic(MoneyHelper.class);
    moneyHelper.when(MoneyHelper::getRoundingMode).thenReturn(RoundingMode.HALF_EVEN);
    moneyHelper.when(MoneyHelper::getMathContext).thenReturn(new MathContext(12, RoundingMode.HALF_EVEN));
}

@AfterAll
static void tearDown() {
    moneyHelper.close();
}
```

This follows `fineract-progressive-loan/src/test/java/org/apache/fineract/portfolio/loanproduct/calc/ProgressiveEMICalculatorTest.java:101`. Production precision is 19, not 12 (`fineract-core/src/main/java/org/apache/fineract/organisation/monetary/domain/MoneyHelper.java:35`), so use 19 when the last digits matter.

## Integration tests

The rules are in `fineract-doc/src/docs/en/chapters/testing/integration-feign.adoc`. The ones that catch people out:

- Extend `FeignLoanTestBase` or `FeignSavingsTestBase`. Checkstyle rejects REST Assured imports in new files (`config/checkstyle/checkstyle.xml:112`).
- Never add a file to `config/checkstyle/restassured-baseline.xml`. That list only shrinks.
- Wrap calls in `ok(...)` or `fail(...)` from `FeignCalls`.
- If you add a `@BeforeAll`, don't call it `setupHelpers`. That hides the base class method, and the helpers are never set.
- If the generated model lacks a field, add it to the `*ApiResourceSwagger` class. Don't work around it in the test.

## Cucumber

- Step definitions are in `fineract-e2e-tests-core/src/test/java/org/apache/fineract/test/stepdef/`. Reuse them where you can.
- Scenarios carry a `@TestRailId:` tag (`fineract-doc/src/docs/en/chapters/testing/cucumber.adoc:19`). Ask for an ID; don't invent one.
- A filter that matches nothing still exits 0. Check the scenario count.

## Run

```bash
# One class, no server needed
./gradlew :fineract-loan:test --tests '*LoanChargeServiceTaxTest'

# All fast tests
./gradlew test -x :twofactor-tests:test -x :oauth2-tests:test -x :integration-tests:test -x :fineract-e2e-tests-runner:test

# Integration: build the image, start the stack, wait, run one class
./gradlew :fineract-provider:jibDockerBuild -Djib.to.image=fineract -x test -x cucumber
docker compose -f docker-compose-postgresql-test.yml up -d
./gradlew :integration-tests:waitForFineract
./gradlew :integration-tests:test --tests ClientLoanIntegrationTest
```

## Before you finish

- [ ] The new test fails without your change.
- [ ] Gradle ran the test. `UP-TO-DATE` means it was skipped; add `--rerun`.
- [ ] `./gradlew spotlessApply` has been run.
- [ ] Integration or Cucumber tests you touched ran against a live server. If not, say so in the PR.
