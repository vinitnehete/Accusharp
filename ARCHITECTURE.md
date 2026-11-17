# Accusharp HRMS - Architecture & Design

How the system is built and why. For day-to-day operation see [README.md](README.md).
For the whole system on one page, with diagrams, see
[SYSTEM_OVERVIEW.md](../SYSTEM_OVERVIEW.md); for open gaps see
[Fable-Finding.md](../Fable-Finding.md).
For the attendance engine in full - every rule, the punch windows, generation,
corrections and locking - see **[Attendance.md](Attendance.md)**; this file only
summarises it.

- **Stack**: Java 21, Spring Boot 4.1.0 (Web, Data JPA, Validation), PostgreSQL, Lombok
- **Package root**: `com.accusharp.hrms`
- **Database**: PostgreSQL database `alsama`, Hibernate `ddl-auto=update`

## Layering

```
Controller  ->  Service  ->  Repository  ->  PostgreSQL
   (REST)      (business      (Spring
               + calculation)  Data JPA)
```

Controllers bind and delegate; no business logic. Calculation lives in small
single-purpose services rather than inside the CRUD services, so a rule can be
changed and tested in one place.

```
config/       SecurityConfig (filter chain, CORS, password encoder), PermissionSeeder, startup seeding
controller/   REST endpoints
dto/          validated request payloads and response records
entity/       JPA entities
enums/        domain enums that carry rules, not just labels
exception/    ApiError + GlobalExceptionHandler
mapper/       entity -> response flattening
repository/   Spring Data JPA
security/     JwtService, RefreshTokenService, JwtAuthenticationFilter, UserPrincipal,
              CustomUserDetailsService, TenantContext, PermissionRegistry,
              AuthorizationService, RestAuthenticationEntryPoint, RestAccessDeniedHandler -
              see SECURITY.md, this package is the whole auth/authz/multi-tenancy story
service/
  calculation/  SalaryCalculationService, DeductionCalculationService,
                AttendanceCalculationService, LopCalculationService
  attendance/   AttendanceService
  contractor/   ContractorService, ContractorEmployeeService, ContractorAttendanceService -
                labour contractors and the workforce they deploy. Holds no attendance logic
                of its own; it resolves a population and hands it to AttendanceService
  shift/        ShiftService, ShiftSchedulingService
  leave/        LeaveService, LeaveBalanceService, LeaveCalculationService
  payroll/      PayrollService, SalarySlipService
  report/       ReportService, DashboardService, ContractorAttendanceReportService
util/         AmountInWords, TemporaryPasswordGenerator,
              EmployeeCsvParser, ShiftAssignmentCsvParser, PayrollCsvParser (CSV -> request DTO,
              one independently-failable row at a time - see "Bulk / CSV mutation endpoints" below),
              EmployeeCredentialsCsvWriter (bulk-import's created employees -> a downloadable
              userId/employeeCode/employeeName/temporaryPassword sheet, see SECURITY.md)
```

Every failure returns one shape (`ApiError`: `timestamp`, `status`, `error`,
`message`, `path`) from a single `@RestControllerAdvice`.

## Business flow

```
Company -> Department -> Designation -> Employee -> Supervisor mapping
   -> Shift scheduling -> Biometric punches -> Attendance generated
   -> HR corrections -> Leave approval -> LOP -> Payroll -> Salary slip -> Reports

Company -> Contractor -> Contractor's worker -> our Supervisor mapping
   -> Shift scheduling -> Biometric punches -> Attendance generated
   -> Contractor attendance report -> (the contractor runs their own payroll)
```

The second flow rejoins the first at "Shift scheduling" and leaves it before
"Payroll" - see [Labour contractors](#labour-contractors) below.

## Domain model

| Entity | Table | Notes |
|---|---|---|
| `Company` | `company` | The tenant. Every company-scoped entity below resolves back to one, directly or via its owning `Employee`. Also holds what the company subscribes to: `modules` (its optional services, null = all) and `subscriptionStart`/`subscriptionEnd` (null = no limit) - see "Security &amp; multi-tenancy" below |
| `CompanyLogo` | `company_logo` | The company's own logo, keyed by the company's id and kept out of the `company` row so that row stays small. One per company |
| `Department`, `Designation`, `Category`, `Shift` | `department`, `designation`, `category`, `shift` | One row per company, plus rows with `company = null` - a shared, read-only-to-companies catalog (the seeded defaults). Unique on `(company_id, code)`, not code alone - see [SECURITY.md](SECURITY.md) Phase 6. `Category` is the employee grade (Worker, Supervisor, Manager, Director, ...) - a company may define as many as it needs via `/api/categories`, same as `Department`/`Designation` |
| `Employee` | `employee` | Business key `userId` (also the device user id); self-referencing `supervisor`; one of two principal types (see Security below). `category`, `gender`, `uanNo`, `esicIpNo`, `bankAccountNo` and `bankIfscNo` are all optional. A non-null `contractor` makes the row a labour contractor's worker rather than the company's own employee - see "Labour contractors" below |
| `Contractor` | `contractor` | A labour contractor engaged by one company. Unlike the masters above there is no shared `company = null` catalog - a contractor is a commercial relationship, not a reference row. One company routinely engages several |
| `PlatformUser` | `platform_user` | The other principal type - platform-level accounts (company onboarding etc.), not tied to any company |
| `RefreshToken` | `refresh_token` | Opaque, hashed at rest, single-use with rotation - never a JWT itself |
| `Permission`, `RolePermission` | `permission`, `role_permission` | The data-driven grant table every `@PreAuthorize` check resolves against - see Security below |
| `AuditLog` | `audit_log` | Flat, scalar-only (no JPA relations, by design) - who did what, when, success or failure |
| `CustomRole`, `CustomRolePermission`, `EmployeeCustomRole` | `custom_role`, `custom_role_permission`, `employee_custom_role` | Company-defined roles (Phase 10) - a named bundle of permissions assignable to any number of employees, additive on top of their fixed `Role` |
| `ShiftSchedule` | `emp_attendance_shift` | One shift per employee per day (unique constraint) |
| `DeviceLog` | `device_logs` | Raw punches, written by the eSSL device. **Read-only here** |
| `DailyAttendance` | `emp_daily_attendance` | The reviewed attendance day payroll is paid from. Generated from punches, correctable by HR |
| `Holiday` | `holiday` | Company calendar; optional holidays stay working days |
| `LeaveRequest`, `LeaveBalance` | `leave_request`, `leave_balance` | Balance is always quota minus used |
| `MonthlyAttendanceSummary` | `emp_monthly_attendance_summary` | Cached rollup of the stored days |
| `SalaryRule` | `salary_rule` | One row per company holding every percentage and slab, plus one `company = null` global default a company falls back to until it customizes its own - see [SECURITY.md](SECURITY.md) |
| `SalaryRevision` | `salary_revision` | Append-only history of one employee's gross-salary changes (hike/promotion/correction) - see "Salary revision history" below |
| `EmploymentType` | `employment_type` | The payroll behaviour a population is paid by - pay basis, payable-days cap, whether LOP applies, which overtime formula. One row per company plus a shared catalog. `Employee.employmentType` is nullable: null falls back to the legacy `EmployeeStatus` semantics |
| `AttendancePolicyRule` | `attendance_policy_rule` | Per-population attendance policy, append-only and effective-dated - see "Attendance policy" above |
| `Payroll` | `payroll` | Immutable snapshot per employee/month/year/revision |
| `EmployeeRecovery` | `employee_recovery` | Loan, advance, fine or other principal, installment, start period and outstanding balance |
| `RecoveryTransaction` | `recovery_transaction` | Append-only issues, repayments, reversals, waivers and adjustments linked to the recovery and, for payroll repayments, its payroll revision |

### Salary structure

Derived on every employee write from the current `SalaryRule`, so it can never
drift from configuration. `grossSalaryWage` is never accepted from the API -
it is always the sum of the six components below, computed server-side.
`basicDA`, `hra`, `conveyanceAllowance` and `educationAllowance` are the same
way by default, but may be supplied directly on create (single or bulk CSV) -
see "Structure override at creation" below.

```
basicDA              = max(grossSalary x basicDaPercent, basicDaMinimumThreshold)
hra                  = basicDA x hraPercent              (default 40%)
conveyanceAllowance  = basicDA x conveyancePercent       (default 10%)
educationAllowance   = basicDA x educationPercent        (default 10%)
grossSalaryWage      = sum of all of the above + medical + other
```

`basicDaMinimumThreshold` is the government-notified minimum wage for
Basic+DA (default 50% of gross). It changes on its own schedule, independent
of the percentage, so it is a separate `SalaryRule` field rather than folded
into `basicDaPercent`. Zero (the default) disables the floor entirely -
existing companies are unaffected until they set one. Because HRA,
conveyance and education all derive from `basicDA`, they rise with it
whenever the threshold wins, exactly as if the percentage itself had
produced that higher figure.

#### Manual override and regeneration

`Employee.salaryStructureOverridden` is the escape hatch for the real-world
case a fixed formula never quite covers - a payslip that needs to differ from
what the percentages derive. `PUT /api/employees/{id}/salary-structure` sets
`basicDA`/`hra`/`conveyanceAllowance`/`educationAllowance` by hand and flips
the flag on; `SalaryCalculationService.applyCalculatedFields` then skips
re-deriving those four fields on every later employee write (a plain update,
or a rule change), leaving them exactly as set - only `grossSalaryWage` keeps
refreshing, since medical/other allowance can still change underneath it.

The override request also accepts optional `medicalAllowance`,
`otherAllowance` and `pfBasic`; a supplied non-negative amount updates that
fixed input, omitted or `null` leaves it as it is, and `0` clears it.
`SalaryStructureRevision` and the audit detail record their before/after
values. The PF-basic history columns are nullable for records written before
PF basic was included. PF basic remains outside the gross-wage sum.

Because the derivation is skipped rather than never run, a `SalaryRule`
change is picked up automatically by every employee **not** overridden the
next time each is saved - but nothing pushes that recompute out on its own,
so a rule edit alone does not touch existing employees. Two endpoints force
it:

- `POST /api/employees/{id}/salary-structure/regenerate` - clears the
  override (if any) and recomputes one employee from their current gross
  salary and the company's current rule.
- `POST /api/employees/salary-structure/regenerate-all` - the same, for
  every active employee of the caller's company at once (the practical
  response to a rule change). Employees currently overridden are skipped -
  a bulk, rule-driven refresh silently discarding a deliberate per-employee
  override would be a surprise, not a fix.

Payroll itself needs no separate refresh: `PayrollService.build()` always
reads `basicDA`/`hra`/etc. straight off the `Employee` row at generate/
regenerate time, so once the employee's structure is corrected, the next
`POST /api/payroll/regenerate` for that period picks it up.

#### Structure override at creation

`PUT /api/employees/{id}/salary-structure` (above) is a two-step flow: create
with a derived structure, then override it afterward. A company onboarding
employees from an existing payroll system already knows the exact,
government-compliant breakup for each person and should not have to do
either step - `EmployeeRequest` (and `EmployeeCsvParser`'s CSV rows) accept
the same four fields directly on create. `EmployeeService.applyStructureOverride`
is the single choke point both the single-create and bulk-CSV-import
endpoints share: all four fields present sets them verbatim and flips
`salaryStructureOverridden`, all four absent leaves derivation exactly as
before, and anything in between - a structure that is part typed, part
rule-derived - is rejected outright, since it was never a real "fixed
structure" the caller could have intended. For bulk CSV import this rejection
is per-row, same as every other CSV validation failure: one bad row never
costs the rest of the file.

#### Salary revision history

Nothing previously recorded *why* or *when* an employee's `grossSalary`
changed - a plain `PUT /api/employees/{id}` just overwrote it, same as any
other field, with no trace of the old value. `SalaryRevision` (table
`salary_revision`) is the append-only audit trail for that, written by
`POST /api/employees/{id}/salary-revision`: `previousGrossSalary`,
`newGrossSalary`, a computed `hikePercent`, `effectiveDate`, `reason`
(`ANNUAL_INCREMENT`/`PROMOTION`/`MARKET_CORRECTION`/`OTHER`) and who applied
it. Like `AuditLog`, it stores `employeeId` as a plain scalar rather than a
JPA relation - a history record is a snapshot of what happened, not a live
view of current employee state (see `AuditLog`'s own Javadoc and
[SECURITY.md](SECURITY.md)).

The endpoint updates `grossSalary` and then runs the exact same
`SalaryCalculationService.applyCalculatedFields` re-derivation as any other
employee write - which means the same override interaction applies: an
employee with `salaryStructureOverridden = true` will not have `basicDA`/
`hra`/etc. move just because `grossSalary` did (derivation is skipped
entirely while overridden, per "Manual override and regeneration" above), so
`reviseSalary` requires the four replacement structure values in the same
request whenever the employee is currently overridden, rather than silently
leaving them stale. `GET /api/employees/{id}/salary-revisions` returns the
full history, newest `effectiveDate` first - the same self-service-scoped
visibility rule as the rest of the employee API (self, direct supervisor, or
HR/ADMIN).

This is a different gap from the "effective-dated salary rule versions" item
in **Not implemented** below - that would be a company's `SalaryRule`
percentages changing over time; `SalaryRevision` is one employee's actual pay
changing over time. Both are real, unrelated gaps.

## How the calculations work

### Attendance

The roster is the source of expectation. For each scheduled day the engine takes
the punch window, pulls the punches inside it and derives first in, last out,
working hours, break, late minutes, early exit, overtime and invalid punches. A
day with no roster row has no shift to derive any of that from, so it is stored
blank and `ABSENT` - visible and correctable, rather than missing from a month
payroll then pays in full (`includeUnrostered`, on by default; see
[Attendance.md](Attendance.md) section 3.1).

- **Night shifts.** A shift whose end time is not after its start time crosses
  midnight, so its window ends on the following calendar day - but the day still
  belongs to the shift's *start* date. This is handled once, in
  `AttendanceCalculationService`, so no caller has to think about midnight.
- **Punch window.** Asymmetric on purpose: it opens `entryWindowBufferMinutes`
  before the start (people badge in early, 60 by default) and closes
  `overtimeWindowMinutes` after the scheduled end (default 4 hours). A
  symmetric buffer would make a long overtime day look like a missing exit
  punch, so the closing side is configurable per shift and sized for real
  overtime.
- **Windows are exclusive.** A night shift's window crosses midnight and, with
  an overtime window on top, can reach into the hours the *next* scheduled day
  is already collecting for. A day's window is therefore truncated where the
  next scheduled day's window opens, so a punch is only ever counted by one day
  - otherwise a night shift swallows the next morning's entry as its own exit
  and both days claim it. It only ever shrinks: where shifts do not overlap the
  full overtime window survives, and consecutive night shifts never collide.
  The roster is read one day either side of the requested range, which is what
  makes the last night shift of a month hand over correctly to the next month.
- **Break.** Only the first and last punch of a day decide it; anything in
  between is ignored, and the unpaid break is always the shift's configured
  `breakMinutes`. Measuring the break from middle pairs was unsafe - the device
  has no in/out flag, so a reader firing twice on one badge was indistinguishable
  from a real mid-shift exit, and turned a full day into loss of pay.
- **Day value.** `fullDayThresholdPercent` of the shift earns a full day (75%
  by default), `halfDayThresholdPercent` earns a half day (40% by default),
  below that is absent. One lone punch is an invalid punch (a device error),
  not an absence.
- **Holidays, weekly offs and approved leave** are layered on top, so *absent*
  only ever means "expected to work and did not".

All three configurable numbers above - `entryWindowBufferMinutes`,
`fullDayThresholdPercent`, `halfDayThresholdPercent` - live on
`AttendanceRule`, resolved in `AttendanceService` and passed into
`AttendanceCalculationService` alongside the `Shift`. It follows the exact
per-company + global-default pattern `SalaryRule` and `Holiday` already use
(see "Bulk / CSV mutation endpoints" below and `SalaryRuleService`'s
Javadoc) - everything else attendance calculation used to hardcode
identically for every company (shift timings, grace period, break minutes,
overtime window, weekly-offs, holidays) was already per-company via `Shift`
and `Holiday`; these three were the only genuinely global constants left.

### Attendance policy: per-population rules

The three `AttendanceRule` numbers above are company-wide. Real companies hold
different populations to different standards, so policy is also configurable
**per employee population** on top of them - by category, department,
designation, employment type, or an individual employee.

A rule is an `enum RuleType` plus a small typed, bean-validated parameter set,
never a formula in a column: attendance policy decides salary, and an eval-able
string cannot be tested, migrated, or explained to an employee disputing a
deduction. Adding a rule type is a code change; adding a rule is a form.

```
AttendancePolicyRule  (append-only, versioned, effective-dated)
        |
        v
AttendancePolicyResolver     most specific scope wins, version in force on the ATTENDANCE DATE
        |
        +--> DayPolicyEvaluator     inside AttendanceCalculationService.calculateDay
        |                           (pure per-day: MISSING_PUNCH, SHORT_HOURS,
        |                            LATE_ARRIVAL, DAY_OFF_WORK, OVERTIME)
        |
        +--> MonthPolicyEvaluator   inside AttendanceService.aggregate
                                    (stateful replay: EARLY_EXIT_BUDGET,
                                     LATE_MARK_ACCUMULATION)
```

Three things about this are load-bearing:

- **Day and month scope are genuinely different.** A day rule is a pure function
  of one day and runs during generation. A month rule - a budget spent day by
  day, an Nth-occurrence counter - cannot: regenerating day 12 alone would spend
  budget the rest of the month already spent. Month rules are therefore a replay
  over the month's stored days in date order, from a zero accumulator, at
  summary-rebuild time. Recomputed from scratch, never incremented.
- **Day rules live inside `calculateDay`, not in its caller.** `correctDay` runs
  hand-supplied punches back through the same method, so putting policy in the
  caller would create exactly the second code path that "a hand-fixed day cannot
  obey different rules" rules out.
- **Versions succeed rather than overlap.** There is no `effectiveTo`. A version
  runs until the next version's `effectiveFrom`, which makes overlap
  structurally impossible and lets `uk_policy_rule_effective` actually enforce
  "two rules of the same type never both apply" - a from/to model cannot be
  enforced by an ordinary unique index. Ending a rule appends a disabled version.

Resolution is `EMPLOYEE > DESIGNATION > CATEGORY > DEPARTMENT > EMPLOYMENT_TYPE
> COMPANY > GLOBAL`, most specific winning outright rather than merging. A
disabled rule is an answer, not an absence: it stops a broader scope taking over,
which is what an opt-out has to mean.

Every applied rule leaves a trace - `attendance_policy_application` per day,
`attendance_policy_outcome` per month - carrying the rule, its version, its
scope, the before and after, and a rendered sentence. Stored, not derived on
read, for the same reason `Payroll` snapshots rule percentages: the rule will
have been superseded by the time anyone asks.

`attendance_policy_rule` ships empty and the `GLOBAL` scope is seeded with
nothing, so a company that configures nothing produces byte-identical output to
what it produced before the engine existed. `POST /api/attendance-policy/preview`
re-evaluates a real past month under a proposed rule set and returns the diff -
days changed, LOP delta, overtime delta - without writing anything. Full design
in [docs/design/attendance-policy-engine.md](docs/design/attendance-policy-engine.md).

### Attendance is generated, then reviewed

Attendance is a stored artifact, not a view that re-derives itself:

```
generate(month)  ->  one DailyAttendance row per rostered day    (GENERATED)
correct(day)     ->  HR fixes what the device got wrong          (MANUAL)
payroll          ->  reads the stored rows and freezes them      (locked)
```

Devices miss punches. When they do, the day reads as an invalid punch and
silently becomes loss of pay, so HR must be able to correct it - either by
supplying the punch times the device missed, or by declaring the day outright
when no punch exists at all. Corrected times are run back through
`AttendanceCalculationService`, the identical path a device punch takes, so a
hand-fixed day can never obey different rules from a machine-read one.

Two rules make corrections stick, and both are load-bearing:

- **A regeneration preserves `MANUAL` rows** unless `overwriteManual` is set, so
  a rerun picks up late-arriving punches without discarding HR's work.
- **A read never writes.** Before this, both a monthly GET and payroll itself
  recomputed from raw punches, so any correction was destroyed by the next
  request that happened to touch the month.

`recordStatus` (GENERATED / MANUAL) and `locked` are deliberately separate
fields: locking a day must not erase the fact that a human corrected it, which
is exactly the question asked when a salary is disputed months later.

Generating payroll locks the month, keeping an already-paid period
reproducible. Correcting it afterwards means unlock, fix, regenerate - which
supersedes the old revision rather than editing it.

Monthly summaries remain a cache, but now of the stored days rather than of raw
punches, so LOP and payroll inherit corrections automatically.

### Employees who do not punch

Attendance is derived from punches, so an employee who is not on the biometric
device at all derives as `ABSENT` on every rostered working day - a full month
of loss of pay for the most senior people in the company. The calculation is
not wrong; it is being asked a question it has no evidence for.

`Employee.attendanceExempt` answers it differently. Generation and previews read that
employee's day straight off the roster - approved leave, holiday, weekly off,
or otherwise present for the shift's own hours - with no overtime and no
late/early-exit minutes, because there is no clock-in to measure them against.
The precedence is deliberately identical to the punch path's, so approved
unpaid leave still contributes LOP; paid leave continues to offset it. Rows are written
`GENERATED`, so they recompute freely and a hand correction still overrides
them.

A standing flag rather than a monthly upload because "does not punch" is a
property of the person, not a recurring event - a process that pays correctly
only when somebody remembers to upload a sheet will eventually not. The bulk
upload (`POST /api/attendance/bulk-upload`) exists for the exceptions on top:
a day one of them was genuinely absent, or any stretch a device outage left
without punches for anyone. It is the batched form of a correction's
forced-status mode, takes a date range so a whole month is one row, and
reports every day it declined to write - locked, already on approved leave, a
non-working day, or unrostered - rather than dropping them. See
[`Attendance.md`](Attendance.md) §3.1 and §6.1. Before applying the range,
the upload generates each affected month once through the existing pipeline,
preserving manual and locked rows. This retains approved unpaid leave in the
complete baseline instead of accidentally omitting it from payroll's denominator.
Default roster resolution and month policies are reused, and traces for days
replaced by the upload are cleared. `NOT_TRACKED` work-policy populations remain
outside this workflow; use their fixed-monthly payroll mode.

### Loss of pay

Never entered by hand:

```
LOP days = working days - present days - approved paid leave
```

Month-scoped attendance policy rules add to this, and the summary keeps the two
apart: `lop_days` is the total payroll reads, `policy_lop_days` beside it is the
share somebody configured. The total is clamped to the working days, so policy
can never make an employee owe more days than they were expected to work.

Working days already exclude weekly offs and mandatory holidays, so those can
never become LOP. The specification's worked example - 26 working days, 23
attended, 2 days approved leave, 1 day LOP - is covered by
[`PayrollFlowIntegrationTest`](src/test/java/com/accusharp/hrms/PayrollFlowIntegrationTest.java).

### Payroll

Payroll is the final aggregation layer. It consumes employee master data,
attendance, leave, the holiday calendar, the shift roster and the salary rules,
and writes one record per employee per period.

Two payment models:

| | `DAY_WISE` | `PERMANENT` / `CONTRACT` / `INTERN` |
|---|---|---|
| Proration base | fixed payable days (26 by default) | the month's working days |
| Payable days | present days alone, capped at the base | working days minus LOP |
| LOP | not applicable - attendance *is* the pay | derived as above |

For `DAY_WISE`, approved paid leave earns no share of `earn<component>` -
`payableDays` is `presentDays` capped at `dayWiseDaysInMonth`, full stop. Leave
still earns its own overtime credit (below), just not a share of the fixed
salary structure.

```
earn<component>  = component x payableDays / prorationBase
totalEarnings    = sum of earnings + bonus + incentive + overtime
totalDeduction   = PF + ESIC + PT + MLWF + TDS + canteen
                   + advance + loan + fine + other deduction
netSalary        = totalEarnings - totalDeduction
```

- **PF** is deducted on the *prorated* basic (`earnPf`), not the full one. The
  full-month `pf` figure is reported for information only.
- **ESIC** applies only while the earned `basicDA` (not the full earned gross)
  stays at or under the configured wage ceiling; above it, both the ceiling
  test and the deduction percentage are zero.
- **Professional tax** follows the two-step slab in `SalaryRule`.
- **MLWF** (Labour Welfare Fund) is a single flat `SalaryRule.mlwfAmount`,
  deducted from the employee only in the June and December payroll runs
  (`Payroll.month == 6 || 12`) - zero every other month. Revised whenever the
  state notifies a new figure, same as every other `SalaryRule` field.
- **LOP deduction** is reported on the slip for transparency but is *not* added
  to the deduction total - the earnings were already prorated down by the same
  days, so adding it would deduct twice.
- **Overtime** is paid only to `overtimeEligible` employees, and the hours it's
  paid on depend on the same two payment models above: `PERMANENT`/`CONTRACT`/
  `INTERN` use the attendance engine's daily-summed value (each day measured
  against that day's own shift length). `DAY_WISE` has no fixed daily shift to
  measure against, so its overtime is two parts added together:
  `max(0, totalHours - min(presentDays, dayWiseDaysInMonth) x standardHoursPerDay)`
  (worked hours past a present-days baseline, itself capped at one standard
  month so a worker present every single day - no weekly off at all - isn't
  measured against more than 26 days) **plus** `paidLeaveDays x
  standardHoursPerDay` added on top unconditionally - approved paid leave
  always contributes its own overtime hours, never silently absorbed by the
  present-days cap. Both payment models feed the same
  `otAllowance = overtimeHours x perHour x overtimeRateMultiplier`. See
  `PayrollService.monthlyOvertimeHours` and
  [`DayWisePayrollOvertimeTest`](src/test/java/com/accusharp/hrms/DayWisePayrollOvertimeTest.java).

### Work policy: who follows the process at all

`EmploymentType` above shapes an attendance-based calculation. It cannot say
that somebody has no attendance to calculate from - and a company owner or
director usually hasn't: no punches, no roster, no approvals, paid the same
salary every month with only the statutory deductions taken off. Payroll
refused to run for them at all, since it demands generated attendance for every
employee, so the only way through was to fabricate a month of attendance for a
person who was never tracked.

`WorkPolicy` answers three questions per population - is their attendance
tracked, where does their pay come from, and who approves their leave:

```
WorkPolicy  (append-only, versioned, effective-dated)
        |
        v
WorkPolicyResolver     most specific scope wins, version in force on the date
        |
        +--> AttendanceService.generate   NOT_TRACKED employees are skipped entirely
        |
        +--> PayrollService.build         FIXED_MONTHLY pays the structure for the
        |                                 days employed, with no attendance at all
        |
        +--> LeaveService.apply           AUTO_APPROVE approves as it is applied for;
                                          HR_ONLY refuses the endorsement step
```

Deliberately the same shape as the attendance policy engine: the same
`RuleScope` chain (`EMPLOYEE > DESIGNATION > CATEGORY > DEPARTMENT >
EMPLOYMENT_TYPE > COMPANY > GLOBAL`, most specific winning outright), the same
succession model with no `effectiveTo`, the same "a disabled version is an
answer, not an absence", and the same empty start - a company that configures
nothing is paid to the rupee as it was before the table existed. The scope
lookup itself is shared code (`ScopeRefs`), so the two engines can never
disagree about what "this employee's category" means.

Three things follow from `FIXED_MONTHLY`:

- **Attendance is neither required nor consulted.** The month is built as
  employed-throughout rather than read, and never stored - these employees have
  no attendance rows, which is the point.
- **Proration is by employment, not attendance.** A full month pays the whole
  structure; only a joining or relieving date inside the period reduces it.
  Loss of pay is zero, because there is nothing to be absent from.
- **Everything downstream is unchanged.** Every deduction applies as usual, and
  earned leave still accrues, so a director's balance grows like anyone else's.

`Payroll` snapshots `payrollMode`, `workPolicyScope` and `workPolicyVersion`
beside the rule percentages it already froze - a policy is an editable row, and
without this a company switching a population to fixed-monthly pay would
silently restate every payslip that population was ever paid from attendance.

Paying from attendance nobody records is refused when the policy is written,
not discovered on a payslip: `NOT_TRACKED` with `ATTENDANCE_BASED` is a 400.

`leaveApproval` is the third axis, and for the same reason: a director has
nobody above them to endorse their leave, so a two-step flow leaves the request
waiting forever, and an owner is not asking their own HR for a day off.
`AUTO_APPROVE` approves on application and spends the balance there - every
check `apply` already made still runs first, so it is never a way around an
empty balance or an overlapping leave. `HR_ONLY` refuses endorsement outright
rather than accepting a step that means nothing. The column is nullable and null
reads as `SUPERVISOR_THEN_HR`, so policies written before it existed keep the
flow they were written under.

### Mobile client: the contract it relies on

The Muster app (`AccusharpMobile/`) is a second first-party consumer of this API,
for employees and supervisors; admin and HR work stays in the web app. It adds no
endpoints of its own. Everything it needs beyond what the web app already used is
small, additive and ignored by the web app:

| Need | What the API gives it |
|---|---|
| Not showing a director a month of "absent" | `MonthlyAttendanceResponse.attendanceTracked` - false when the work policy says `NOT_TRACKED`. Set on the read endpoint only, so a generation run does not resolve a policy per employee. The web My Attendance page reads it too |
| Not telling a supervisor "no shift today" | `GET /shift-schedules/{userId}?includeUsual=true` returns the usual shift too, flagged `defaulted` (the team planner never lists a supervisor's own row, so the grid could not answer this). Opt-in, so every existing caller is unchanged |
| Saying who a leave is waiting for, and not offering an endorse button the server refuses | `LeaveResponse.approvalFlow`, the work policy in force on the first day of leave |
| Explaining unpaid holidays | `MonthlyAttendanceResponse.sandwich` (already existed; the app now reads it) |

Behaviour the app is built around, which is easy to break from here:

- **The ADMIN login is an `EMPLOYEE` principal holding every permission.** The
  server then refuses its leave (400), has no payslip for it (404) and returns a
  month of absences for it. A client must look at the role, not the permissions;
  the web app does (`ACCESS.workspace`), and so does the mobile app.
- **The refresh token travels only as an httpOnly cookie** and is single-use. A
  phone reads `Set-Cookie`, keeps the value in the Keychain/Keystore and replays
  it as a `Cookie` header on `/auth/refresh` and `/auth/logout` only. Two refreshes
  at once would replay a rotated token, which is treated as theft and ends the
  session - the app shares one refresh between concurrent requests.
- **A supervisor's team list carries no pay or bank details** and slips are
  self-only; the app relies on both.
- **A supervisor cannot reject and an employee cannot cancel** (`LEAVE_APPROVE`),
  so the app hides those buttons rather than offering a 403.

`AccusharpMobile/scripts/contract-smoke.mjs` (`npm run contract`) signs in as each
kind of person against a running backend and asserts all of the above, so a change
here that the app would trip over is caught on the backend side rather than on a
worker's phone. Run it against a scratch server.

### Employment types are configurable

`EmployeeStatus` is a fixed enum of four, and one line -
`employee.getStatus().isPaidPerAttendedDay()` - used to drive **seven** separate
branches in `PayrollService.build`: the proration base, whether LOP applies, how
payable days derive, whether paid leave counts toward them, the stored
present-days figure, which overtime formula runs, and whether a mid-period
salary revision is segmented. A company could change the *numbers* those
branches used (`dayWiseDaysInMonth`, `standardHoursPerDay`, both on
`SalaryRule`) but never the behaviour, and could not add a fifth type at all -
so two clients with different definitions of "contract" had no way to express
it.

Each of those seven is now a column on `EmploymentType`:

| Field | Replaces |
|---|---|
| `payBasis` | `PER_ATTENDED_DAY` / `PER_CALENDAR_DAY_LESS_LOP` — the proration model |
| `payableDaysCap` | The 26. Null inherits `salaryRule.dayWiseDaysInMonth` |
| `lopApplies` | The hardcoded `lopDays = ZERO` for day-wise |
| `paidLeaveAddsPayableDays` | Whether leave earns a share of the fixed structure |
| `overtimeBasis` | `MONTHLY_TOTAL_HOURS` vs the attendance engine's daily-summed value |
| `paidLeaveEarnsOvertime` | Whether leave adds its own hours to overtime |
| `segmentedRevisionEarnings` | Whether a mid-period revision splits the earnings |

`PayBehaviourResolver` turns an employee into a `PayBehaviour` record, and
`PayrollService` reads named fields instead of one boolean. The arithmetic is
unchanged — the `if` moved from the enum to a row.

**The legacy fallback is what makes this safe to deploy.**
`Employee.employmentType` is nullable and `Employee.status` stays exactly where
it is. An employee with no type resolves to precisely the behaviour that was
hardcoded before, so a database with no `employment_type` rows pays everybody
as it always did, and adoption is opt-in per employee rather than a migration
that must finish before the next pay run.

**`Payroll` snapshots the behaviour**, not just the employee — `employmentTypeCode`,
`payBasis`, `payableDaysCap`, alongside the `rule*` columns it already froze. An
employment type is an editable row now, so without this a company changing a
type's pay basis would silently change how every historical payslip is laid out
and reconciled. `Payroll.wasPaidPerAttendedDay()` is what the registers and the
audit report read; it falls back to the snapshotted enum for payrolls generated
before types existed.

Per-company plus a shared catalog, the Phase 6 pattern. `POST
/api/employment-types/seed-defaults` creates the four types reproducing today's
behaviour as a starting point — idempotent, and it never overwrites a type a
company has already customised.

### Recoveries: loans, advances and fines

A loan, a salary advance, a fine or any other recoverable amount is held as a
**balance** (`EmployeeRecovery`) with an append-only ledger behind it
(`RecoveryTransaction`), not as a figure retyped on the payroll screen each
month. Before this, `Payroll.loanDeduction` and `advanceDeduction` were exactly
that figure - with no principal, no running balance, no answer to "how much is
left", and nothing for the whole-company `generate-all` run to deduct, so a
bulk run recovered nothing from anybody.

Issuance is independent of attendance generation and payroll. A past, current
or future `issuedOn` is recorded as supplied (today when omitted). A loan
defaults to repayment from the next month; other types default to the issue
month. Explicit `startMonth` and `startYear` must arrive together and cannot
precede the issue month. Recording a loan after a payroll run changes the
ledger, never that existing payroll snapshot.

Payroll now reads the balance rather than being told it. The four amounts on
`PayrollRequest` are nullable and *null does not mean zero*: null takes the
scheduled instalment, a value overrides it for that period, and an explicit `0`
skips it. That single distinction is what makes `generate-all` and a bare
`employeeId`-only CSV recover anything at all.

Two properties shape the whole design:

**Regeneration must not recover twice.** Payroll is immutable - a regeneration
supersedes the old revision and inserts a new one - while a balance is mutable.
The two only stay consistent if every superseded recovery is explicitly handed
back, which is what `PayrollService.regenerate` does before recomputing. Each
`REPAYMENT` row carries the `payroll_id` that made it, so the reversal is a
*lookup of what was taken*, never a re-derivation of what should have been:
those differ the moment affordability, an attendance correction or a mid-period
salary revision is involved. Without it, `regenerate=true` on a CSV bulk run
would double-recover across an entire company in one call.

**An unaffordable recovery must not vanish.** Statutory and fixed deductions
settle first and in full; whatever remains above the net-pay floor
(`SalaryRule.recoveryMinimumNetPercent`, `0` by default, which still forbids a
negative net) is the budget the types compete for, in
`RecoveryType.recoveryOrder()`: `ADVANCE -> LOAN -> FINE -> OTHER`. What
doesn't fit stays outstanding and is taken next period, recorded on the payroll
as `recoveryCarriedForward` so a short recovery is visible rather than
appearing as a balance that merely failed to move. An *ad-hoc* fine typed onto
the generate screen with nothing on file behind it gets the same treatment: the
unaffordable part is raised as a recovery for next month instead of being
dropped, and is withdrawn again if the payroll that created it is superseded.

Every payroll row snapshots the opening and closing balance per type, for the
same reason it snapshots everything else - a slip reprinted next year has to
show what was owed *then*, not what the ledger says today. See
`RecoveryService` and
[`PayrollRecoveryTest`](src/test/java/com/accusharp/hrms/PayrollRecoveryTest.java).

The deployment migration
[`2026-10-10-recoveries-attendance-exemption.sql`](docs/migrations/2026-10-10-recoveries-attendance-exemption.sql)
adds defaults for the new non-null `attendance_exempt` and
`recovery_minimum_net_percent` fields on populated databases. New nullable
ledger-reference and historical payroll balance fields remain null on older
rows; that means unknown, not an invented zero balance.

### Immutable payroll history

Regenerating a period does not overwrite. The existing row is marked
`SUPERSEDED` and a new `revision` is inserted, so a slip printed months ago can
always be reproduced. Every payroll row snapshots the employee's salary
structure, the salary rule percentages and the attendance figures, so later
edits to any of them never change an already-generated month.

### Debugging a period: snapshot vs. live

`GET /api/payroll/debug?month=&year=` exists because the immutability above
cuts both ways: a payroll row is a faithful snapshot of what it was computed
from, which means it silently stops matching the employee master or the
`SalaryRule` the moment either changes afterward. Rather than re-deriving the
calculation by hand to find that out, `PayrollService.getPeriodDebugForCaller`
re-reads both live (the employee's current `grossSalary`/`pfBasic`, the
company's current rule percentages, plus `dayWiseDaysInMonth`/
`standardHoursPerDay`/`overtimeRateMultiplier` - the rule inputs the overtime
calculation above depends on) and lays them next to what `Payroll` actually
stored, with `masterDataDrifted`/`ruleDrifted` booleans flagging a mismatch. It changes nothing and triggers no recalculation - purely a read
juxtaposing snapshot against current state, gated behind the same
`PAYROLL_READ` permission and self-or-manages scoping as every other payroll
read.

### Bulk / CSV mutation endpoints

Four endpoints share one shape for driving a mutation from a frontend CSV
upload or a large JSON list, rather than one HTTP call per row:
`POST /api/employees/bulk-import`, `POST /api/shift-schedules/bulk/varied`
(+ its CSV sibling `/bulk/csv`), `POST /api/payroll/bulk-generate`, and
`POST /api/leaves/bulk-import`. Each parses independently-failable rows
(`EmployeeCsvParser`, `ShiftAssignmentCsvParser`, `PayrollCsvParser`,
`LeaveCsvParser` in `com.accusharp.hrms.util`), then runs every row through
the *same* single-row service call a non-bulk request would make -
`EmployeeService.create`, `ShiftSchedulingService.assign`,
`PayrollService.generate`/`regenerate`, `LeaveService.hrDirectCreate` - inside
its own try/catch, so a bad row never aborts the batch and never bypasses a
guard (admin-escalation, tenant scoping, supervisor-owns-team) a single call
would enforce. The uniform result, `BulkImportResult<T>` (`{totalRows,
successCount, failureCount, succeeded, errors}`), is what every one of them
returns.

`POST /api/employees/bulk-import` alone also accepts `?format=csv`, which
skips the JSON envelope and returns `EmployeeCredentialsCsvWriter`'s
downloadable credentials sheet for the rows that succeeded instead - see
[SECURITY.md](SECURITY.md) for why that exists (no email/SMS delivery
infrastructure to hand 50-500 temporary passwords out automatically).

`EmployeeCsvParser` and `PayrollCsvParser`'s numeric columns strip Excel-style
formatting (thousands separators, `₹`/`$`, stray whitespace) before parsing,
rather than surfacing commons-csv's raw `NumberFormatException` for a value
that's actually correct - `"41,000.00"` is exactly as valid an input as
`"41000.00"`.

`CsvRowParser` doesn't assume the header row is line 1 either: the
downloadable Excel templates (`employeeTemplate.js` on the frontend) put a
title, instructions and a legend above the real header row for readability,
and Excel's "Save As CSV" carries those decorative rows straight into the
file unchanged. Each of the four parsers instead passes a column name it
knows must appear in its own header (`employeeCode`, `employeeId`,
`shiftCode`, `leaveType`) and `CsvRowParser` scans for the first row
containing it, treating everything above as decoration to skip - the same
pass strips the trailing `" *"` the templates append to required-column
headers, since that marker isn't part of the column name the row mappers
look up.

Existing `POST /api/shift-schedules/bulk` (one shift, many employees, a date
range) is unrelated to this family - it stays a single validated operation
that 409s on the first conflict, by design (see `ShiftSchedulingService.assignBulk`).

## Labour contractors

A client company does not care what a contractor pays their people. It cares
that they turned up. So this module does one job: register the contractor,
register the workers they deploy, roster those workers onto our shifts,
generate their attendance, and hand the contractor a report they can run their
own payroll from.

```
Contractor (agency)
   |
   +-- worker  (Employee row, contractor_id set, no pay, no login)
   |      |
   |      +-- supervisor -> one of OUR employees
   |      +-- ShiftSchedule -> our Shift catalog
   |      +-- DeviceLog     -> the same biometric feed
   |      +-- DailyAttendance / MonthlyAttendanceSummary
   |
   +-- monthly attendance report -> emailed/exported to the contractor
```

### Why a worker is an `employee` row

`ShiftSchedule`, `DailyAttendance`, `DeviceLog` and `MonthlyAttendanceSummary`
are all keyed by the plain `user_id` **string**, and `Employee.userId` is
unique platform-wide precisely because the device feed resolves a punch by it
alone (see `uk_employee_user_id`). A parallel `contractor_employee` table
would therefore have had to either share that key space anyway - reintroducing
the collision the global constraint exists to prevent - or grow a second copy
of the attendance engine to read from. One nullable foreign key buys the
punch window, the night-shift handover, the exclusive-window truncation, the
policy engine, HR corrections and payroll locking unchanged.

The cost is that "every employee of this company" now has to mean two
different things, and the whole feature turns on getting that right.

### The two choke points

`EmployeeService.getActiveEntities()` and `getAllEntities()` were already the
single places every company-wide operation resolved its population -
generate-all payroll, generate-all attendance, the dashboard, every report,
`ReportScope`, the shift planner, the employee directory, the attendance
policy scope matcher. Both now filter on `contractor IS NULL`, so all of them
exclude contractor workers without any of them being edited:

- **payroll can never pay one** - `PayrollService.generateAll` and the period
  reads both go through these;
- **the statutory returns can never file one** - PF ECR, ESI, PT and TDS all
  resolve through `ReportScope`;
- **the employee directory never lists one** - `getVisible()` is `getAllEntities()`
  filtered by self-service scope.

Three things deliberately do *not* use them:

- `getActiveEntitiesIncludingContractorWorkers()`, whose only caller is
  `ShiftSchedulingService.applyHolidayOverride` - a public holiday shuts the
  site for everyone standing on it, and leaving contractor workers rostered
  onto a closed plant would bill their absence to their contractor;
- `plannerScope(supervisorUserId, contractorId)`, which returns one
  contractor's workforce when given a contractor and the company's own staff
  otherwise - never both in one grid;
- `getEntityById`/`getEntityByUserId`, which stay permissive because
  attendance, shift scheduling and this module all resolve a worker through
  them. The *mutating* employee paths use `getCompanyEmployeeById` instead,
  which 404s a contractor's worker - so a `PUT /api/employees/{id}` can never
  write an `EmployeeRequest` (gross salary, derived structure, a `role`) over
  somebody this company does not pay.

### What a worker deliberately has none of

`ContractorEmployeeRequest` carries identity, trade, supervisor, deployment
dates and a phone number. It has no salary field, no PF/ESIC/UAN, no bank
details and no `role` - not "ignored if supplied", *absent*, which is what
makes them unsettable rather than a comment asking callers not to.
`ContractorEmployeeService` additionally pins three things the request cannot
reach: `role = EMPLOYEE`, `accountEnabled = false` with a null password hash
(these people are attendance subjects, not users of this system), and
`status = CONTRACT`.

That last one is load-bearing rather than cosmetic. `EmployeeStatus` is what
`DefaultRosterService` reads to decide who gets a free `GENERAL`-shift roster
out to two months ahead, and a contractor's workers must not: they are on site
only for the days their contractor sends them, so auto-rostering would
manufacture absent days - and therefore an invoice dispute - for days nobody
was expected. For the same reason `ContractorAttendanceService.generate`
defaults `includeUnrostered` to **false**, the opposite of the company
console's default; `AttendanceGenerationRequest`'s own Javadoc named this
population as the reason that switch exists.

The supervisor, by contrast, must be one of *our* employees.
`resolveSupervisor` rejects another contractor's worker outright - one has no
login and no authority to approve anything, so that reporting line would be
one nobody could act on. No cycle check is needed: a contractor's worker is
never anybody's supervisor, so the chain is at most one link deep.

### Reports

`ContractorAttendanceReportService` aggregates, never calculates - the rows
come straight off the stored `MonthlyAttendanceSummary` and `DailyAttendance`,
so a contractor's copy of a figure can never disagree with what HR sees on
screen for the same person on the same day. That property is what makes the
report worth sending. It resyncs through
`AttendanceService.syncSummaries(month, employees)` first, because the
no-argument form reads `getActiveEntities()` and so cannot see this
population.

Three shapes, and every one of them carries `contractorName` on the **row**
rather than only in the envelope - a company with several agencies reads these
across all of them at once, and a grouping that survives only in the JSON does
not survive the CSV export:

| | |
|---|---|
| `ContractorAttendanceRow` | one line per worker for the month - what the contractor invoices from |
| `ContractorDailyRow` | the day-by-day register behind it, `recordStatus` included so a hand-corrected day is disclosed rather than presented as a device reading |
| `ContractorSummaryRow` | one line per contractor - the only side-by-side view, and `workersWithoutAttendance` on it is the figure that says a report is not ready to send |

A worker with no generated attendance is listed with zeros rather than
dropped: their absence from the sheet is exactly what the contractor would not
notice, and a missing name reads as "nobody deployed them" instead of "nobody
generated it".

### Permissions

`CONTRACTOR_READ` and `CONTRACTOR_MANAGE`, separate from `EMPLOYEE_*` - and the
separation is the security property, not tidiness. An `EMPLOYEE_UPDATE` holder
can set a gross salary and a role; a `CONTRACTOR_MANAGE` holder can do
neither, so a company can hand contractor administration to a site coordinator
through a custom role without handing over the payroll master. HR and ADMIN
hold both; SUPERVISOR holds `CONTRACTOR_READ` only, since our supervisors are
the ones assigned to these workers and need to see the workforce they roster
and review. Generating attendance additionally requires `ATTENDANCE_GENERATE`
on top of `CONTRACTOR_MANAGE` - writing attendance rows is the same act
whoever the subject is, and must not become reachable through a narrower
grant.

## Leave workflow

```
Employee applies -> Supervisor endorses -> HR approves
```

Applying for leave moves the balance at exactly two points: it is consumed on
final approval and restored on cancellation. A rejection never touches it. (Earned
leave and the year close move it too - see below - but always through the
`leave_credit` ledger, never through a leave request.) Overlapping open or
approved requests are refused, half days are only valid on a single-day request,
and the balance is checked at application time so the approver never hits an
empty quota.

`LeaveService.hrDirectCreate` is a second entry point into the same terminal
state, not a second workflow: HR/ADMIN (`LEAVE_APPROVE`) skips application and
endorsement entirely for backfilling a day that already happened, but runs
the identical date/overlap/balance validations `apply` does - a direct entry
hard-blocks on insufficient balance rather than being allowed to silently
overdraw it - then consumes balance immediately, same as `approve`. `POST
/api/leaves/bulk-import` (`LeaveCsvParser`) is its CSV variant, same
independently-failable-row shape as the other bulk/CSV endpoints below.
`LeaveRequest.origin` (`SELF_SERVICE`/`HR_DIRECT`) is what distinguishes the
two once both sit at `APPROVED` - the leave-side analog of `DailyAttendance`'s
`GENERATED`/`MANUAL` `recordStatus`.

### Leave rules, earned leave and year close

Who gets which leave is a `LeaveRule` per leave type and population - company-wide,
overridden by any narrower population down the same `RuleScope` chain every other
rule engine here uses (one employee, then designation, category, department,
employment type), most specific winning outright (`LeaveRuleResolver`). "Directors
get no casual leave" and "this one person gets five days" are both rules. A rule
gives the type as a yearly grant (pro-rated for mid-year joiners), a flat credit
each month on the books, earned from attendance (EL only), or not at all. With no
rule, a balance opens at the
`LeaveType` default - CL 12, SL 8, EL 0 - exactly as before rules existed, and a
balance row that already exists is never re-seeded, so hand-entered opening EL
balances survive any rule configured afterwards. Contractor workers get none.

Two more postings move a balance's quota. Each is one row in the `leave_credit`
ledger with its reason in words, and each is idempotent per period - reposting
replaces the row and moves the balance by the difference:

- **Monthly accrual** - `LeaveAccrualService`, called by `PayrollService` as it
  locks the month, so a credit computed from attendance comes from attendance that
  can no longer change. Two kinds, one ledger:
  - *Earned leave from attendance*: days counted = working days minus LOP. A full
    month (employed all month, no LOP) earns 1.5; otherwise the higher of the
    rule's step (20 days = 1, 10 = 0.5) or the legal floor of one day per 20
    worked (OSH Code 2020 s.32, in force since 21 November 2025), rounded up.
  - *A flat monthly credit* of any paid type - "one casual leave a month", which
    is how most companies actually run CL and SL. Attendance is not consulted; a
    part-month joiner credits nothing rather than a whole day.

  `yearlyAccrualCap` bounds the year's total either way: the month that reaches it
  credits the remainder, the months after it credit nothing, and because the
  ledger is keyed per period a repost recomputes the same answer rather than
  spending the headroom twice. Null is no ceiling, which is what earned leave had
  before - the only limit was the carry-forward cap at year end, long after the
  balance had grown. The rule's effective month is the go-live: nothing before it
  is ever credited. Regenerating payroll recomputes the month's credit rather than
  adding a second one.
- **Year close** - `POST /api/leave-balances/close-year`, run by HR once December's
  payroll is done (December's EL is credited by that run, in January - which is
  why this is not an automatic 1 January rollover). Carries each balance into the
  next year up to its rule's cap (30 for EL); anything above the cap is reported
  for payout, not paid. A type with no cap lapses. Safe to rerun.

**The leave year is per company** - `Company.leaveYearStartMonth`, January
(calendar) or April (financial), set at `PUT /api/leave-settings`. Balances are
numbered by the year their leave year starts in (`LeaveYears`), so a calendar
company is unchanged; for an April company, 2026 is April 2026 to March 2027,
shown as 2026-27. Which balance a leave comes out of and goes back to, where a
month's EL lands, joiner pro-rating and the year close all follow it, and a leave
may not span two leave years. It can be switched only while the company has no
leave taken, pending or credited; a balance that merely exists - they open
automatically when viewed - does not block it.

What happens above a rule's carry-forward cap is the rule's `excessOverCap`:
listed for payout (the default, and what the OSH Code requires for its "workers")
or lapsed. "Only EL carries, at most 45, the rest lapses" is three rules: EL with
cap 45 and `LAPSE`, CL and SL with no cap.

## Security &amp; multi-tenancy

Full detail lives in [SECURITY.md](SECURITY.md) (a phase-by-phase build log)
and [SECURITY_AUDIT.md](SECURITY_AUDIT.md) (an independent audit pass) - this
is the summary.

- **The company `ADMIN` is an account, not an employee** (Phase 17). It is the login
  onboarding creates: no salary, no attendance, no leave, no payslip, and never counted
  in payroll, the directory or a headcount (`Employee.isCompanyAccount()`, read at the
  same two choke points as the contractor split). It can do everything but has no
  workspace of its own, and it is the company's only admin. Everyone else, HR included,
  is refused when they edit their own record or the admin's, and when they run attendance,
  leave decisions or payroll on their own record - the admin does those for them; see
  SECURITY.md Phase 17.
- **A company uses what it subscribes to, between the dates it paid for** (Phase 21).
  The platform owner chooses, per company, the optional services
  (`CompanyModule`: automated attendance, contractors), the first and last day its
  people may sign in, and its logo. A service is a set of permissions:
  `AuthorizationService` leaves them out for a company that has not bought it, in
  the same three methods everything else asks, so the API refuses and the UI does
  not offer. The services travel in the access token, so there is no database
  read per request. The dates are checked when a session is issued or refreshed
  (403 with a message). A company with nothing set has every service and no end
  date, which is what every company had before. See SECURITY.md Phase 21.
- **Two principal types.** An `Employee` (a company user - `ADMIN`, `HR`,
  `SUPERVISOR`, or `EMPLOYEE`) or a `PlatformUser` (`PLATFORM_OWNER`/
  `PLATFORM_ADMIN`, not tied to any company). Both authenticate through the
  same `POST /api/auth/login`, and the JWT carries which type of principal
  issued it. Login tries the employee table first, so a platform account's name is
  reserved: no employee, contractor worker or onboarded admin may take it (SECURITY.md
  Phase 18).
- **Every `/api/**` endpoint** requires that JWT and a specific permission via
  `@PreAuthorize("@authz.can('...')")`, resolved from a data-driven
  `Permission`/`RolePermission` grant table (`PermissionRegistry`,
  `AuthorizationService`) rather than hardcoded `if (role == Role.HR)`
  checks - see SECURITY.md for the full matrix. Ownership-level rules (a
  supervisor may only schedule or approve their own team) remain enforced in
  the service layer beneath that, as defense in depth.
- **Multi-tenant isolation.** `TenantContext` resolves the caller's company
  from the JWT. Every single-resource lookup resolves its target through a
  tenant-checked choke point (`EmployeeService.getEntityById`/
  `getEntityByUserId` for most services; the same pattern independently on
  `Company`/`Department`/`Designation`/`Shift`/`Holiday`) and returns 404, not
  403, on a cross-company id - a 403 would confirm the record exists
  somewhere, a 404 does not.
- **"View only my own data" self-service scoping** (Phase 8): a plain
  `EMPLOYEE` sees only their own record across the employee directory,
  attendance, leave, leave balance, salary slips and shift roster; a
  `SUPERVISOR` sees themselves plus their own direct reports for the same
  set; `ADMIN`/`HR` are unrestricted within their own company. Reports and
  the dashboard follow the same rule (Phase 14): a `SUPERVISOR` sees their
  own team's rows and totals, never the company's payroll.
- **Account security.** BCrypt password hashing, account lockout after
  repeated failed logins, no account-enumeration in login errors, short-lived
  JWT access tokens plus opaque rotating refresh tokens. Every newly created
  employee (not just a company's first admin during onboarding) is issued a
  one-time temporary password in the create response (Phase 9); if it's
  lost, ADMIN/HR can generate a new one via
  `POST /api/employees/{id}/reset-password` (also Phase 9) - there is still
  no *self-service* ("no admin involved") recovery flow, since that needs
  email delivery infrastructure this app doesn't have.
- **Audit trail.** Every security-sensitive write is recorded - login/
  logout/password events, employee/company/payroll changes (Phase 5), and,
  as of Phase 9, leave decisions, shift schedule writes, salary rule
  changes, attendance corrections and company status changes too.
  `GET /api/audit-logs/export` gives an unbounded CSV for a date range (the
  regular `GET` stays capped at 200 rows); `DELETE /api/audit-logs` purges
  old rows but is gated by a permission granted only to platform roles,
  never a company role - the entity a trail holds accountable must never be
  able to erase it.
- **Dynamic role/permission management** (Phase 10, effective end to end in
  Phase 15): a company `ADMIN` can define named custom roles, grant each an
  arbitrary set of permissions, and assign them to employees - additive on top
  of the employee's fixed `Role`, never a replacement for it. Platform-only
  permissions can never be granted through a custom role.

  **A permission says what may be done; a scope says to whom.** Login and
  refresh return the session's effective permissions (base role plus custom
  roles), which is what the UI's menus and route guards read, and the
  service-layer checks ask for the permission by name rather than for HR or
  ADMIN - so a custom role works past the `@PreAuthorize` gate too.

  Reach is its own trio of grants (`DataScope`): `SCOPE_DIRECT_REPORTS`,
  `SCOPE_ALL_REPORTS` and `SCOPE_COMPANY`, seeded onto the fixed roles exactly
  as they always behaved - COMPANY for ADMIN/HR, DIRECT_REPORTS for
  `SUPERVISOR`, nothing for `EMPLOYEE` - and grantable through a custom role for
  anything wider. `SCOPE_ALL_REPORTS` is what a director needs: everyone below
  them in the reporting chain, not only their direct reports, resolved by
  walking up from the target in `EmployeeService`. The directory, reports, the
  dashboard, the roster planner, leave decisions and attendance corrections all
  read that one answer (`assertManages` / `getVisibleEntities`), and a
  privileged write never reaches the caller's own record unless they hold
  company scope. See `CustomRoleController`/`CustomRoleService` and SECURITY.md's
  Phase 10, 15 and 16 write-ups.

## Design decisions worth knowing

- **Device integration is one-way.** `device_logs` is populated externally by the
  biometric device's middleware writing straight to PostgreSQL. There is deliberately
  no endpoint to create or edit a punch - HR corrections are recorded on the
  generated attendance day instead, so the raw device reading survives next to
  the correction and a device re-sync can never clobber it.
- **No native SQL.** The one native MySQL query the previous attendance service
  used (`DATE_ADD`, `GROUP BY DATE(...)`) was replaced with portable derived
  queries plus grouping in Java, which is what lets the whole suite run on H2.
- **`month` and `year` are quoted** in the payroll and summary tables - they are
  reserved words on several databases. Backtick quoting renders as the target
  dialect's own quoting, so PostgreSQL receives valid quoted identifiers.
- **Hibernate tuning lives in `config/JpaPerformanceConfig`, not in
  `application.properties`.** Lazy links load in groups of 100
  (`default_batch_fetch_size`) and writes go in JDBC batches of 50. It is a bean
  because the test suite has its own `application.properties`, and
  `QueryCountPerformanceTest` must run under the same settings as production. That
  test pins the statement count of the employee list (3 for 20 employees in 20
  departments, 20 designations and a 20-deep supervisor chain; it was 41) and of a
  company-wide summary resync (6 for 20 employees; it was 180).
  If you add a lazy link to a list response and the count jumps, that test fails.
- **The summary resync is batched, and still always fresh.** A monthly summary depends on
  the stored days, on approved leave and on the policy rules, and nothing rebuilds it when
  a leave is approved - so every attendance report resyncs first
  (`AttendanceService.syncSummaries`). That resync reads the days, the leave, the policy
  rows, the stored summaries and the stored policy outcomes for the whole population in
  one statement each (`MonthInputs`), computes each employee in memory with the same
  `aggregate` the single-employee path uses, and writes only a summary or an outcome row
  whose content changed. Six statements for any head count; it was nine per employee. The
  days and leave are read ten days past each end of the month because the sandwich rule
  looks there (`SandwichLeaveEvaluator.LOOK_AROUND_DAYS`). `rebuildSummary` for one
  employee (generation, correction, payroll) goes through the same code with inputs read
  for that employee alone.
- **Custom-role permissions are remembered for one request only.**
  `AuthorizationService.customRoleCodes` keeps them in a request attribute, because one
  request asks several times (controller gate, data scope, pay visibility, each row of a
  list). Nothing is kept between requests. `CustomRoleService` calls
  `forgetCustomRoleCodes()` whenever it changes a role or who holds it. Outside a web
  request nothing is remembered.
- **A list never resolves per row what it can load once.** Leave lists start from
  `EmployeeService.getReachableByUserId()` (one read), ask for those people's rows (one
  read), and resolve each row's approval flow from the company's work policies loaded
  once up to the latest leave in the list. `RequestQueryCountHttpTest` pins this.
- **Salary slips are HTML, not PDF.** The print view is self-contained HTML that
  any browser can print or save as PDF, which avoids a server-side PDF
  dependency. A true PDF/Excel renderer and email delivery remain open.
- **The printed slip is a Thymeleaf template** (`templates/salary-slip.html`), filled by
  `SalarySlipService.renderHtml`. Thymeleaf is used as a template engine only: there are
  no server-rendered pages and no controller returns a view name. The template uses
  `th:text` throughout, so every value is escaped, and it carries the company's logo as a
  `data:` URL - no scripts and nothing fetched from elsewhere, because the slip is opened
  inside the web app and inherits its content security policy. A new printed document
  (a register, a letter) should be another template beside it, not HTML built in Java.

## Not implemented

Authentication, authorization, multi-tenant isolation, self-service
scoping, audit logging (now with full coverage and retention/export
tooling), and dynamic role/permission management all exist now (see
Security &amp; multi-tenancy above and [SECURITY.md](SECURITY.md)). Still
open: a self-service ("I forgot my password, no admin involved") recovery
flow - an ADMIN/HR-triggered reset exists instead, since there's no email
delivery infrastructure to build the self-service version on; and a
general no-privilege-escalation check on custom roles (today only
platform-only permission codes are blocked, not "grant nothing beyond what
you yourself hold"). Also not built: multi-branch support, notification
and email services generally, effective-dated salary rule versions, soft
delete, Flyway migrations, Redis caching, and Swagger/OpenAPI documentation.

The audit of 14 November 2026 ([Fable-Finding.md](../Fable-Finding.md)) lists
these and the other open gaps with severity and proof - in particular the custom-role
escalation above (S-03 to S-05), the missing `company_id` on the `userId`-keyed
tables (S-18), and schema management by `ddl-auto=update` (D-03).
