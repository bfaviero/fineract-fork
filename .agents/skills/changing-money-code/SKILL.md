---
name: changing-money-code
description: Rules for Apache Fineract changes that touch money. Use when changing amounts, interest, fees, tax, rounding, currency, payment allocation, journal entries, or the tables and audit fields behind them.
---

# Changing money code

Line numbers refer to release 1.16.1. If a line has moved, search for the name.

**Existing results are the specification.** If a result looks wrong, pin it with a test and raise it as an open question in the PR. Don't fix it as part of another change.

## Before you edit

1. Write a test that pins today's result for the case you are changing.
2. List every rounding step on the path, with its file, line and mode. Put the list in the PR.
3. Find who else calls the code. The tax helpers, for example, are used by both loans and savings.

## Rounding

- Get the mode from `MoneyHelper.getRoundingMode()` or `getMathContext()` (`fineract-core/src/main/java/org/apache/fineract/organisation/monetary/domain/MoneyHelper.java:74`). It is set per tenant and defaults to half-even (`fineract-provider/src/main/resources/application.properties:78`). Don't hard-code a mode.
- If a method receives a `MathContext`, pass it on.
- Creating a `Money` rounds it to the currency's decimal places (`fineract-core/src/main/java/org/apache/fineract/organisation/monetary/domain/Money.java:52`). Keep rates and intermediate values as `BigDecimal`, and create the `Money` at the end.
- For currencies with no decimals and a "multiples of" setting, `Money` rounds twice. The first step uses the tenant's mode even if you passed another `MathContext` (`fineract-core/src/main/java/org/apache/fineract/organisation/monetary/domain/Money.java:154`).
- When you split an amount, check that the parts add up to the total.

## Number types

- Use `Money` or `BigDecimal` in new code. Never use `double` or `float`.
- Some existing code does use `double`. Leave it alone unless the task is to change it, because replacing it can move results:
  - Tax split: `fineract-tax/src/main/java/org/apache/fineract/portfolio/tax/service/TaxUtils.java:43`
  - Instalment amount for cumulative loans: `fineract-loan/src/main/java/org/apache/fineract/portfolio/loanaccount/loanschedule/domain/LoanApplicationTerms.java:1604`
  - Interest by days: `fineract-loan/src/main/java/org/apache/fineract/portfolio/loanaccount/service/LoanBalanceService.java:379`, `fineract-loan/src/main/java/org/apache/fineract/portfolio/loanaccount/loanschedule/domain/AbstractCumulativeLoanScheduleGenerator.java:2857`
- If your organisation requires integer cents, raise the conflict in the PR. This codebase stores `DECIMAL(19, 6)`, and currencies have different numbers of decimals.

## Currency

- Take the currency from the loan or account. Don't assume two decimals; use `currency_digits` (`fineract-core/src/main/java/org/apache/fineract/organisation/monetary/domain/MonetaryCurrency.java:34`).
- `Money` throws if you combine two currencies (`fineract-core/src/main/java/org/apache/fineract/organisation/monetary/domain/Money.java:319`). `BigDecimal` doesn't, so check the currency before you call `getAmount()`.

## Audit and ledger

- Make changes through a command handler, so the request, maker and checker are recorded (`fineract-core/src/main/java/org/apache/fineract/commands/domain/CommandSource.java:85`). Don't call the write service from a new endpoint directly.
- Don't edit or delete a posted transaction. Reverse it (`fineract-loan/src/main/java/org/apache/fineract/portfolio/loanaccount/domain/LoanTransaction.java:536`) and post a new one.
- A manual ledger reversal adds an opposite entry (`fineract-provider/src/main/java/org/apache/fineract/accounting/journalentry/service/JournalEntryWritePlatformServiceImpl.java:347`). Follow that pattern.
- If you add or change a loan transaction type, check both accounting processors: `CashBasedAccountingProcessorForLoan` and `AccrualBasedAccountingProcessorForLoan`.
- New money entities extend `AbstractAuditableWithUTCDateTimeCustom` (`fineract-core/src/main/java/org/apache/fineract/infrastructure/core/domain/AbstractAuditableWithUTCDateTimeCustom.java:50`).

## Database

- Use `DECIMAL(19, 6)` for new amount columns, and add a new changeset. Don't edit one that has shipped.
- Dropping or renaming columns is blocked on critical tables such as `m_loan` and `acc_gl_journal_entry` (`config/liquibase/critical-tables.txt`, `config/liquibase/dangerous-operations.txt`). Check with `scripts/check-liquibase-ddl-safety.sh`.

## Tests to include

Follow the `writing-fineract-tests` skill, and cover:

- [ ] A value exactly halfway between two roundings, such as 0.125 at two decimals
- [ ] A currency with no decimals, and one with three
- [ ] A split that doesn't divide evenly, checking the total
- [ ] A backdated or reversed payment, if allocation changed
- [ ] Debits equal credits, if journal entries changed

## In the PR

State what changes in the numbers, with one before-and-after example. If nothing should change, say so and name the test that proves it. List the rounding steps and any open questions.
