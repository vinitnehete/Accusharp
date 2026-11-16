# Testing Guide — every URL, header, body and response

Everything you need to run one full payroll cycle in Postman and SQL.

> **Read first (14 November 2026).** This guide was written when the app seeded a
> demo company (`HR001`, `SUP001`, `EMP001`, `EMP002`) on MySQL. Today the database
> is PostgreSQL and only `platform_owner` is seeded, so before the steps below:
> sign in as `platform_owner`, onboard a company, and create those people yourself.
> Refresh and logout no longer take a JSON body - the refresh token is a cookie.
> SQL snippets are written for MySQL and may need small changes for PostgreSQL.
> The flows and figures are otherwise still right. See
> [SYSTEM_OVERVIEW.md](../SYSTEM_OVERVIEW.md) section 9.

The original walkthrough responses were captured from a September 2026
fixture. Recovery and attendance sections describe the current restored
contracts; dates, configured policies and a current employee's outstanding
balance can change the result of a new run.

**Scenario**: Priya Kulkarni (`EMP005`), machine operator, gross ₹26,000,
September 2026. She works 22 days, does one long overtime day, takes 2 days
approved leave and is absent once without leave.

| File | What it is |
|---|---|
| [`docs/testing/Accusharp-HRMS.postman_collection.json`](docs/testing/Accusharp-HRMS.postman_collection.json) | Import into Postman — 72 requests in 11 ordered folders (starting with login), with assertions |
| [`docs/testing/device_logs_EMP005_2026-09.sql`](docs/testing/device_logs_EMP005_2026-09.sql) | The punches, ready to run against MySQL |
| [`docs/testing/multi-company-smoke-test.sh`](docs/testing/multi-company-smoke-test.sh) | A separate curl-based script proving multi-company isolation and self-service scoping over real HTTP - see SECURITY.md |

**This is a manual/Postman walkthrough of one payroll cycle, not the
automated test suite.** Run `./mvnw test`, or
`./mvnw test -Dtest=ClassName` for one class. The suite includes calculation
and CSV-parser unit tests, full-flow integration tests
(`PayrollFlowIntegrationTest`, `AttendanceRegularisationTest`,
`NightShiftMonthBoundaryTest`, `DayWisePayrollOvertimeTest`,
`PayrollRecoveryTest`, `AttendanceExemptAndBulkUploadTest`) and real-HTTP tests
(`AuthApiHttpTest`, `TenantIsolationHttpTest`, `SelfServiceScopingHttpTest`,
`CompanyOnboardingHttpTest`, `AuditLogHttpTest`, `EmployeeSalaryStructureHttpTest`,
`EmployeeSalaryRevisionHttpTest`, `RecoveryHttpTest`,
`AttendanceBulkUploadHttpTest`, `MobileClientContractHttpTest`,
`CaseVariantUserIdHttpTest`, `CompanySubscriptionHttpTest`). HTTP tests start the app on a random port, log
in over the wire and exercise the API with a real `HttpClient`. These are the
first checks to
check if something here stops matching reality; this document is for a
human working through the same cycle by hand.

The restoration regressions cover loan registration with past/current/future
dates and after a payroll exists, validation shared by single and CSV issuance,
per-loan instalment allocation, regeneration reversals, paused balances in
statements/payroll/final settlements, and closing a fully settled paused loan.
`RecoveryAccessHttpTest` checks pay visibility, managed targets and tenancy.
`EmployeeUpdateHttpTest` checks that an omitted or null attendance exemption
preserves the saved flag; the bulk-attendance tests retain approved unpaid
leave and complete-month payroll denominators.

Final verification on 2026-10-12: `./mvnw test` passed all **700 tests**, with
zero failures, errors or skips. The matching frontend passed **226 tests** in
30 suites and its production build. These are automated checks against the
test environment; the existing-database migration was documented, not run
against a production database.

Verified again on 2026-11-14 with the company subscription work (SECURITY.md
Phase 21): `./mvnw test` passed all **736 tests** and the frontend passed **259
tests** in 34 suites and its production build. The new columns and the logo table
were exercised on H2 in PostgreSQL mode, not on a PostgreSQL server; the
migration note `docs/migrations/2026-11-13-company-subscription.sql` was not run
against a real database.

---

## Contents

- [Headers and auth — the short version](#headers-and-auth--the-short-version)
- [Setup](#setup)
- [Step 0 — Look around](#step-0--look-around)
- [Step 1 — Create a designation](#step-1--create-a-designation)
- [Step 2 — Create the employee](#step-2--create-the-employee)
  - [Manual salary structure override and regenerate](#manual-salary-structure-override-and-regenerate)
  - [Salary revision (hike, promotion, correction)](#salary-revision-hike-promotion-correction)
- [Step 3 — Create a holiday](#step-3--create-a-holiday)
- [Step 4 — Roster the month](#step-4--roster-the-month)
- [Step 5 — Load punches (DB, not API)](#step-5--load-punches-db-not-api)
- [Step 6 — Attendance BEFORE leave](#step-6--attendance-before-leave)
- [Step 7 — Apply for leave](#step-7--apply-for-leave)
- [Step 8 — Supervisor endorses](#step-8--supervisor-endorses)
- [Step 9 — HR approves](#step-9--hr-approves)
- [Step 10 — Attendance AFTER approval](#step-10--attendance-after-approval)
- [Step 11 — Generate payroll](#step-11--generate-payroll)
- [Step 11b — Loans, advances and fines](#step-11b--loans-advances-and-fines)
- [Step 12 — Salary slip](#step-12--salary-slip)
- [Step 13 — Reports](#step-13--reports)
- [Step 14 — Correct a mistake](#step-14--correct-a-mistake)
- [Error responses](#error-responses)
- [Useful SQL](#useful-sql)
- [Full endpoint list](#full-endpoint-list)

---

## Headers and auth — the short version

This trips people up, so it is worth stating plainly:

| | |
|---|---|
| **Authentication** | **Required on every `/api/**` endpoint except `/api/auth/**`.** `POST /api/auth/login` first, then send the returned `accessToken` as `Authorization: Bearer <token>` on everything else. |
| **Headers on every request** | `Authorization: Bearer <token>` (all methods, including GET/DELETE - a bare `curl http://localhost:8080/api/employees` now gets `401`) |
| **Headers on POST / PUT / PATCH** | Also `Content-Type: application/json` |
| **Response type** | `application/json`, except the print view (`text/html`) and CSV export (`text/csv`) |

In the **Postman collection**, this is already wired up for you: run the
**"00 - Login"** folder first (one request, logs in as the seeded `HR001`
user) - its test script stores the token in the `{{accessToken}}` collection
variable, and collection-level auth means every other request inherits it
automatically. Nothing else in the collection needed to change. The token
expires in 15 minutes; rerun "00 - Login" if requests start failing with 401
partway through a session. If you're issuing requests by hand (`curl`,
a browser REST client), you need to capture and pass the token yourself -
see the login call at the top of Setup below.

In Postman, selecting **Body → raw → JSON** sets `Content-Type` for you
automatically; auth is handled by the collection/folder-level setting above,
not per-request.

### Date formats

| Where | Format | Example |
|---|---|---|
| Dates in bodies and query params | `yyyy-MM-dd` | `2026-09-22` |
| Attendance and shift-planner month | `yyyy-MM` | `month=2026-09` |
| Payroll, slips and payroll reports | two separate numbers | `month=9&year=2026` |
| Times | `HH:mm:ss` | `06:00:00` |

The two different month formats are the single most common source of a
confusing `400`. Attendance uses `month=2026-09`; payroll uses `month=9&year=2026`.

---

## Setup

On a populated database, prepare the new defaulted fields with
[`2026-10-10-recoveries-attendance-exemption.sql`](docs/migrations/2026-10-10-recoveries-attendance-exemption.sql)
before startup. Existing payroll snapshots are retained; their new balance
columns remain null. Fresh H2 tests create their schema from the entities.

Start the app:

```bash
cd Accusharp && ./mvnw spring-boot:run
```

That uses MySQL (`alsama` on `localhost:3306`, `root`/`root`). To try it without
MySQL, use `-Dspring-boot.run.profiles=h2` — but then you cannot use the punch
SQL, since there is no MySQL to insert into.

**Not using Postman?** Log in first and capture the token:

```bash
curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"HR001","password":"Accusharp@123"}'
# -> {"accessToken": "...", "refreshToken": "...", ...}
```

Pass `-H "Authorization: Bearer <accessToken>"` on every request in every step
below (the Postman collection does this for you automatically - see
"Headers and auth" above).

In Postman: **Import → File →** `docs/testing/Accusharp-HRMS.postman_collection.json`.
Set the `baseUrl` variable if you are not on `http://localhost:8080`. Run
**"00 - Login"** first, then the rest in order (`00 - Look around` through
`09 - Error cases worth seeing`), pausing after folder `02` to load the
punches.

---

## Step 0 — Look around

A fresh database is pre-seeded. Check the salary rule **before** creating anyone
— the salary breakup is calculated at save time, so changing it later will not
touch employees that already exist.

```
GET  http://localhost:8080/api/salary-rules
Headers: Authorization: Bearer <token>
Body:    none
```

**200 OK**

```json
{
  "id": 1,
  "basicDaPercent": 50.0,
  "hraPercent": 40.0,
  "conveyancePercent": 10.0,
  "educationPercent": 10.0,
  "pfPercent": 12.0,
  "esicPercent": 0.75,
  "esicWageCeiling": 21000.0,
  "ptUpperThreshold": 10001.0,
  "ptUpperAmount": 200.0,
  "ptLowerThreshold": 7501.0,
  "ptLowerAmount": 175.0,
  "dayWiseDaysInMonth": 26,
  "standardHoursPerDay": 8.0,
  "overtimeRateMultiplier": 1.0
}
```

```
GET  http://localhost:8080/api/shifts
```

**200 OK** — four seeded shifts. Note `NIGHT` ends *before* it starts, which is
how the system knows it crosses midnight:

```json
[
  { "id": 1, "shiftCode": "MORNING", "startTime": "06:00:00", "endTime": "19:00:00",
    "workingHours": 8, "breakMinutes": 0, "graceMinutes": 120, "overtimeWindowMinutes": 240 },
  { "id": 2, "shiftCode": "GENERAL", "startTime": "09:00:00", "endTime": "19:00:00", "...": "..." },
  { "id": 3, "shiftCode": "EVENING", "startTime": "14:00:00", "endTime": "23:00:00", "...": "..." },
  { "id": 4, "shiftCode": "NIGHT",   "startTime": "18:00:00", "endTime": "08:00:00", "...": "..." }
]
```

```
GET  http://localhost:8080/api/departments
GET  http://localhost:8080/api/designations
GET  http://localhost:8080/api/categories
```

**200 OK** — **write these ids down**, you need them in step 2:

```json
[{ "id": 1, "departmentCode": "PROD",  "departmentName": "Production" },
 { "id": 2, "departmentCode": "ADMIN", "departmentName": "Administration" }]

[{ "id": 1, "designationCode": "OPR", "designationName": "Machine Operator" },
 { "id": 2, "designationCode": "MGR", "designationName": "Manager" }]

[{ "id": 1, "categoryCode": "WORKER",     "categoryName": "Worker" },
 { "id": 2, "categoryCode": "STAFF",      "categoryName": "Staff" },
 { "id": 3, "categoryCode": "SUPERVISOR", "categoryName": "Supervisor" },
 { "id": 4, "categoryCode": "MANAGER",    "categoryName": "Manager" },
 { "id": 5, "categoryCode": "DIRECTOR",   "categoryName": "Director" }]
```

`categoryId` on an employee is optional, unlike `departmentId`/`designationId` -
these five are seeded shared defaults, add more with `POST /api/categories`
the same way as a department or designation.

```
GET  http://localhost:8080/api/employees
```

Who exists and what they can do:

| userId | Name | Role | Can |
|---|---|---|---|
| `HR001` | Meera Joshi | HR | Approve leave finally, schedule anyone |
| `SUP001` | Rakesh Patil | SUPERVISOR | Endorse leave, schedule **own team only** |
| `EMP001`, `EMP002` | Sunil, Anita | EMPLOYEE | Apply for leave |

---

## Step 1 — Create a designation

```
POST http://localhost:8080/api/designations
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{
  "designationCode": "SR-OPR",
  "designationName": "Senior Operator",
  "description": "Senior grade"
}
```

**201 Created**

```json
{
  "id": 3,
  "designationCode": "SR-OPR",
  "designationName": "Senior Operator",
  "description": "Senior grade"
}
```

`id: 3` is what you pass as `designationId` next.

---

## Step 2 — Create the employee

```
POST http://localhost:8080/api/employees
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{
  "userId": "EMP005",
  "employeeCode": "EMP-005",
  "employeeName": "Priya Kulkarni",
  "companyId": 1,
  "departmentId": 1,
  "designationId": 3,
  "categoryId": 2,
  "supervisorUserId": "SUP001",
  "joiningDate": "2024-02-12",
  "dateOfBirth": "1996-09-20",
  "gender": "FEMALE",
  "status": "PERMANENT",
  "role": "EMPLOYEE",
  "email": "priya@accusharp.example",
  "phone": "9822001122",
  "uanNo": "101234567890",
  "esicIpNo": "3412345678",
  "bankAccountNo": "50100123456789",
  "bankIfscNo": "HDFC0001234",
  "grossSalary": 26000,
  "pfBasic": 9000,
  "medicalAllowance": 1250,
  "otherAllowance": 0,
  "overtimeEligible": true
}
```

**201 Created**

```json
{
  "employee": {
    "id": 5,
    "userId": "EMP005",
    "employeeCode": "EMP-005",
    "employeeName": "Priya Kulkarni",
    "companyName": "Accusharp Industries",
    "departmentName": "Production",
    "designationName": "Senior Operator",
    "categoryName": "Staff",
    "supervisorUserId": "SUP001",
    "supervisorName": "Rakesh Patil",
    "joiningDate": "2024-02-12",
    "dateOfBirth": "1996-09-20",
    "gender": "FEMALE",
    "status": "PERMANENT",
    "recordStatus": "ACTIVE",
    "role": "EMPLOYEE",
    "email": "priya@accusharp.example",
    "phone": "9822001122",
    "uanNo": "101234567890",
    "esicIpNo": "3412345678",
    "bankAccountNo": "50100123456789",
    "bankIfscNo": "HDFC0001234",
    "grossSalary": 26000,
    "pfBasic": 9000,
    "basicDA": 13000.0,
    "hra": 5200.0,
    "conveyanceAllowance": 1300.0,
    "educationAllowance": 1300.0,
    "medicalAllowance": 1250,
    "otherAllowance": 0,
    "grossSalaryWage": 22050.0,
    "overtimeEligible": true
  },
  "temporaryPassword": "Tp7-xxxxxxxxxxxxxxxxxxxxxx"
}
```

**The response wraps the employee, it isn't a bare employee object.** Every
employee HR/ADMIN creates now gets a generated one-time password
(`temporaryPassword`), the only way that employee will ever log in - there is
no forgot-password recovery if it's lost after this response. Capture it now.
This didn't used to be true - see SECURITY.md's Phase 9.

**You sent 4 money fields; 5 came back derived (inside `employee`).**

```
basicDA    = 26000 × 50%  = 13000
hra        = 13000 × 40%  =  5200
conveyance = 13000 × 10%  =  1300
education  = 13000 × 10%  =  1300
                            + medical 1250 + other 0
grossSalaryWage           = 22050
```

`grossSalaryWage` is never on the request at all — it's always the
server-computed sum. `basicDA`/`hra`/`conveyanceAllowance`/
`educationAllowance` normally derive the same way, but *can* be sent -
all four together, never a subset - if you already know the exact figures
(migrating from an existing payroll system, say) and don't want them
recalculated. See ["Structure override at creation"](README.md#34-employees)
in README.md.

### Field reference

| Field | Required | Notes |
|---|---|---|
| `userId` | **yes** | **Must equal the biometric device's `user_id`.** The key that joins device → attendance → leave → payroll |
| `employeeCode` | **yes** | Unique. Your internal staff number |
| `employeeName` | **yes** | |
| `status` | **yes** | `PERMANENT` / `CONTRACT` / `INTERN` = paid on working days minus LOP. `DAY_WISE` = paid only for days attended, over a fixed 26-day base |
| `grossSalary` | **yes** | Must be > 0 |
| `pfBasic`, `medicalAllowance`, `otherAllowance` | **yes** | May be 0, but not null |
| `companyId`, `departmentId`, `designationId` | no | The ids from step 0 |
| `categoryId` | no | Employee grade - Worker/Supervisor/Manager/Director/... from `GET /api/categories`. Nothing else derives from it |
| `supervisorUserId` | no | Without it nobody can approve their leave. Cycles are rejected |
| `role` | no | Defaults to `EMPLOYEE` |
| `overtimeEligible` | no | Overtime is *measured* for everyone but only **paid** if `true` |
| `joiningDate`, `dateOfBirth` | no | Feed the dashboard's anniversary and birthday cards |
| `gender` | no | `MALE` / `FEMALE` |
| `uanNo`, `esicIpNo`, `bankAccountNo`, `bankIfscNo` | no | Statutory/bank reference numbers only - never validated or used in any calculation |

### Manual salary structure override and regenerate

`basicDA`/`hra`/`conveyanceAllowance`/`educationAllowance` are derived at
creation from the fields above and the active `SalaryRule` - but a real
payslip sometimes needs to differ from the formula. Override them by hand:

```
PUT http://localhost:8080/api/employees/5/salary-structure
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{
  "basicDA": 13500,
  "hra": 5400,
  "conveyanceAllowance": 1350,
  "educationAllowance": 1350,
  "medicalAllowance": 1250,
  "otherAllowance": 0,
  "pfBasic": 9500
}
```

**200 OK** — the employee, with `salaryStructureOverridden: true` and
`grossSalaryWage` recomputed as the new sum (13500 + 5400 + 1350 + 1350 +
1250 medical + 0 other = **22850**). From this point on, neither a plain
`PUT /api/employees/5` nor a `SalaryRule` change will touch those four
fields — only `grossSalaryWage` keeps refreshing if you edit
`medicalAllowance`/`otherAllowance`.

`medicalAllowance`, `otherAllowance` and `pfBasic` are optional on this
endpoint: omitted or `null` preserves the existing amount, `0` sets it to
zero, and a negative amount returns **400** without applying the override.
PF basic is not added to `grossSalaryWage`. All supplied amounts are rounded
to two decimal places (half up). The structure history returned by
`GET /api/employees/5/salary-structure-revisions` includes
`previousPfBasic`/`newPfBasic`; those fields are `null` on older history rows.

To go back to what `SalaryRule` derives — either to undo the override, or to
pick up a rule change:

```
POST http://localhost:8080/api/employees/5/salary-structure/regenerate
```

**200 OK** — `salaryStructureOverridden: false`, `basicDA`/`hra`/etc. back to
the formula's numbers.

For a whole-company refresh after a `SalaryRule` change (the fix for "I
updated the salary rule and nothing changed"):

```
POST http://localhost:8080/api/employees/salary-structure/regenerate-all
```

**200 OK** — `{"regenerated": 4}`. Every **active, non-overridden** employee
of the caller's company is recomputed; anyone currently overridden is left
alone on purpose — a bulk, rule-driven refresh silently discarding a
deliberate manual value would be a surprise, not a fix. Regenerate an
overridden employee individually if you actually want that.

Neither call touches already-generated payroll. Re-run `/api/payroll/regenerate`
(Step 11) for any period you want to reflect the corrected structure.

### Salary revision (hike, promotion, correction)

A raise is not a plain `PUT /api/employees/5` - that overwrites `grossSalary`
with no record of what it used to be. Use the dedicated endpoint instead:

```
POST http://localhost:8080/api/employees/5/salary-revision
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{
  "newGrossSalary": 28000,
  "effectiveDate": "2026-09-01",
  "reason": "ANNUAL_INCREMENT",
  "remarks": "Yearly appraisal"
}
```

**200 OK** — the employee, with `grossSalary: 28000` and `basicDA`/`hra`/etc.
re-derived from the current `SalaryRule`, same formula as a normal create.
`reason` is one of `ANNUAL_INCREMENT`, `PROMOTION`, `MARKET_CORRECTION`,
`OTHER`.

**If the employee is currently `salaryStructureOverridden`, re-deriving is
not possible** — a frozen structure never follows `grossSalary` on its own
(same rule as `PUT .../salary-structure` above) — so the request must also
carry the replacement structure:

```json
{
  "newGrossSalary": 28000,
  "effectiveDate": "2026-09-01",
  "reason": "PROMOTION",
  "basicDA": 13800, "hra": 5600, "conveyanceAllowance": 1350, "educationAllowance": 1350
}
```

Omitting those four for an overridden employee is a **400**, not a silent
partial update.

Every revision is recorded, not just applied. Pull the history:

```
GET http://localhost:8080/api/employees/5/salary-revisions
```

**200 OK** — an array, newest `effectiveDate` first, each entry carrying
`previousGrossSalary`, `newGrossSalary`, computed `hikePercent`,
`effectiveDate`, `reason` and `revisedBy` (who applied it). This is the
answer to "what was this person paid before, and when did it change" - a
question a plain salary edit alone can never answer after the fact.

---

## Step 3 — Create a holiday

```
POST http://localhost:8080/api/holidays
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{
  "companyId": 1,
  "holidayName": "Ganesh Chaturthi",
  "holidayDate": "2026-09-14",
  "optionalHoliday": false
}
```

**201 Created** — a mandatory holiday is removed from working days, so it can
never become loss of pay. `optionalHoliday: true` leaves it a working day.

---

## Step 4 — Roster the month

**Skip this and everything breaks.** No roster means no expected working days,
so the employee reads as absent all month and the entire salary becomes LOP.

```
POST http://localhost:8080/api/shift-schedules/bulk
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{
  "userIds": ["EMP005"],
  "fromDate": "2026-09-01",
  "toDate": "2026-09-30",
  "shiftCode": "MORNING",
  "weekOffDays": ["SUNDAY"],
  "skipHolidays": true,
  "overwriteExisting": true,
  "assignedBy": "SUP001"
}
```

**200 OK** — an array of **29** rows:

```json
[
  { "id": 1, "userId": "EMP005", "shiftDate": "2026-09-01", "shiftCode": "MORNING",
    "shiftName": "Morning", "startTime": "06:00:00", "endTime": "15:00:00",
    "weekOff": false, "assignedBy": "SUP001" },
  { "id": 2, "userId": "EMP005", "shiftDate": "2026-09-02", "...": "..." }
]
```

The arithmetic that matters:

```
30 days in September
 -1 holiday (14th, not scheduled at all)
= 29 rows returned
 -4 Sundays (scheduled but weekOff: true)
= 25 WORKING DAYS
```

| Field | Effect |
|---|---|
| `weekOffDays` | Those weekdays are scheduled but flagged `weekOff` |
| `skipHolidays` | Mandatory holidays are not scheduled at all |
| `overwriteExisting` | `false` returns `409` on any day already scheduled |
| `assignedBy` | If a supervisor, they may only schedule **their own team** |

Check it visually:

```
GET  http://localhost:8080/api/shift-schedules/planner?month=2026-09&supervisorUserId=SUP001
```

```
01:MORNING 02:MORNING 03:MORNING 04:MORNING 05:MORNING 06:WO      07:MORNING
08:MORNING 09:MORNING 10:MORNING 11:MORNING 12:MORNING 13:WO      15:MORNING
16:MORNING 17:MORNING 18:MORNING 19:MORNING 20:WO      21:MORNING 22:MORNING
23:MORNING 24:MORNING 25:MORNING 26:MORNING 27:WO      28:MORNING 29:MORNING
30:MORNING
```

`WO` = weekly off. The 14th is missing entirely — that is the holiday.

One person's roster is `GET /api/shift-schedules/EMP005?fromDate=2026-09-01&toDate=2026-09-30`
and returns only what somebody planned. Add `&includeUsual=true` and the days
nobody planned are filled with the person's usual shift or weekly off, each
flagged `"defaulted": true` with no `id` (needs both dates; nothing is invented for
staff who are not on an automatic roster). The mobile app reads its own roster this
way. `MobileClientContractHttpTest` covers it.

---

## Step 5 — Load punches (DB, not API)

**There is no endpoint for attendance punches.** The eSSL device's middleware
writes rows straight into `device_logs`; this system only reads them. That is
deliberate — attendance cannot be edited by hand.

For testing, run the supplied SQL:

```bash
mysql -uroot -proot alsama < docs/testing/device_logs_EMP005_2026-09.sql
```

### The table

| Column | Type | Notes |
|---|---|---|
| `device_log_id` | bigint | Primary key. **Not auto-generated** — supply it yourself |
| `device_id` | bigint | Which reader |
| `user_id` | varchar(50) | **Must equal the employee's `userId`** |
| `log_date` | datetime | The punch instant |

A minimal manual insert:

```bash
mysql -uroot -proot alsama -e "INSERT INTO device_logs (device_log_id, device_id, user_id, log_date) VALUES (950001,1,'EMP005','2026-09-01 06:00:00'),(950002,1,'EMP005','2026-09-01 15:00:00');"
```

### What the supplied file contains

44 rows = 22 worked days, in at 06:00 and out at 15:00, except:

| Date | What | Why it is there |
|---|---|---|
| **17 Sep** | out at **18:30** | Overtime day → 11.5 worked hours, 3.5 overtime |
| **22–23 Sep** | no punches | She will apply for leave → becomes paid leave |
| **29 Sep** | no punches | Absent, no leave → becomes 1 LOP day |
| Sundays | no punches | Weekly off |
| 14 Sep | no punches | Holiday, not rostered |

### How punches are interpreted

- Window = **`entryWindowBufferMinutes` before** the shift start (default 60),
  to **`overtimeWindowMinutes` after** the scheduled end (default 240 = 4
  hours). Asymmetric on purpose: a late exit is overtime, not a missing punch.
- **First punch = in, last punch = out.**
- 4+ punches → the middle gaps are the real break. Otherwise the shift's
  `breakMinutes` applies.
- Worked = span − break. **`fullDayThresholdPercent`** of the shift = full day
  (default 75%), **`halfDayThresholdPercent`** = half day (default 40%).
- **One lone punch** = `INVALID_PUNCH`, a device error — never silently an
  absence.

`entryWindowBufferMinutes`/`fullDayThresholdPercent`/`halfDayThresholdPercent`
are `AttendanceRule` (`GET`/`PUT /api/attendance-rules`), company-scoped the
same way `SalaryRule` is (Step 0) - the defaults above are what every company
gets until it customizes its own.

---

## Step 6 — Attendance BEFORE leave

```
GET  http://localhost:8080/api/attendance/EMP005/monthly?month=2026-09
Headers: Authorization: Bearer <token>
```

**200 OK**

```json
{
  "userId": "EMP005",
  "employeeName": "Priya Kulkarni",
  "month": "2026-09",
  "workingDays": 25,
  "presentDays": 22.0,
  "absentDays": 3.0,
  "halfDays": 0,
  "leaveDays": 0.0,
  "holidayDays": 0,
  "weekOffDays": 4,
  "lateCount": 0,
  "earlyExitCount": 0,
  "invalidPunches": 0,
  "totalHours": 179.5,
  "overtimeHours": 3.5,
  "lopDays": 3.0,
  "days": [ "...one entry per rostered day..." ]
}
```

**All three absences are unpaid right now** because no leave has been approved.

Individual days from the `days` array:

```json
{ "attendanceDate": "2026-09-01", "shiftCode": "MORNING",
  "firstIn": "2026-09-01T06:00:00", "lastOut": "2026-09-01T15:00:00",
  "workingHours": 8.0, "breakHours": 1.0, "overtimeHours": 0.0,
  "lateMinutes": 0, "earlyExitMinutes": 0, "invalidPunch": false, "status": "PRESENT" }

{ "attendanceDate": "2026-09-06", "firstIn": null, "lastOut": null,
  "workingHours": 0.0, "status": "WEEKLY_OFF" }

{ "attendanceDate": "2026-09-17", "firstIn": "2026-09-17T06:00:00",
  "lastOut": "2026-09-17T18:30:00", "workingHours": 11.5,
  "overtimeHours": 3.5, "status": "PRESENT" }

{ "attendanceDate": "2026-09-29", "firstIn": null, "lastOut": null,
  "workingHours": 0.0, "status": "ABSENT" }
```

The 17th: 12.5 hours between punches − 1 hour break = **11.5 worked**, of which
**3.5 is beyond the 8-hour shift**.

### What to check, in order

| Field | If not zero |
|---|---|
| `invalidPunches` | **Fix first.** Someone badged once. A device error must not become an absence |
| `absentDays` | Genuinely absent, **or** leave not yet approved |
| `lateCount` / `earlyExitCount` | Arrival past grace / departure before shift end |

Possible `status` values: `PRESENT`, `HALF_DAY`, `ABSENT`, `ON_LEAVE`,
`WEEKLY_OFF`, `HOLIDAY`, `INVALID_PUNCH`.

The response also carries `attendanceTracked` (`true` here; `false` for a person
whose work policy is `NOT_TRACKED`, whose "days" are a preview of nothing) and
`sandwich` (the holidays and paid-leave days a sandwich rule made unpaid, empty
here). Neither changes any figure above. For a month that is still running, every
day that has not happened (and today, before a punch) reads `ABSENT` and is counted
in `absentDays`/`lopDays` - so totals read mid-month are not "so far" figures; see
README.md section 6.

---

## Step 7 — Apply for leave

Check the balance first — quotas seed themselves on first read:

```
GET  http://localhost:8080/api/leave-balances/EMP005?year=2026
```

```json
[
  { "userId": "EMP005", "leaveYear": 2026, "leaveType": "CASUAL_LEAVE",
    "quota": 12.0, "used": 0.0, "available": 12.0 },
  { "leaveType": "SICK_LEAVE",        "quota": 8.0, "used": 0.0, "available": 8.0 },
  { "leaveType": "LEAVE_WITHOUT_PAY", "quota": 0.0, "used": 0.0, "available": 0.0 }
]
```

```
POST http://localhost:8080/api/leaves
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{
  "userId": "EMP005",
  "leaveType": "CASUAL_LEAVE",
  "fromDate": "2026-09-22",
  "toDate": "2026-09-23",
  "duration": "FULL_DAY",
  "reason": "Family function"
}
```

**201 Created**

```json
{
  "id": 1,
  "userId": "EMP005",
  "employeeName": "Priya Kulkarni",
  "leaveType": "CASUAL_LEAVE",
  "fromDate": "2026-09-22",
  "toDate": "2026-09-23",
  "duration": "FULL_DAY",
  "totalDays": 2.0,
  "reason": "Family function",
  "status": "PENDING",
  "origin": "SELF_SERVICE",
  "supervisorId": "SUP001",
  "approverId": null,
  "approvalComments": null,
  "appliedAt": "2026-08-03T12:27:27.775818Z",
  "decidedAt": null
}
```

**Keep the `id`** — you need it for the next two calls. (The Postman collection
stores it in a `leaveId` variable automatically.)

Every leave response also carries `"approvalFlow"` - here `SUPERVISOR_THEN_HR`.
It is `HR_ONLY` for a population whose work policy sends leave straight to HR (the
supervisor's queue still lists the request, but endorsing it is a 400) and
`AUTO_APPROVE` for one that needs no approval (the response is already `APPROVED`).

`leaveType`: `CASUAL_LEAVE` | `SICK_LEAVE` | `LEAVE_WITHOUT_PAY`
`duration`: `FULL_DAY` | `FIRST_HALF` | `SECOND_HALF` — halves need
`fromDate == toDate`.

Rejected at this point rather than at approval: overlapping leave, a range
spanning two calendar years, a half day across dates, insufficient balance.

---

## Step 8 — Supervisor endorses

```
GET  http://localhost:8080/api/leaves/pending/SUP001
```

```json
[{ "id": 1, "userId": "EMP005", "employeeName": "Priya Kulkarni",
   "fromDate": "2026-09-22", "toDate": "2026-09-23", "status": "PENDING" }]
```

```
POST http://localhost:8080/api/leaves/1/supervisor-approve
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{ "approverId": "SUP001", "comments": "Cover arranged" }
```

**200 OK** — `"status": "SUPERVISOR_APPROVED"`.

**Balance has not moved.** This is an endorsement, not the decision. Leave it
here and the employee still loses the pay.

---

## Step 9 — HR approves

```
POST http://localhost:8080/api/leaves/1/approve
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{ "approverId": "HR001", "comments": "Approved" }
```

**200 OK** — `"status": "APPROVED"`, `"approverId": "HR001"`, `decidedAt` set.

**This is the step that consumes balance.** Only `HR` or `ADMIN` may call it.

```
GET  http://localhost:8080/api/leave-balances/EMP005?year=2026
```

```json
[{ "leaveType": "CASUAL_LEAVE", "quota": 12.0, "used": 2.0, "available": 10.0 }]
```

| Action | Balance |
|---|---|
| `POST /api/leaves/{id}/approve` | **consumed** |
| `POST /api/leaves/{id}/reject` | untouched |
| `POST /api/leaves/{id}/cancel` | **restored**, if it had been approved |

All three take the same body: `{ "approverId": "...", "comments": "..." }`.

**Backfilling instead of this whole chain:** `POST /api/leaves/hr-create`
(`LEAVE_APPROVE`) skips apply and supervisor-endorsement and goes straight
to what Step 9 just produced - `"status": "APPROVED"`, balance consumed
immediately - but with `"origin": "HR_DIRECT"` instead of `"SELF_SERVICE"`.
Same request body as Step 7's apply plus `approverId` (overwritten
server-side with the caller). Same hard-block on insufficient balance. Its
CSV bulk variant is `POST /api/leaves/bulk-import` (header:
`userId,leaveType,fromDate,toDate,duration,reason`), same
`{totalRows, successCount, failureCount, succeeded, errors}` shape as the
employee bulk import in Step 3.

---

## Step 10 — Attendance AFTER approval

The same call as step 6. This is the comparison worth seeing:

```
GET  http://localhost:8080/api/attendance/EMP005/monthly?month=2026-09
```

```json
{
  "workingDays": 25,
  "presentDays": 22.0,
  "absentDays": 1.0,
  "leaveDays": 2.0,
  "weekOffDays": 4,
  "totalHours": 179.5,
  "overtimeHours": 3.5,
  "lopDays": 1.0
}
```

| | Before | After |
|---|---|---|
| `leaveDays` | 0.0 | **2.0** |
| `absentDays` | 3.0 | **1.0** |
| `lopDays` | 3.0 | **1.0** |

```
LOP = working days − present days − approved paid leave
    = 25 − 22 − 2
    = 1        (only the 29th, where she never applied)
```

**Settle every pending leave before payroll.** Anything left `PENDING` or
`SUPERVISOR_APPROVED` costs the employee a day's pay.

---

## Step 11 — Generate payroll

```
POST http://localhost:8080/api/payroll/generate
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{
  "employeeId": "EMP005",
  "month": 9,
  "year": 2026,
  "advanceDeduction": 2000,
  "loanDeduction": 0,
  "tds": 0,
  "canteen": 450,
  "bonus": 1000,
  "incentive": 0,
  "generatedBy": "HR001"
}
```

Note `month` and `year` are **separate numbers** here, not `2026-09`.

`advanceDeduction` above is an **override**, not the only way to deduct one.
Omit it (along with `loanDeduction`, `fine` and `otherDeduction`) and payroll
recovers whatever the employee's loan/advance/fine balance schedules for the
period — see [Step 11b](#step-11b--loans-advances-and-fines) below. EMP005 has
nothing on file here, so the 2000 is taken as a one-off for this month.

**201 Created**

```json
{
  "id": 1,
  "employeeId": "EMP005",
  "month": 9,
  "year": 2026,
  "revision": 1,
  "status": "GENERATED",

  "employeeName": "Priya Kulkarni",
  "employeeCode": "EMP-005",
  "companyName": "Accusharp Industries",
  "departmentName": "Production",
  "designationName": "Senior Operator",
  "employmentStatus": "PERMANENT",
  "grossSalary": 26000.0,
  "grossSalaryWage": 22050.0,
  "pfBasic": 9000.0,

  "daysInMonth": 30,
  "workingDays": 25,
  "presentDays": 22.0,
  "paidLeaveDays": 2.0,
  "lopDays": 1.0,
  "payableDays": 24.0,
  "totalHours": 179.5,
  "overtimeHours": 3.5,
  "perDay": 1040.0,
  "perHour": 130.0,

  "earnBasicDA": 12480.0,
  "earnHra": 4992.0,
  "earnConveyance": 1248.0,
  "earnEducation": 1248.0,
  "earnMedical": 1200.0,
  "earnOther": 0.0,
  "bonus": 1000.0,
  "incentive": 0.0,
  "otAllowance": 455.0,
  "earnGrossSalary": 21168.0,
  "totalEarnings": 22623.0,

  "pf": 1080.0,
  "earnPf": 8640.0,
  "pfDeduction": 1036.8,
  "esic": 93.6,
  "professionalTax": 200.0,
  "tds": 0.0,
  "advanceDeduction": 2000.0,
  "loanDeduction": 0.0,
  "fine": 0.0,
  "otherDeduction": 0.0,
  "canteen": 450.0,
  "lopDeduction": 882.0,
  "totalDeduction": 3780.4,

  "advanceOpeningBalance": 0.0,
  "advanceClosingBalance": 0.0,
  "loanOpeningBalance": 0.0,
  "loanClosingBalance": 0.0,
  "fineOpeningBalance": 0.0,
  "fineClosingBalance": 0.0,
  "otherOpeningBalance": 0.0,
  "otherClosingBalance": 0.0,
  "recoveryCarriedForward": 0.0,

  "netSalary": 18842.6,

  "ruleBasicDaPercent": 50.0,
  "rulePfPercent": 12.0,
  "ruleEsicPercent": 0.75,
  "ruleRecoveryMinimumNetPercent": 0.0,
  "generatedAt": "2026-08-03T12:27:48.034809Z",
  "generatedBy": "HR001"
}
```

### Where every number came from

**`payableDays` = 24** — 25 working days − 1 LOP day.

**Earnings prorated 24/25:**

```
earnBasicDA = 13000 × 24/25 = 12480
earnHra     =  5200 × 24/25 =  4992
```

**`otAllowance` = 455** — `perDay` = 26000 ÷ 25 = 1040; `perHour` = 1040 ÷ 8 =
130; 3.5 h × 130 × 1.0 multiplier = 455. Paid only because
`overtimeEligible: true`.

**`pfDeduction` = 1036.80** — PF basic 9000 prorated to `earnPf` 8640 (24/25),
then 12%. PF is charged on the **prorated** basic. The `pf` field (1080 = full
month) is informational.

**`esic` = 93.60** — ESIC applies to earned `basicDA`, not the full earned
gross: 12480 is well under the 21000 ceiling, so 0.75% × 12480 = 93.60. (Her
earned gross of 22623 *is* above the ceiling, but that no longer matters -
only `earnBasicDA` is compared to it.)

**`professionalTax` = 200** — gross 26000 is above the 10001 slab threshold.

**`lopDeduction` = 882 is NOT subtracted.** Earnings were already reduced from
25 days to 24. Subtracting it again would charge her twice for the same day —
it appears purely so the employee can see what the missing day cost.

```
netSalary = totalEarnings − totalDeduction
          = 22623.00 − 3780.40
          = 18842.60
```

## Step 11b — Loans, advances and fines

Everything above deducted a number you typed. A loan cannot work that way —
somebody has to remember the balance, and nobody does. Raise it once instead:

```
POST http://localhost:8080/api/recoveries
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{
  "employeeId": "EMP005",
  "type": "LOAN",
  "principalAmount": 60000,
  "tenureMonths": 12,
  "issuedOn": "2026-09-01",
  "reason": "Home repair"
}
```

**201 Created** — `installmentAmount` 5000, `outstandingAmount` 60000, and
because a loan starts recovering the month *after* disbursement, `startMonth`
10 / `startYear` 2026. The issue operation does not require attendance or
payroll, and accepts past/current/future `issuedOn` dates. Supply
`startMonth` and `startYear` together to choose the issue month or a later
period; an incomplete pair or a start before the issue month returns 400.
Issuing after payroll leaves that payroll snapshot unchanged. The next
eligible generation or explicit regeneration applies the schedule.

Now generate October attendance and review the full month, then generate or
regenerate October with **no amounts at all** in the body:

```json
{ "employeeId": "EMP005", "month": 10, "year": 2026, "generatedBy": "HR001" }
```

and the payroll comes back carrying:

```json
{
  "loanDeduction": 5000.0,
  "loanOpeningBalance": 60000.0,
  "loanClosingBalance": 55000.0,
  "recoveryCarriedForward": 0.0
}
```

Check the balance any time:

```
GET http://localhost:8080/api/recoveries/employee/EMP005/statement
GET http://localhost:8080/api/recoveries/employee/EMP005/schedule?month=10&year=2026
```

The statement carries the ledger behind the balance. Regenerate October and
watch it grow a `REVERSAL` between the two `REPAYMENT` rows — that is what
stops a regeneration collecting the same instalment twice, and it is worth
seeing once by hand:

```
ISSUE      60000  →  60000
REPAYMENT   5000  →  55000
REVERSAL    5000  →  60000
REPAYMENT   5000  →  55000
```

Two behaviours worth trying deliberately:

- **A fine bigger than the month can pay.** Send `"fine": 400000` on a
  generate. Net salary floors at 0, the affordable part is deducted, and the
  rest comes back as a new `FINE` recovery starting next month —
  `recoveryCarriedForward` on the payroll says how much.
- **Skipping an instalment.** Send `"loanDeduction": 0` explicitly. That is an
  instruction, not an absent field: the month is skipped and the balance does
  not move. Omitting the field entirely does the opposite — it takes the
  scheduled 5000.

### Whole company at once

```
POST http://localhost:8080/api/payroll/generate-all?month=9&year=2026
Headers: Authorization: Bearer <token>
Body:    none
```

(`generatedBy` is not a query parameter here - like every other actor field in
this document, it's always the caller from the bearer token.)

Skips anyone already generated, so it is safe to re-run. Scheduled loans,
advances, fines and other recoveries apply automatically when their request
fields are omitted. Bonus, incentive, TDS and canteen default to zero; use a
single-employee or CSV run when those amounts differ by employee.

---

## Step 12 — Salary slip

```
GET  http://localhost:8080/api/salary-slips/EMP005?month=9&year=2026
```

**200 OK**

```json
{
  "companyName": "Accusharp Industries",
  "employeeId": "EMP005",
  "employeeCode": "EMP-005",
  "employeeName": "Priya Kulkarni",
  "departmentName": "Production",
  "designationName": "Senior Operator",
  "period": "September 2026",
  "attendance": {
    "daysInMonth": 30, "workingDays": 25, "presentDays": 22.0,
    "paidLeaveDays": 2.0, "lopDays": 1.0, "payableDays": 24.0,
    "totalHours": 179.5, "overtimeHours": 3.5
  },
  "earnings": [
    { "label": "Basic + DA",            "amount": 12480.0 },
    { "label": "HRA",                   "amount": 4992.0 },
    { "label": "Conveyance Allowance",  "amount": 1248.0 },
    { "label": "Education Allowance",   "amount": 1248.0 },
    { "label": "Medical Allowance",     "amount": 1200.0 },
    { "label": "Overtime Allowance",    "amount": 455.0 },
    { "label": "Bonus",                 "amount": 1000.0 }
  ],
  "deductions": [
    { "label": "Provident Fund",   "amount": 1036.8 },
    { "label": "ESIC",             "amount": 93.6 },
    { "label": "Professional Tax", "amount": 200.0 },
    { "label": "Advance",          "amount": 2000.0 },
    { "label": "Canteen",          "amount": 450.0 }
  ],
  "totalEarnings": 22623.0,
  "totalDeductions": 3780.4,
  "netSalary": 18842.6,
  "netSalaryInWords": "Eighteen Thousand Eight Hundred and Forty Two Rupees and Sixty Paise Only",
  "revision": 1,
  "generatedAt": "2026-08-03T12:27:48.034809Z"
}
```

Zero-value lines are omitted from `earnings` and `deductions`.

### Printable slip

```
GET  http://localhost:8080/api/salary-slips/EMP005/print?month=9&year=2026
```

Returns `text/html`. **Open this one in a browser**, not Postman — then print or
save as PDF.

### CSV export

```
GET  http://localhost:8080/api/salary-slips/export?month=9&year=2026
```

```csv
employeeId,employeeCode,employeeName,department,designation,workingDays,presentDays,paidLeaveDays,lopDays,payableDays,totalEarnings,totalDeductions,netSalary
EMP005,EMP-005,Priya Kulkarni,Production,Senior Operator,25,22.0,2.0,1.0,24.0,22623.00,3780.40,18842.60
```

---

## Step 13 — Reports

**Watch the month format** — attendance reports take `month=2026-09`, payroll
reports take `month=9&year=2026`.

```
GET  http://localhost:8080/api/reports/attendance/overtime?month=2026-09
```

```json
[{ "userId": "EMP005", "employeeName": "Priya Kulkarni",
   "date": "2026-09-30", "detail": "3.50 overtime hour(s)" }]
```

```
GET  http://localhost:8080/api/reports/attendance/lop?month=2026-09
GET  http://localhost:8080/api/reports/statutory/pf?month=9&year=2026
```

```json
[{ "userId": "EMP005", "detail": "1.0 LOP day(s)" }]

[{ "userId": "EMP005", "employeeName": "Priya Kulkarni",
   "base": 8640.0, "amount": 1036.8 }]
```

Reports only aggregate what attendance and payroll recorded — they never
recalculate, so a report can never disagree with a payslip.

| Report | URL |
|---|---|
| Employee master | `/api/reports/employees` (every `EmployeeResponse` field - the frontend's Reports → Employee Master page exports this straight to CSV) |
| Monthly attendance | `/api/reports/attendance/monthly?month=2026-09` |
| Late coming | `/api/reports/attendance/late-coming?month=2026-09` |
| Absent | `/api/reports/attendance/absent?month=2026-09` |
| Overtime | `/api/reports/attendance/overtime?month=2026-09` |
| LOP | `/api/reports/attendance/lop?month=2026-09` |
| Leave balances | `/api/reports/leave-balances?year=2026` |
| Payroll | `/api/reports/payroll?month=9&year=2026` |
| By department | `/api/reports/payroll/by-department?month=9&year=2026` |
| By company | `/api/reports/payroll/by-company?month=9&year=2026` |
| PF | `/api/reports/statutory/pf?month=9&year=2026` |
| Professional tax | `/api/reports/statutory/professional-tax?month=9&year=2026` |
| ESIC | `/api/reports/statutory/esic?month=9&year=2026` |
| Dashboard | `/api/dashboard?asOf=2026-09-15` |

---

## Step 14 — Correct a mistake

The canteen amount should have been ₹300. Running generate again is refused:

```
POST http://localhost:8080/api/payroll/generate
{ "employeeId": "EMP005", "month": 9, "year": 2026 }
```

**409 Conflict**

```json
{
  "timestamp": "2026-08-03T12:27:48.202358Z",
  "status": 409,
  "error": "Conflict",
  "message": "Payroll already generated for EMP005 for 9/2026 - use the regenerate endpoint",
  "path": "/api/payroll/generate"
}
```

Use regenerate:

```
POST http://localhost:8080/api/payroll/regenerate
Headers: Authorization: Bearer <token>, Content-Type: application/json
```

```json
{
  "employeeId": "EMP005",
  "month": 9,
  "year": 2026,
  "advanceDeduction": 2000,
  "canteen": 300,
  "bonus": 1000,
  "generatedBy": "HR001"
}
```

**200 OK** — `"revision": 2`, `"canteen": 300.0`, `"netSalary": 18992.6`.

```
GET  http://localhost:8080/api/payroll/employee/EMP005/revisions?month=9&year=2026
```

```json
[
  { "id": 2, "revision": 2, "status": "GENERATED",  "canteen": 300.0, "netSalary": 18992.6 },
  { "id": 1, "revision": 1, "status": "SUPERSEDED", "canteen": 450.0, "netSalary": 18842.6 }
]
```

**Revision 1 was not overwritten.** If someone asks in March why September's
slip said ₹18,842.60, the record is still there.

The same protection runs the other way: each payroll row snapshots the salary
structure and rule percentages at generation time, so a raise in October never
changes September's payslip.

---

## Error responses

Every failure returns the same shape.

**400 — validation.** All field failures in one message:

```json
{
  "timestamp": "2026-08-03T12:27:48.281697Z",
  "status": 400,
  "error": "Bad Request",
  "message": "employeeCode: must not be blank; otherAllowance: must not be null; userId: must not be blank; medicalAllowance: must not be null; grossSalary: must be greater than 0; status: must not be null; employeeName: must not be blank; pfBasic: must not be null",
  "path": "/api/employees"
}
```

**400 — supervisor acting outside their team:**

```json
{ "status": 400, "error": "Bad Request",
  "message": "Supervisor SUP001 does not manage employee HR001",
  "path": "/api/shift-schedules" }
```

**400 — business rules**, e.g. `"An open or approved leave already covers part
of this range"`, `"Final leave approval requires the HR or ADMIN role"`,
`"A half day leave must start and end on the same date"`.

**404 — not found:**

```json
{ "status": 404, "error": "Not Found",
  "message": "Employee not found: userId NOPE",
  "path": "/api/employees/by-user-id/NOPE" }
```

**409 — conflict:** duplicate code, or a payroll period already generated.

| Status | Meaning |
|---|---|
| `400` | Validation or a business rule — the message says which |
| `404` | Referenced record does not exist |
| `409` | Duplicate code, or payroll period already generated |
| `500` | Genuine bug — check the application log |

---

## Useful SQL

Check punches actually landed:

```bash
mysql -uroot -proot alsama -e "SELECT user_id, DATE(log_date) d, COUNT(*) punches, MIN(log_date) first_in, MAX(log_date) last_out FROM device_logs WHERE user_id='EMP005' GROUP BY user_id, DATE(log_date) ORDER BY d;"
```

Find device ids that do not match any employee — the classic cause of "this
person shows zero attendance":

```bash
mysql -uroot -proot alsama -e "SELECT DISTINCT d.user_id FROM device_logs d LEFT JOIN employee e ON e.user_id = d.user_id WHERE e.id IS NULL;"
```

Find days with an odd punch count (the ones that become `INVALID_PUNCH`):

```bash
mysql -uroot -proot alsama -e "SELECT user_id, DATE(log_date) d, COUNT(*) c FROM device_logs GROUP BY user_id, DATE(log_date) HAVING c % 2 <> 0 ORDER BY d;"
```

Check the roster:

```bash
mysql -uroot -proot alsama -e "SELECT user_id, shift_date, week_off FROM emp_attendance_shift WHERE user_id='EMP005' ORDER BY shift_date;"
```

Reset just this employee's test data and start again:

```bash
mysql -uroot -proot alsama -e "DELETE FROM payroll WHERE employee_id='EMP005'; DELETE FROM leave_request WHERE user_id='EMP005'; DELETE FROM leave_balance WHERE user_id='EMP005'; DELETE FROM emp_monthly_attendance_summary WHERE user_id='EMP005'; DELETE FROM emp_attendance_shift WHERE user_id='EMP005'; DELETE FROM device_logs WHERE user_id='EMP005';"
```

Wipe everything and re-seed from scratch:

```bash
mysql -uroot -proot -e "DROP DATABASE alsama; CREATE DATABASE alsama;"
```

### Table names

| Table | Holds |
|---|---|
| `company`, `department`, `designation` | Masters |
| `employee` | Employee master, `user_id` is the business key |
| `shift` | Shift definitions |
| `emp_attendance_shift` | The roster: one row per employee per day |
| `device_logs` | **Raw punches — written by the device, read-only here** |
| `holiday` | Company calendar |
| `leave_request`, `leave_balance` | Leave |
| `emp_monthly_attendance_summary` | Cached monthly rollup, recomputed on read |
| `salary_rule` | The single config row (`id = 1`) |
| `payroll` | Immutable payroll snapshots, one per revision |

---

## Full endpoint list

Masters follow standard REST — `POST` create, `PUT /{id}` update, `GET /{id}`,
`GET` list, `DELETE /{id}`.

| Module | Base path |
|---|---|
| Companies | `/api/companies` |
| Departments | `/api/departments` |
| Designations | `/api/designations` |
| Categories | `/api/categories` (employee grade - Worker/Supervisor/Manager/Director/...) |
| Employees | `/api/employees` (+ `POST /bulk-import` [`?format=csv` for a credentials sheet], `POST /{id}/salary-revision`, `GET /{id}/salary-revisions`) |
| Shift master | `/api/shifts` |
| Shift scheduling | `/api/shift-schedules` (+ `POST /bulk/varied`, `POST /bulk/csv`) |
| Attendance | `/api/attendance` |
| Attendance rules | `/api/attendance-rules` |
| Holidays | `/api/holidays` |
| Leave | `/api/leaves` (+ `POST /hr-create`, `POST /bulk-import`) |
| Leave balances | `/api/leave-balances` |
| Salary rules | `/api/salary-rules` |
| Payroll | `/api/payroll` (+ `POST /bulk-generate`, `GET /debug`) |
| Salary slips | `/api/salary-slips` |
| Reports | `/api/reports` |
| Dashboard | `/api/dashboard` |

### Beyond the walkthrough

```
POST /api/shift-schedules/auto-rotate
{ "userIds": ["EMP001","EMP002","EMP005"],
  "shiftCycle": ["MORNING","EVENING","NIGHT"],
  "fromDate": "2026-10-01", "toDate": "2026-10-31",
  "rotationDays": 7, "weekOffDays": ["SUNDAY"],
  "skipHolidays": true, "assignedBy": "SUP001" }

POST /api/shift-schedules/copy-month
{ "userIds": ["EMP005"], "sourceMonth": "2026-09",
  "targetMonth": "2026-10", "overwriteExisting": false, "assignedBy": "SUP001" }

POST /api/shift-schedules/swap
{ "firstUserId": "EMP001", "secondUserId": "EMP005",
  "shiftDate": "2026-10-12", "assignedBy": "SUP001" }

POST /api/shift-schedules/holiday-override?month=2026-10

PATCH /api/employees/EMP005/supervisor?supervisorUserId=SUP001
GET   /api/employees/SUP001/team
PUT   /api/leave-balances/EMP005?year=2026&leaveType=CASUAL_LEAVE&quota=15
POST  /api/attendance/summaries/refresh?month=2026-09

PUT  /api/employees/5/salary-structure
{ "basicDA": 13500, "hra": 5400, "conveyanceAllowance": 1350, "educationAllowance": 1350 }
POST /api/employees/5/salary-structure/regenerate
POST /api/employees/salary-structure/regenerate-all

POST /api/employees/5/salary-revision
{ "newGrossSalary": 28000, "effectiveDate": "2026-09-01", "reason": "ANNUAL_INCREMENT" }
GET  /api/employees/5/salary-revisions
```

See [Step 2](#step-2--create-the-employee)'s "Manual salary structure override
and regenerate" and "Salary revision" for what each of these does and why.

### Employment types

| Method | Path | Permission |
|---|---|---|
| GET | `/api/employment-types` | `EMPLOYMENT_TYPE_READ` |
| GET | `/api/employment-types/{id}` | `EMPLOYMENT_TYPE_READ` |
| POST | `/api/employment-types/seed-defaults` | `EMPLOYMENT_TYPE_MANAGE` |
| POST | `/api/employment-types` | `EMPLOYMENT_TYPE_MANAGE` |
| PUT | `/api/employment-types/{id}` | `EMPLOYMENT_TYPE_MANAGE` |
| DELETE | `/api/employment-types/{id}` | `EMPLOYMENT_TYPE_MANAGE` |

### Attendance policy

| Method | Path | Permission |
|---|---|---|
| GET | `/api/attendance-policy/rules` | `ATTENDANCE_POLICY_READ` |
| POST | `/api/attendance-policy/rules` | `ATTENDANCE_POLICY_MANAGE` |
| DELETE | `/api/attendance-policy/rules/{id}` | `ATTENDANCE_POLICY_MANAGE` |
| GET | `/api/attendance-policy/effective?userId=&date=` | `ATTENDANCE_POLICY_READ` |
| POST | `/api/attendance-policy/preview` | `ATTENDANCE_POLICY_MANAGE` |

### Bulk & CSV endpoints

All five below share one response shape - `{totalRows, successCount,
failureCount, succeeded: [...], errors: [{rowNumber, identifier, message}]}` -
because every row is attempted independently: one bad row (a duplicate code,
an unknown employee, a period already generated) fails only that row and
shows up in `errors`, it never aborts the rest of the batch. The four
`multipart/form-data` ones need Postman's **Body → form-data**, key `file`,
type **File** — not raw JSON.

```
POST /api/employees/bulk-import                            (multipart, key "file")
Header row: userId,employeeCode,employeeName,companyId,departmentId,designationId,categoryId,
            supervisorUserId,joiningDate,dateOfBirth,gender,status,recordStatus,role,email,phone,
            uanNo,esicIpNo,bankAccountNo,bankIfscNo,
            grossSalary,pfBasic,medicalAllowance,otherAllowance,overtimeEligible,
            basicDA,hra,conveyanceAllowance,educationAllowance
Required: userId, employeeCode, employeeName, status, grossSalary, pfBasic,
          medicalAllowance, otherAllowance. Same admin-escalation guard and
          one-time temporaryPassword-per-row as Step 2. categoryId, gender,
          uanNo, esicIpNo, bankAccountNo and bankIfscNo may all be left blank.
          The basicDA/hra/conveyanceAllowance/educationAllowance columns are
          optional and only make sense together - fill in all four on a
          row to use those exact values instead of deriving them, leave all
          four blank to derive as usual, filling in only some fails that row.
          Numeric columns tolerate Excel-style formatting - "41,000.00",
          "₹ 41,000.00" and "$15,000.00" all parse fine, only genuinely
          non-numeric text fails (EmployeeCsvParserTest).

POST /api/employees/bulk-import?format=csv                  (multipart, key "file")
Same import, but returns a downloadable text/csv credentials sheet
(userId,employeeCode,employeeName,temporaryPassword) for the rows that
succeeded, instead of the JSON body above - the practical way to hand out
50-500 temporary passwords with no email/SMS infrastructure to send them
automatically. See SECURITY.md's Phase 11.

POST /api/shift-schedules/bulk/varied                       (JSON — each entry its own shift, unlike /bulk)
{ "assignments": [
    { "userId": "EMP001", "shiftDate": "2026-10-01", "shiftCode": "MORNING", "weekOff": false },
    { "userId": "EMP003", "shiftDate": "2026-10-01", "shiftCode": "NIGHT",   "weekOff": false }
] }

POST /api/shift-schedules/bulk/csv                           (multipart, key "file")
Header row: userId,shiftDate,shiftCode,weekOff

POST /api/payroll/bulk-generate?month=9&year=2026&regenerate=false   (multipart, key "file")
Header row: employeeId,bonus,incentive,tds,advanceDeduction,loanDeduction,canteen
Only employeeId is required; every amount defaults to 0. regenerate=true
recomputes an already-generated row as a new revision instead of erroring it.
Amount columns tolerate the same Excel-style formatting as the employee
import above (commas, ₹/$, stray whitespace).

POST /api/leaves/bulk-import                                (multipart, key "file")
Header row: userId,leaveType,fromDate,toDate,duration,reason
Required: userId, leaveType, fromDate, toDate. duration defaults to FULL_DAY
          when blank; reason is optional. Each row runs the same path as
          POST /api/leaves/hr-create - already APPROVED, balance consumed
          immediately, same hard-block on insufficient balance. Requires
          LEAVE_APPROVE.

GET /api/payroll/debug?month=9&year=2026
Same rows /api/payroll?month=&year= returns, plus liveGrossSalary/livePfBasic/
liveRuleBasicDaPercent/liveRulePfPercent/liveRuleEsicPercent read fresh at
request time, and masterDataDrifted/ruleDrifted booleans - true means the
employee's salary or the company's SalaryRule changed after this payroll was
generated. Use this instead of /api/payroll when a net salary looks wrong and
you need to see every input the calculation used, not just the outputs.
```

---

## Attendance policy rules

Per-population attendance policy - the rules that decide when a late arrival
costs half a day. Full behaviour in [Attendance.md](Attendance.md) section 11.

Requires `ATTENDANCE_POLICY_READ` / `ATTENDANCE_POLICY_MANAGE` (HR and ADMIN).

### See what applies to somebody today

```
GET /api/attendance-policy/effective?userId=SE10012&date=2026-09-15
```

Start here for any "why did this day come out like that" question. It returns,
for every rule type, the rule that won, **why**, and the rules it beat - plus
the company-wide `AttendanceRule` thresholds the policy sits on top of, so the
answer is in one place even though two tables produce it.

```json
{
  "userId": "SE10012", "categoryCode": "STAFF", "employmentType": "PERMANENT",
  "base": {"entryWindowBufferMinutes": 60, "fullDayThresholdPercent": 75.00,
           "halfDayThresholdPercent": 40.00},
  "rules": [
    {"ruleType": "LATE_ARRIVAL", "evaluationScope": "DAY",
     "applied": {"label": "LATE_ARRIVAL v1 scoped CATEGORY=STAFF", "version": 1,
                 "params": "{\"graceMinutes\":15,\"penaltyStatus\":\"HALF_DAY\"}"},
     "appliedBecause": "most specific match: CATEGORY=STAFF",
     "beaten": [{"label": "LATE_ARRIVAL v1 scoped COMPANY"}]}
  ]
}
```

`applied: null` with `appliedBecause: "no rule of this type is configured..."`
means today's built-in behaviour applies. If it instead says the most specific
match is **disabled**, that population has been deliberately opted out.

### Preview before you save — do this every time

```
POST /api/attendance-policy/preview
{
  "month": "2026-09",
  "rules": [
    {"scope": "CATEGORY", "scopeRef": "STAFF", "ruleType": "LATE_ARRIVAL",
     "effectiveFrom": "2026-09-01", "enabled": true,
     "params": {"graceMinutes": 15, "penaltyStatus": "HALF_DAY"}}
  ]
}
```

Re-evaluates that real month under the proposed rules and returns the diff
**without writing anything**:

```json
{"month": "2026-09", "employeesEvaluated": 14, "employeesAffected": 3,
 "lopDelta": 1.5, "overtimeHoursDelta": 0.00,
 "warnings": [],
 "employees": [
   {"userId": "SE10012", "lopBefore": 0.0, "lopAfter": 1.0, "lopDelta": 1.0,
    "dayChanges": [{"date": "2026-09-03", "before": "PRESENT", "after": "HALF_DAY",
                    "reason": "HALF_DAY: in 09:16, 1 min beyond a 15 min grace..."}],
    "monthOutcomes": []}]}
```

**`lopDelta` is the number to read.** It is how many days of pay this rule set
takes off the company for one month. `warnings` flags the dangerous cases - an
`ABSENT` lateness penalty, a rule set that changes nothing (usually a typo'd
`scopeRef`), a delta big enough to want a second opinion.

### Save a rule

```
POST /api/attendance-policy/rules
{"scope": "CATEGORY", "scopeRef": "STAFF", "ruleType": "LATE_ARRIVAL",
 "effectiveFrom": "2026-09-01", "enabled": true,
 "params": {"graceMinutes": 15, "penaltyStatus": "HALF_DAY"},
 "notes": "Board decision, Aug 2026"}
```

`scopeRef` is a `userId` for `EMPLOYEE`, an `EmployeeStatus` name for
`EMPLOYMENT_TYPE`, and a **code** for `CATEGORY`/`DEPARTMENT`/`DESIGNATION`.
Omit it for `COMPANY`.

**There is no PUT.** Posting the same scope and type again with a later
`effectiveFrom` appends v2; the chain is the history. To stop a rule applying,
append a version with `enabled: false`.

```
GET    /api/attendance-policy/rules?ruleType=LATE_ARRIVAL&scope=CATEGORY
DELETE /api/attendance-policy/rules/{id}     # only if effectiveFrom is still in the future
```

### The errors you will actually hit

| Body | Status | Means |
|---|---|---|
| `params do not match LATE_ARRIVAL: Unrecognized field "graceMins"` | 400 | Typo in a parameter name. Deliberately strict - a silently ignored field would run the rule on a zero grace |
| `no employee in this company has CATEGORY 'STAF'` | 400 | The rule would never have matched anybody |
| `effectiveFrom 2026-08-01 falls inside a locked period (2026-08 is paid for 14 employee(s)...)` | 400 | Back-dating into a paid month. Unlock it, or date the rule later |
| `...took effect on 2026-09-01 and may have priced days already` | 400 | Delete refused. Append a disabled version instead |
| `invalid LATE_MARK_ACCUMULATION params: occurrencesPerPenalty must be greater than or equal to 1` | 400 | A divisor of zero, caught on write rather than during payroll |

### Test suites

| Suite | Covers |
|---|---|
| `AttendancePolicyResolverTest` | Precedence with employee/category/department/company all matching; version-in-force-on-date; disabled-specific-beats-enabled-general |
| `DayPolicyEvaluatorTest` | Every day rule at its boundary - exactly 15 minutes late, exactly 240 worked minutes, exactly 30 overtime minutes, the lone punch at exactly the grace - plus rule ordering and the monotonicity invariant |
| `MonthPolicyEvaluatorTest` | The 60th minute of budget, the 3rd and 6th late mark, order-independence, the double-jeopardy guard |
| `AttendancePolicyEngineTest` | End to end through a real generation run - **including `noRulesConfiguredChangesNothing`, the regression test the whole feature depends on** - plus idempotency and the LOP clamp |
| `AttendancePolicyHttpTest` | Permissions, cross-company 404s, append-only versioning, the back-dating guard, every validation message above |

## Employment types

How a population is paid — the seven behaviours that used to be hardcoded per
`EmployeeStatus`. Requires `EMPLOYMENT_TYPE_READ` / `EMPLOYMENT_TYPE_MANAGE`
(HR and ADMIN only — this decides pay computation, so it sits with
`SALARY_RULE_*` rather than with the master-data reads).

### Start from today's behaviour

```
POST /api/employment-types/seed-defaults
```

Creates four types — `PERMANENT`, `DAY_WISE`, `CONTRACT`, `INTERN` — carrying
exactly what the enum hardcodes today. Idempotent, and it never overwrites a
type you have already customised. Nothing changes until you assign one to
somebody.

### Define your own

```
POST /api/employment-types
{"typeCode": "DAY_WISE_24", "typeName": "Day wise, 24-day base",
 "payBasis": "PER_ATTENDED_DAY", "payableDaysCap": 24,
 "lopApplies": false, "paidLeaveAddsPayableDays": false,
 "overtimeBasis": "MONTHLY_TOTAL_HOURS", "paidLeaveEarnsOvertime": true,
 "segmentedRevisionEarnings": false, "autoRosterDefaultShift": false,
 "active": true}
```

| Field | What it changes |
|---|---|
| `payBasis` | `PER_ATTENDED_DAY` (paid for days attended, against a fixed base) or `PER_CALENDAR_DAY_LESS_LOP` (salaried for the whole month, less LOP) |
| `payableDaysCap` | The fixed base — the 26. **Null inherits `salaryRule.dayWiseDaysInMonth`**; set it only to give this type a different base from the rest of the company |
| `lopApplies` | Whether attendance shortfalls become loss of pay |
| `paidLeaveAddsPayableDays` | Whether approved paid leave earns a share of the fixed structure |
| `overtimeBasis` | `MONTHLY_TOTAL_HOURS` (`totalHours − min(presentDays, cap) × standardHoursPerDay`) or `PER_DAY_SHIFT_EXCESS` (the attendance engine's daily-summed value) |
| `paidLeaveEarnsOvertime` | Whether paid leave adds its own hours to overtime |

### Assign it

```
PUT /api/employees/{id}
{ ..., "employmentTypeId": 3 }
```

**Until this is set, the employee is paid by the legacy `status` enum, exactly
as before.** That is deliberate — adoption is per employee, so you can move a
few people, run a payroll, compare it against last month, and widen from there.

### Refused

| Body | Status | Why |
|---|---|---|
| `a PER_ATTENDED_DAY type cannot also apply loss of pay` | 400 | Attendance already decides what is paid; LOP would deduct the same absence twice |
| `payableDaysCap applies only to a PER_ATTENDED_DAY type` | 400 | A calendar-day type prorates against the month's own length |
| `employment type code 'X' already exists` | 400 | Per-company codes must be unique, shared catalog included |
| `is assigned to N employee(s) and cannot be deleted` | 400 | Set `active: false` — deleting would orphan their payroll history |

### Test suites

| Suite | Covers |
|---|---|
| `EmploymentTypePayrollTest` | **`noEmploymentTypeFallsBackToTheLegacyEnum`** — the regression this feature depends on — plus a seeded type paying identically to the enum it replaces, and per-type caps changing both proration and the overtime baseline |
| `EmploymentTypeHttpTest` | Seeding idempotency, cross-company 404s, HR/ADMIN-only access, and every validation above |

## Before you rely on this

Authentication and authorization both exist now (JWT bearer tokens,
permission-based `@PreAuthorize` on every endpoint, multi-tenant company
isolation, self-service scoping) - see [SECURITY.md](SECURITY.md) for the
full picture, including what's still genuinely open: dynamic/admin-editable
roles, a real forgot-password email flow, audit log retention tooling, and
full audit coverage of every sensitive action.

Also: set `hrms.seed.enabled=false` and remove the demo employees before loading
real data.
