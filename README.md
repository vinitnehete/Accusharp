# Accusharp HRMS - User Guide

A Human Resource Management System covering the full employee lifecycle: org
masters, supervisor mapping, shift scheduling, biometric attendance, leave,
loss of pay, payroll, salary slips, reports and a dashboard.

| Doc | Read it when |
|---|---|
| **[WALKTHROUGH.md](WALKTHROUGH.md)** | **Start here.** One complete cycle for one employee, explained |
| **[TESTING.md](TESTING.md)** | You want every URL, header, body and response to test in Postman + SQL |
| **README.md** (this file) | Day-to-day reference |
| **[Attendance.md](Attendance.md)** | The full attendance engine: rules, punch windows, generation, corrections, locking |
| **[ARCHITECTURE.md](ARCHITECTURE.md)** | How it is built and why |
| **[SECURITY.md](SECURITY.md)** | Login, JWT, password hashing, what is and isn't protected yet |
| **[../SYSTEM_OVERVIEW.md](../SYSTEM_OVERVIEW.md)** | The whole system on one page: diagrams, security model, data model, configuration |
| **[../Fable-Finding.md](../Fable-Finding.md)** | Open security, pay and feature gaps found on 14 November 2026 |

Ready-to-use test assets: a [Postman collection](docs/testing/Accusharp-HRMS.postman_collection.json)
(71 requests, 10 ordered folders), [punch SQL](docs/testing/device_logs_EMP005_2026-09.sql)
and a [missing-punch scenario](docs/testing/device_logs_EMP005_missing_out_punch.sql).

- **Stack**: Java 21, Spring Boot 4.1.0, PostgreSQL, Lombok
- **Base URL**: `http://localhost:8080`
- **Commands** below assume you are in the workspace folder that holds `Accusharp/`
  (this project), `Accusharpfrontend/` and `AccusharpMobile/`.
- **Clients**: the React web app (`Accusharpfrontend/`) and the Muster mobile app
  (`AccusharpMobile/`, Expo) - employees and supervisors only. Both read the same
  API; what the mobile app depends on beyond the web app is listed in
  [ARCHITECTURE.md](ARCHITECTURE.md#mobile-client-the-contract-it-relies-on).

---

## Contents

1. [Starting the application](#1-starting-the-application)
2. [The order everything happens in](#2-the-order-everything-happens-in)
3. [One-time setup](#3-one-time-setup)
4. [Every month: schedule shifts](#4-every-month-schedule-shifts)
5. [Biometric punches](#5-biometric-punches)
6. [Check attendance](#6-check-attendance)
7. [Leave](#7-leave)
8. [Run payroll](#8-run-payroll)
9. [Loans, advances and fines](#9-loans-advances-and-fines)
10. [Salary slips](#10-salary-slips)
11. [Reports and dashboard](#11-reports-and-dashboard) (incl. [contractor reports](#111-contractor-attendance-reports))
12. [Full API reference](#12-full-api-reference)
13. [Troubleshooting](#13-troubleshooting)
14. [Before going live](#14-before-going-live)

---

## 1. Starting the application

### With PostgreSQL (default)

Create the database first, then provide the connection and application secrets.
PostgreSQL does not create a missing database from a JDBC connection URL.

```bash
createdb alsama
export SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/alsama
export DB_USERNAME=postgres
export DB_PASSWORD='your-password'
export JWT_SECRET='at-least-32-bytes-of-random-secret-material'
export APP_ENCRYPTION_KEY="$(openssl rand -base64 32)"
export HRMS_SEED_PLATFORM_OWNER_PASSWORD='choose-a-strong-initial-password'
export APP_TRUSTED_PROXIES=''
cd Accusharp && ./mvnw spring-boot:run
```

### Without PostgreSQL (in-memory H2)

Good for trying things out. Everything is wiped on restart.

`./mvnw spring-boot:run -Dspring-boot.run.profiles=h2` does **not** work: the build
keeps H2 out of the packaged jar and the same exclusion applies to `spring-boot:run`
("Cannot load driver class org.h2.Driver"). Run from the compiled classes instead:

```bash
cd Accusharp
./mvnw -q -DskipTests compile dependency:build-classpath \
  -Dmdep.outputFile=cp.txt -Dmdep.includeScope=runtime
JWT_SECRET="$(openssl rand -hex 32)" \
HRMS_SEED_PLATFORM_OWNER_PASSWORD='choose-a-strong-initial-password' \
APP_TRUSTED_PROXIES= \
java -cp "target/classes:$(cat cp.txt)" com.accusharp.hrms.HrmsApplication \
  --spring.profiles.active=h2
```

> The SQL files under `docs/migrations/` describe legacy MySQL upgrades and
> must not be executed against PostgreSQL. A fresh PostgreSQL database is
> currently created from the JPA mappings by Hibernate.

### Run the tests

```bash
cd Accusharp && ./mvnw test
```

### What gets seeded

On an **empty** database the app creates:

| | |
|---|---|
| Shifts | `MORNING` 06:00-19:00, `GENERAL` 09:00-19:00, `EVENING` 14:00-23:00, `NIGHT` 18:00-08:00 - all with `workingHours` 8, `breakMinutes` 0, `graceMinutes` 120, `overtimeWindowMinutes` 240 |
| Categories | `WORKER`, `STAFF`, `SUPERVISOR`, `MANAGER`, `DIRECTOR` - shared defaults; add more via `/api/categories` |
| Salary rule | Basic 50%, HRA 40%, Conveyance 10%, Education 10%, PF 12%, ESIC 0.75% |
| Permissions | All 57 permission codes and the grants of the fixed roles (re-seeded at every start) |
| Platform account | `platform_owner`, with the password from `HRMS_SEED_PLATFORM_OWNER_PASSWORD` |

No company and no employees are seeded. Sign in as `platform_owner`, create the
first company with `POST /api/companies/onboard` (section 3), and sign in as the
admin it returns. The ids `HR001`, `SUP001`, `EMP001` and `EMP002` used in the
examples below are names you create yourself - older versions seeded them.

Turn seeding off with `hrms.seed.enabled=false` once the environment is set up.

---

## 2. The order everything happens in

```
Masters -> Employees -> SHIFT ROSTER -> Punches -> Leave approvals -> Payroll -> Slips
```

Two steps are easy to skip and both silently wreck the numbers:

- **No roster** -> nobody has any expected working days, so everyone reads as
  absent and the whole month becomes loss of pay.
- **Unapproved leave** -> those days count as absence and land in LOP instead of
  being paid.

---

## 3. One-time setup

### 3.1 Check the salary rule first

The salary breakup is calculated **at the moment an employee is written**.
Changing a percentage later only affects employees you create or update
afterwards - existing records keep what was computed at the time.

So set this before creating anyone:

```bash
curl http://localhost:8080/api/salary-rules
```

To change it:

```bash
curl -X PUT http://localhost:8080/api/salary-rules -H 'Content-Type: application/json' -d '{"basicDaPercent":50,"basicDaMinimumThreshold":0,"hraPercent":40,"conveyancePercent":10,"educationPercent":10,"pfPercent":12,"esicPercent":0.75,"esicWageCeiling":21000,"ptUpperThreshold":10001,"ptUpperAmount":200,"ptLowerThreshold":7501,"ptLowerAmount":175,"dayWiseDaysInMonth":26,"standardHoursPerDay":8,"overtimeRateMultiplier":1.00,"mlwfAmount":0}'
```

| Field | Meaning |
|---|---|
| `basicDaPercent` | Basic + DA as a share of gross salary |
| `basicDaMinimumThreshold` | Government-notified minimum Basic+DA - wins over the percentage when the percentage lands below it (HRA/conveyance/education still derive from whichever value was used). `0` disables the floor. Revise this whenever the state notifies a new minimum wage. |
| `hraPercent`, `conveyancePercent`, `educationPercent` | Shares of **basic**, not gross |
| `pfPercent` | PF rate, applied to the prorated PF basic |
| `esicPercent` / `esicWageCeiling` | ESIC rate; no ESIC above the ceiling |
| `pt*Threshold` / `pt*Amount` | Professional tax slab on gross salary |
| `dayWiseDaysInMonth` | Payable-day base for `DAY_WISE` staff (26 by convention) |
| `standardHoursPerDay` | Divisor for the per-hour overtime rate |
| `overtimeRateMultiplier` | `1.00` = plain rate, `1.50` = time-and-a-half |
| `mlwfAmount` | Flat Labour Welfare Fund amount deducted from the employee in June and December only, `0` every other month. `0` disables it. |

### 3.2 Company

```bash
curl -X POST http://localhost:8080/api/companies -H 'Content-Type: application/json' -d '{"companyCode":"ACC","companyName":"Accusharp Industries","address":"Pune, Maharashtra","phone":"020-00000000","email":"hr@accusharp.example","status":"ACTIVE"}'
```

A company and its admin account are normally created together, by the platform
owner, with `POST /api/companies/onboard`. That request - and `PUT /api/companies/{id}`
later - can also say what the company subscribes to. Every one of these is
optional; left out, the company has every service, no end date and no logo:

```bash
curl -X POST http://localhost:8080/api/companies/onboard -H 'Content-Type: application/json' -d '{"companyCode":"ACC","companyName":"Accusharp Industries","adminUserId":"ACC-ADMIN","adminName":"Company Admin","subscriptionStart":"2026-04-01","subscriptionEnd":"2027-03-31","modules":["ATTENDANCE_AUTOMATION"],"logo":"<the image file, base64>"}'
```

| Field | Meaning |
|---|---|
| `subscriptionStart`, `subscriptionEnd` | The first and last day the company's people may sign in, both inclusive. Outside them, sign-in answers 403 with the reason |
| `modules` | The optional services bought: `ATTENDANCE_AUTOMATION` (attendance generated from biometric punches, with shifts, roster and attendance rules) and `CONTRACTORS` (needs `ATTENDANCE_AUTOMATION`). `[]` is the base product only: payroll, with attendance uploaded or marked by hand |
| `logo` | The company's own logo - PNG, JPEG, WebP or SVG, up to 512 KB. Change it later with `PUT /api/companies/{id}/logo` (`{"logo":"<base64>"}`), remove it with `DELETE` |

A company without `ATTENDANCE_AUTOMATION` does not generate attendance. It
declares it - see "Declaring days in bulk" in section 6 - and runs payroll from
that. The upload skips any day nobody rostered. Permanent staff are put on the
General shift automatically, so it works for them as it stands; for day-wise,
contract or intern staff, switch on "Put new employees on the GENERAL shift
automatically" on their employment type (Rules, then Employment types), or their
days are skipped as "not rostered". Planning rosters by hand belongs to
`ATTENDANCE_AUTOMATION`.

### 3.3 Departments, designations and categories

```bash
curl -X POST http://localhost:8080/api/departments -H 'Content-Type: application/json' -d '{"departmentCode":"PROD","departmentName":"Production","description":"Shop floor"}'
```

```bash
curl -X POST http://localhost:8080/api/designations -H 'Content-Type: application/json' -d '{"designationCode":"OPR","designationName":"Machine Operator"}'
```

`Category` is the employee grade - Worker, Supervisor, Manager, Director, or
whatever else a company needs. Five common ones (`WORKER`, `STAFF`,
`SUPERVISOR`, `MANAGER`, `DIRECTOR`) are seeded as shared defaults; add more
the same way as a department or designation:

```bash
curl -X POST http://localhost:8080/api/categories -H 'Content-Type: application/json' -d '{"categoryCode":"TEAM_LEAD","categoryName":"Team Lead"}'
```

Note the `id` each returns - you need them for employees. `categoryId` on an
employee is optional, unlike `departmentId`/`designationId`.

### 3.4 Employees

Create senior people first, so juniors can point at them as supervisor.

```bash
curl -X POST http://localhost:8080/api/employees -H 'Content-Type: application/json' -d '{"userId":"EMP003","employeeCode":"EMP-003","employeeName":"Ravi Deshmukh","companyId":1,"departmentId":1,"designationId":1,"supervisorUserId":"SUP001","joiningDate":"2024-05-01","dateOfBirth":"1995-08-14","status":"PERMANENT","role":"EMPLOYEE","email":"ravi@accusharp.example","phone":"9876543210","grossSalary":24000,"pfBasic":9000,"medicalAllowance":1250,"otherAllowance":0,"overtimeEligible":true}'
```

**`userId` must equal the biometric device's user id.** That single field is what
joins the device, attendance, leave and payroll together. Get it wrong and the
employee will show zero attendance forever.

**`categoryId`, `gender`, `uanNo`, `esicIpNo`, `bankAccountNo` and
`bankIfscNo` are all optional** and may be left out entirely - unlike
`departmentId`/`designationId`, nothing else derives from them.

**The response is `{"employee": {...}, "temporaryPassword": "..."}`, not a bare
employee** - `temporaryPassword` is generated server-side and returned exactly
once; capture it now and relay it to the new hire out of band. If it's lost,
`POST /api/employees/{id}/reset-password` (ADMIN/HR) generates a new one -
the practical stand-in for self-service forgot-password, which this app
can't build without email delivery infrastructure it doesn't have. See
[SECURITY.md](SECURITY.md) for the same one-time-password contract on
`POST /api/companies/onboard`.

You send only these money fields:

| You send | Server derives |
|---|---|
| `grossSalary`, `pfBasic`, `medicalAllowance`, `otherAllowance` | `basicDA`, `hra`, `conveyanceAllowance`, `educationAllowance`, `grossSalaryWage` |

`grossSalaryWage` is never accepted from the API - it is always the sum of
the six components, computed server-side. `basicDA`/`hra`/
`conveyanceAllowance`/`educationAllowance` normally derive the same way, but
you may supply all four of them directly in the same create request instead
- useful when onboarding employees whose exact breakup is already known from
an existing payroll system, so the numbers you already trust are not
recalculated. Supplying all four marks the employee overridden, exactly like
[§3.4.1](#341-manual-salary-structure-override-and-regeneration)'s `PUT
.../salary-structure`; supplying only some of them is rejected - a structure
that is part typed, part rule-derived is not a fixed structure. Leave all
four blank (as above) to keep letting the rule derive them.

**`status`** decides how the person is paid:

| Value | Paid against |
|---|---|
| `PERMANENT`, `CONTRACT`, `INTERN` | The month's working days, reduced by LOP |
| `DAY_WISE` | Days actually attended, over a fixed 26-day base |

**`role`** decides what they may do: `ADMIN`, `HR`, `SUPERVISOR`, `EMPLOYEE`.
Only HR and admin can give final leave approval; a supervisor can only schedule
and approve their own team.

**`overtimeEligible`** must be `true` for overtime to be paid. Overtime hours are
still *measured* for everyone - they just are not paid to ineligible staff.

Other employee operations:

```bash
curl http://localhost:8080/api/employees/by-user-id/EMP003
```

```bash
curl http://localhost:8080/api/employees/SUP001/team
```

```bash
curl -X PATCH "http://localhost:8080/api/employees/EMP003/supervisor?supervisorUserId=SUP001"
```

`DELETE /api/employees/{id}` **deactivates** rather than deletes - payroll
history has to keep resolving names.

#### 3.4.1 Manual salary structure override and regeneration

`basicDA`/`hra`/`conveyanceAllowance`/`educationAllowance` are normally
derived, but a real payslip sometimes needs to differ from what the formula
gives. Override them by hand:

```bash
curl -X PUT http://localhost:8080/api/employees/3/salary-structure -H 'Content-Type: application/json' -d '{"basicDA":12500,"hra":5200,"conveyanceAllowance":1100,"educationAllowance":1100}'
```

The same request can also carry `medicalAllowance`, `otherAllowance` and
`pfBasic` to update those fixed inputs together. Each is optional and
non-negative: omitted or `null` keeps the employee's current value, while
`0` clears it. PF basic is a deduction base and is not part of
`grossSalaryWage`, which remains the sum of the six earning components.

This marks the employee as overridden - `grossSalaryWage` still refreshes
(so a later change to `medicalAllowance`/`otherAllowance` is reflected), but
the four components above no longer move, even across a plain `PUT
/api/employees/{id}` or a `SalaryRule` change.

To go back to rule-derived values - after correcting the override, or after
a `SalaryRule` change you actually want applied:

```bash
curl -X POST http://localhost:8080/api/employees/3/salary-structure/regenerate
```

or for every non-overridden employee in the company at once:

```bash
curl -X POST http://localhost:8080/api/employees/salary-structure/regenerate-all
```

Employees currently overridden are skipped by the bulk call, so it never
silently discards a deliberate manual value - regenerate those individually
if that's really what you want. Neither call touches payroll history; run
`/api/payroll/regenerate` for any already-generated period afterwards to
pick up the corrected structure.

#### 3.4.2 Bulk import from CSV

Onboarding more than a handful of people through the frontend's CSV upload
screen goes through one call instead of one `POST /api/employees` per row:

```bash
curl -X POST http://localhost:8080/api/employees/bulk-import -H "Authorization: Bearer $TOKEN" -F "file=@employees.csv;type=text/csv"
```

CSV header (case-insensitive, any column order):

```
userId,employeeCode,employeeName,companyId,departmentId,designationId,categoryId,supervisorUserId,joiningDate,dateOfBirth,gender,status,recordStatus,role,email,phone,uanNo,esicIpNo,bankAccountNo,bankIfscNo,grossSalary,pfBasic,medicalAllowance,otherAllowance,overtimeEligible,basicDA,hra,conveyanceAllowance,educationAllowance
```

Only `userId`, `employeeCode`, `employeeName`, `status`, `grossSalary`,
`pfBasic`, `medicalAllowance` and `otherAllowance` are required; everything
else may be left blank - including `categoryId`, `gender`, `uanNo`,
`esicIpNo`, `bankAccountNo` and `bankIfscNo`. `companyId` is ignored for a company-scoped caller -
same as a single create, the caller's own company always wins. Dates are
`yyyy-MM-dd`. The last four columns are the same optional structure-override
fields described above - fill in all four on a row to use those exact
values instead of deriving them, leave all four blank to derive as usual,
or filling in only some of them fails that row (see §3.4).

Numeric columns (`grossSalary`, `pfBasic`, `medicalAllowance`,
`otherAllowance`, `basicDA`, `hra`, `conveyanceAllowance`,
`educationAllowance`, plus the `Long` columns `companyId`/`departmentId`/
`designationId`) tolerate Excel-style formatting - thousands separators,
`₹`/`$` symbols, and stray whitespace are stripped before parsing, so
`"41,000.00"` and `"₹ 41,000.00"` both parse fine. Only genuinely
non-numeric text fails.

The frontend's downloadable template (a formatted `.xlsx`, not a plain CSV)
puts a title, instructions and a legend above the real header row for
readability, with a trailing `" *"` marked on every required column header.
Since Excel's *Save As → CSV* carries those decorative rows into the file
unchanged, the parser doesn't assume the header is line 1: it scans for the
row containing a known column name and strips the `" *"` marker, so the
template can be filled in and uploaded as-is without deleting anything by
hand first.

Every row is attempted independently through the exact same path as a single
`POST /api/employees` - same admin-escalation guard, same one-time temporary
password per row. **One bad row (a duplicate code, a typo'd number) fails
only that row**; the response tells you exactly which:

```json
{
  "totalRows": 4,
  "successCount": 2,
  "failureCount": 2,
  "succeeded": [ { "employee": { "userId": "EMP101", ... }, "temporaryPassword": "..." }, ... ],
  "errors": [
    { "rowNumber": 3, "identifier": "EMP103", "message": "Employee already exists with code EMP-103" },
    { "rowNumber": 4, "identifier": null, "message": "grossSalary must be a number, got 'notanumber'" }
  ]
}
```

Capture every `temporaryPassword` in `succeeded` now, same as a single
create - it is never shown again.

**For a real batch (tens to hundreds of rows), reading passwords out of that
JSON one by one does not scale** - there is no email/SMS infrastructure in
this app to deliver them automatically (see [SECURITY.md](SECURITY.md)).
Add `?format=csv` to get a downloadable credentials sheet instead, built
from the exact same run:

```bash
curl -X POST "http://localhost:8080/api/employees/bulk-import?format=csv" -H "Authorization: Bearer $TOKEN" -F "file=@employees.csv;type=text/csv" -o credentials.csv
```

Returns `text/csv` (`userId,employeeCode,employeeName,temporaryPassword`,
one row per employee actually created - failed rows are not in it) instead
of the JSON body above. Same one-time-return contract: nothing here is
persisted or retrievable a second time, so download it now.

#### 3.4.3 Salary revision (hike, promotion, correction)

A gross-salary change is not a plain `PUT /api/employees/{id}` - that would
silently overwrite the old figure with no record of what it was, when it
changed, or why. Use the dedicated endpoint instead:

```bash
curl -X POST http://localhost:8080/api/employees/3/salary-revision -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" -d '{"newGrossSalary":28000,"effectiveDate":"2026-09-01","reason":"ANNUAL_INCREMENT","remarks":"Yearly appraisal"}'
```

`reason` is one of `ANNUAL_INCREMENT`, `PROMOTION`, `MARKET_CORRECTION`,
`OTHER`. This updates `grossSalary` and re-derives `basicDA`/`hra`/
`conveyanceAllowance`/`educationAllowance` from the company's current
`SalaryRule`, same as a normal create. **If the employee is currently
overridden** (§3.4.1), re-deriving is not possible - a frozen structure
never follows `grossSalary` on its own - so the same request must also
carry the four replacement values:

```bash
curl -X POST http://localhost:8080/api/employees/3/salary-revision -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" -d '{"newGrossSalary":28000,"effectiveDate":"2026-09-01","reason":"PROMOTION","basicDA":13500,"hra":5800,"conveyanceAllowance":1100,"educationAllowance":1100}'
```

Every revision is recorded, not just applied - `previousGrossSalary`,
`newGrossSalary`, the computed `hikePercent`, `effectiveDate`, `reason` and
who applied it. Pull the full history for an employee:

```bash
curl http://localhost:8080/api/employees/3/salary-revisions -H "Authorization: Bearer $TOKEN"
```

Newest `effectiveDate` first. This is the audit trail for "what was this
person paid before, and when did it change" - something a plain salary
update alone can never answer after the fact.

### 3.5 Holidays

Load the year's calendar up front. A mandatory holiday is removed from working
days, so it can never turn into LOP.

```bash
curl -X POST http://localhost:8080/api/holidays -H 'Content-Type: application/json' -d '{"companyId":1,"holidayName":"Independence Day","holidayDate":"2026-08-15","optionalHoliday":false}'
```

Set `optionalHoliday: true` for restricted holidays - those stay working days
unless the employee actually takes leave.

### 3.6 Shifts (only if the four defaults do not fit)

```bash
curl -X POST http://localhost:8080/api/shifts -H 'Content-Type: application/json' -d '{"shiftCode":"NIGHT_B","shiftName":"Night B","startTime":"20:00:00","endTime":"05:00:00","workingHours":8,"breakMinutes":45,"graceMinutes":10,"overtimeWindowMinutes":240}'
```

| Field | Meaning |
|---|---|
| `workingHours` | Paid hours. Anything beyond this is overtime |
| `breakMinutes` | Unpaid break, subtracted from the punch-to-punch span |
| `graceMinutes` | Tolerance before an arrival counts as late |
| `overtimeWindowMinutes` | How long after the scheduled end a punch still counts. Default 240 (4h). **Set this to cover your longest realistic overtime** - an exit punched beyond it is invisible and the day reads as a single-punch error. Keep it shorter than the gap to the employee's next shift. |

A shift whose `endTime` is **not after** its `startTime` automatically crosses
midnight - `18:00 -> 08:00` is handled correctly, and the day still belongs to
the date the shift started.

### 3.7 Work policies (only if some people are outside the process)

Everybody is assumed to punch, be rostered, have attendance generated, have
leave endorsed then approved, and be paid from all of it. An owner or a director
usually does none of that, and payroll refuses to run without generated
attendance - so say so, once, in **Masters -> Work Policies**, or over the API:

```bash
# This one person is not tracked, and is paid their salary every month
curl -X POST http://localhost:8080/api/work-policies -H 'Content-Type: application/json' -d '{"scope":"EMPLOYEE","scopeRef":"EMP007","attendanceTracking":"NOT_TRACKED","payrollMode":"FIXED_MONTHLY","effectiveFrom":"2026-04-01"}'

# Or a whole grade of them, by category, designation, department or employment type
curl -X POST http://localhost:8080/api/work-policies -H 'Content-Type: application/json' -d '{"scope":"CATEGORY","scopeRef":"DIRECTOR","attendanceTracking":"NOT_TRACKED","payrollMode":"FIXED_MONTHLY","effectiveFrom":"2026-04-01"}'

# What does one person actually follow, and under which rule?
curl 'http://localhost:8080/api/work-policies/effective?userId=EMP007&date=2026-04-30'
```

| Field | Meaning |
|---|---|
| `attendanceTracking` | `TRACKED` (the default everybody is on) or `NOT_TRACKED` - generation skips them, so no day of theirs is ever marked absent |
| `payrollMode` | `ATTENDANCE_BASED` (the default) or `FIXED_MONTHLY` - the salary structure for the days employed, whatever attendance says |
| `leaveApproval` | `SUPERVISOR_THEN_HR` (the default), `HR_ONLY` (no endorsement step - for people with nobody above them) or `AUTO_APPROVE` (approved as it is applied for) |
| `scope` | `EMPLOYEE`, `DESIGNATION`, `CATEGORY`, `DEPARTMENT`, `EMPLOYMENT_TYPE` or `COMPANY`. The most specific one wins outright |
| `effectiveFrom` | A policy applies from this date on. Changing it appends a version; ending it appends one with `"enabled": false` |

A `FIXED_MONTHLY` employee is paid the whole structure for a full month, and
prorated only for a mid-month joining or relieving date. Every deduction still
applies - PF, ESIC, PT, MLWF, TDS - and earned leave still accrues. Pay cannot
come from attendance nobody records: `NOT_TRACKED` with `ATTENDANCE_BASED` is
refused when you write it.

`AUTO_APPROVE` leave is approved the moment it is applied for, and the days come
off the balance then - the balance and overlap checks still run, so it is never a
way around an empty balance. `HR_ONLY` refuses the endorsement step rather than
leaving a request waiting for an endorsement that will never come.

Configure nothing and nothing changes: every employee stays tracked and paid
from attendance, exactly as before this existed.

---

## 4. Every month: schedule shifts

Roster everyone. An unscheduled day still generates - blank, and `ABSENT`, so
the gap is visible instead of silently costing nobody anything - but a blank
`ABSENT` day is loss of pay, and only the roster can make it a real one.

### Bulk assignment (the usual one)

```bash
curl -X POST http://localhost:8080/api/shift-schedules/bulk -H 'Content-Type: application/json' -d '{"userIds":["EMP001","EMP003"],"fromDate":"2026-09-01","toDate":"2026-09-30","shiftCode":"MORNING","weekOffDays":["SUNDAY"],"skipHolidays":true,"overwriteExisting":true,"assignedBy":"SUP001"}'
```

| Field | Effect |
|---|---|
| `weekOffDays` | Those weekdays are scheduled but marked as weekly off |
| `skipHolidays` | Mandatory holidays are not scheduled at all |
| `overwriteExisting` | `false` returns 409 on any day already scheduled |
| `assignedBy` | If a supervisor, they may only schedule their own team |

### Bulk assignment (different shift per employee)

The call above puts every listed employee on the *same* shift. When the team
needs different employees on different shifts (or different days) in one
roster upload, each entry carries its own `userId`/`shiftDate`/`shiftCode`:

```bash
curl -X POST http://localhost:8080/api/shift-schedules/bulk/varied -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" -d '{"assignments":[{"userId":"EMP001","shiftDate":"2026-09-01","shiftCode":"MORNING","weekOff":false},{"userId":"EMP003","shiftDate":"2026-09-01","shiftCode":"NIGHT","weekOff":false}]}'
```

Or the same thing from the frontend's CSV upload
(`userId,shiftDate,shiftCode,weekOff`):

```bash
curl -X POST http://localhost:8080/api/shift-schedules/bulk/csv -H "Authorization: Bearer $TOKEN" -F "file=@roster.csv;type=text/csv"
```

Both return the same `{totalRows, successCount, failureCount, succeeded,
errors}` shape as the employee CSV import above - an unknown employee or an
unknown shift code fails only that one entry.

### Auto-rotation

Each employee starts on a different shift and everyone advances one position
every `rotationDays`, so the team stays spread across shifts instead of moving
together.

```bash
curl -X POST http://localhost:8080/api/shift-schedules/auto-rotate -H 'Content-Type: application/json' -d '{"userIds":["EMP001","EMP002","EMP003"],"shiftCycle":["MORNING","EVENING","NIGHT"],"fromDate":"2026-09-01","toDate":"2026-09-30","rotationDays":7,"weekOffDays":["SUNDAY"],"skipHolidays":true,"assignedBy":"SUP001"}'
```

### Copy last month

Copies by day-of-month; days that do not exist in a shorter target month are
skipped.

```bash
curl -X POST http://localhost:8080/api/shift-schedules/copy-month -H 'Content-Type: application/json' -d '{"userIds":["EMP001","EMP003"],"sourceMonth":"2026-08","targetMonth":"2026-09","overwriteExisting":false,"assignedBy":"SUP001"}'
```

### Swap two people on a date

```bash
curl -X POST http://localhost:8080/api/shift-schedules/swap -H 'Content-Type: application/json' -d '{"firstUserId":"EMP001","secondUserId":"EMP003","shiftDate":"2026-09-10","assignedBy":"SUP001"}'
```

### Apply the holiday calendar to an existing roster

Marks every mandatory holiday in the month as a weekly off across the roster.

```bash
curl -X POST "http://localhost:8080/api/shift-schedules/holiday-override?month=2026-09"
```

### Check the result

```bash
curl "http://localhost:8080/api/shift-schedules/planner?month=2026-09"
```

Returns one row per employee and one column per date, with the shift code or
`WO` for a weekly off. Add `&supervisorUserId=SUP001` for just one team.

One person's roster:

```bash
curl "http://localhost:8080/api/shift-schedules/EMP001?fromDate=2026-09-01&toDate=2026-09-07"
curl "http://localhost:8080/api/shift-schedules/EMP001?fromDate=2026-09-01&toDate=2026-09-07&includeUsual=true"
```

The first returns only the days somebody planned - for staff on a fixed shift
that is often nothing, because their usual shift is assumed rather than stored.
The second (`includeUsual=true`, needs both dates) fills the other days in the
same way the attendance engine and the planner grid do, and flags those rows
`"defaulted": true` (they have no `id`: they are derived, never saved). A person
who is not on an automatic roster - contract and day-wise staff - gets nothing
invented either way. It is the same scope as before: your own roster, or your
team's.

---

## 5. Biometric punches

**There is no endpoint to create or edit a punch, by design.** The eSSL device's
middleware writes straight into the `device_logs` table; this application only
reads it.

Columns: `device_log_id` (primary key), `device_id`, `user_id`, `log_date`.

To test without a device, insert rows yourself:

```bash
psql -h localhost -U postgres -d alsama -c "INSERT INTO device_logs (device_log_id, device_id, user_id, log_date) VALUES (900001,1,'EMP001','2026-09-01 06:00:00'),(900002,1,'EMP001','2026-09-01 15:00:00');"
```

`user_id` here must match the employee's `userId` exactly.

### How punches are read

- Punches are matched to the scheduled shift's window: `entryWindowBufferMinutes`
  **before** the start (people badge in early, 60 by default) and up to
  `overtimeWindowMinutes` **after** the scheduled end (people stay late). The
  window is deliberately not symmetric - a late exit is overtime, not a missing
  punch.
- **First punch = in, last punch = out.**
- With 4+ punches, the gaps in the middle are treated as the real break.
  Otherwise the shift's configured `breakMinutes` is used.
- Worked time = span between first and last punch, minus break.
- `fullDayThresholdPercent` of the shift = full day (75% by default),
  `halfDayThresholdPercent` = half day (40% by default), below that = absent.
- **One lone punch** is flagged `INVALID_PUNCH` - a device or user error, not an
  absence. These need fixing before payroll.

The three configurable numbers above (`entryWindowBufferMinutes`,
`fullDayThresholdPercent`, `halfDayThresholdPercent`) live on `AttendanceRule`,
company-scoped exactly like `SalaryRule` (§3.1) - a company without its own
customized rule falls back to the global default, which is what every company
used before this was configurable:

```bash
curl http://localhost:8080/api/attendance-rules
curl -X PUT http://localhost:8080/api/attendance-rules -H 'Content-Type: application/json' \
  -d '{"entryWindowBufferMinutes":60,"fullDayThresholdPercent":75,"halfDayThresholdPercent":40}'
```

`halfDayThresholdPercent` must be less than `fullDayThresholdPercent`. A
change only affects attendance generated or regenerated afterward - see
"Generate the attendance payroll will be paid from" below.

---

### Resignation

`POST /api/employees/{id}/resign` with `{"lastWorkingDay": "2026-12-15", "reason": "Moving to Pune"}`
(permission `EMPLOYEE_DELETE`; never your own record, never the admin account; another
company's employee is 404). The web app's Employees list has a **Resign** button where
Deactivate used to be.

- **On notice.** With a last working day today or ahead, the employee stays `ACTIVE`: works,
  signs in, applies for leave and is paid as usual. The record shows `separationType:
  RESIGNED` and `relievingDate`. `DELETE /api/employees/{id}/resignation` withdraws it.
- **Takes effect the day after the last working day** - nightly at 00:15 and at start-up
  (`ResignationScheduler`), or at once when the day is already past:
  - `recordStatus: INACTIVE`, login disabled, every session revoked;
  - their team moves to their own supervisor (no supervisor, if they had none - the team's
    leave then goes to HR), and leave requests waiting for them to endorse move with it;
  - their own leave after the last working day is cancelled (approved leave gives its days
    back), and their roster after that day is removed.
- **Records stay.** They remain in the directory (filter "Resigned"), reports and history.
- **Final month.** "Generate for everyone" - attendance and payroll - covers everyone on the
  books that month, so the month they leave is generated with the others and paid up to the
  last working day. From the next month they are in nothing.
- A resignation cannot be withdrawn after it has taken effect. Rejoining is not built.

## 6. Check attendance

Do this before payroll every month. It is where you catch problems while they
are still fixable.

```bash
curl "http://localhost:8080/api/attendance/EMP001/monthly?month=2026-09"
```

Returns the month's totals plus a day-by-day breakdown:

| Field | Meaning |
|---|---|
| `workingDays` | Scheduled days that were not a weekly off or holiday |
| `presentDays` | Attended days; half days count as 0.5 |
| `absentDays` | Expected to work, did not, and had no leave |
| `leaveDays` / `lopDays` | Approved leave on working days / unpaid days |
| `lateCount`, `earlyExitCount` | Exception counts |
| `invalidPunches` | **Check this first** - days with a single punch |
| `totalHours`, `overtimeHours` | Measured against each day's own shift length |
| `attendanceTracked` | `false` when the person's [work policy](ARCHITECTURE.md#work-policy-who-follows-the-process-at-all) leaves attendance untracked (a director). The days below are then a preview of nothing and say "absent" for everyone - show nobody that |
| `sandwich` | The holidays and paid-leave days a sandwich rule made unpaid, by date (already inside `lopDays`). A holiday's own status stays `HOLIDAY` |

**A month that has not been generated is a preview, and the preview is blunt**:
every day that has not happened yet - and today, until the first punch - comes
back `ABSENT` with no punches, and is counted in `absentDays` and `lopDays`. The
totals only mean something once the month is over. Clients should show days up to
today as they are, leave the days to come out, and hold back the unpaid total
until the month ends (the mobile app and the web My Attendance page do). A single punch is `INVALID_PUNCH`
even while the day is still going on.

Day range instead of a whole month:

```bash
curl "http://localhost:8080/api/attendance/EMP001?fromDate=2026-09-01&toDate=2026-09-07"
```

### Generate the attendance payroll will be paid from

The calls above are a **preview** - they compute from punches and persist
nothing. Before payroll can run, the month has to be generated and reviewed:

```bash
curl -X POST http://localhost:8080/api/attendance/generate -H 'Content-Type: application/json' -d '{"month":"2026-09","userIds":["EMP001"],"generatedBy":"HR001"}'
```

Omit `userIds` to run the whole company. This writes one row per rostered day.

Each employee is generated and saved on their own. If one fails, the others are still
saved and the answer is still `200`; the one that failed is listed, with nothing written
for them:

```json
{ "employeesProcessed": 59, "daysGenerated": 1770,
  "failures": [ { "userId": "EMP014", "employeeName": "Asha Patil",
                  "reason": "Unexpected error. Nothing was saved for this employee - ask support to check the server log." } ] }
```

`employeesProcessed` counts only the ones that succeeded. Fix the cause and generate again
with `userIds` set to the failed ones. A caller without the permission, or a `userId` the
caller may not manage, still refuses the whole request (400 / 404) as before.
Review them, provenance included:

```bash
curl "http://localhost:8080/api/attendance/EMP001/records?month=2026-09"
```

Devices miss punches. When one does, the day reads as `INVALID_PUNCH` and would
silently become loss of pay - so HR can correct it, either by supplying the
times the device missed or by declaring the day outright:

```bash
curl -X PUT http://localhost:8080/api/attendance/EMP001/2026-09-25 -H 'Content-Type: application/json' -d '{"firstIn":"2026-09-25T06:00:00","lastOut":"2026-09-25T15:00:00","remarks":"Device missed the exit punch","updatedBy":"HR001"}'
```

The row becomes `MANUAL` and **survives the next generation run** - rerun
generation freely to pick up late-arriving punches without losing corrections.
Pass `"overwriteManual": true` only when you deliberately want to discard them.

### Staff who never punch

Senior people are often not on the eSSL at all. Left alone, generation reads
every one of their working days as having no punches and marks it `ABSENT` -
a full month of loss of pay, and a near-zero net salary. Mark them once
instead, on the employee record:

```json
{ "attendanceExempt": true }
```

The flag defaults to `false` for a new employee. On update, omitting it or
sending `null` preserves the saved value; send `false` explicitly to clear it.

Generation and read-only previews then read their day off the explicit or
derived roster rather than from punches:
present on every working day for the shift's own hours, with no overtime and
no late minutes, while approved leave, holidays and weekly offs still apply
normally. Nothing needs uploading, this month or any other. This is separate
from a `NOT_TRACKED` / `FIXED_MONTHLY` work policy: that policy skips attendance
entirely, while an exempt employee still has roster-based attendance and LOP.

### Declaring days in bulk

For the exceptions on top - a day an exempt director was genuinely absent, or
any stretch the device missed for anyone - declare a range outright:

```bash
curl -X POST http://localhost:8080/api/attendance/bulk-upload -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"userId":"DIR001","fromDate":"2026-09-14","toDate":"2026-09-16","status":"ABSENT","remarks":"Unpaid personal leave"}'
```

Or a whole company from one CSV, one line per employee-period:

```bash
curl -X POST http://localhost:8080/api/attendance/bulk-upload/csv -H "Authorization: Bearer $TOKEN" -F "file=@attendance.csv;type=text/csv"
```

```
userId,fromDate,toDate,status,remarks
DIR001,2026-09-01,2026-09-30,,Management - exempt from biometric
```

`toDate` defaults to `fromDate` and `status` to `PRESENT`, so a whole month is
one line and a single day is the same line with a column left blank. Unlike the
single-day correction above, this **creates** days that do not exist yet, so a
month can be uploaded without generating it first. The upload first generates
a complete baseline for every affected month using the normal pipeline,
preserving locked and manual days, then applies the requested range. Approved
unpaid leave therefore stays in the month's working-day and LOP figures even
when it is skipped by the override. Review the complete month before payroll.

Days it declines to write come back in `skipped` with a reason rather than
being silently dropped - `LOCKED` (payroll already ran), `ON_LEAVE` (approved
leave already covers it), `NON_WORKING_DAY` (a Sunday inside a month-long
range), `NOT_ROSTERED`. Read that list: a range that quietly skipped four days
is a salary query a fortnight later.

Resync the cached summaries from the stored days before reporting:

```bash
curl -X POST "http://localhost:8080/api/attendance/summaries/refresh?month=2026-09"
```

Punches themselves stay read-only: a correction is recorded on the generated day
next to the original device reading, never by rewriting `device_logs`.

---

### Attendance kept by hand: one line per employee per month

For a company, or a group of employees, whose muster is kept on paper or in a spreadsheet.
Instead of punches and generated days, give the month's totals; payroll for that month is
run from them.

```bash
# one employee
curl -X POST http://localhost:8080/api/attendance/summary-upload -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"userId":"EMP001","month":"2026-09","daysInMonth":30,"presentDays":22,"sickLeaveDays":1,"earnedLeaveDays":1}'

# many, from a CSV - the month is given once for the file
curl -X POST "http://localhost:8080/api/attendance/summary-upload/csv?month=2026-09" -H "Authorization: Bearer $TOKEN" -F "file=@summary.csv;type=text/csv"

# what is stored for a month; remove one employee's month
curl "http://localhost:8080/api/attendance/summary-upload?month=2026-09" -H "Authorization: Bearer $TOKEN"
curl -X DELETE "http://localhost:8080/api/attendance/summary-upload/EMP001?month=2026-09" -H "Authorization: Bearer $TOKEN"
```

CSV header: `userId,daysInMonth,presentDays,casualLeave,sickLeave,earnedLeave,totalHours,overtimeHours,remarks`.
Only `userId` and `presentDays` are required; an empty day count is zero. Template:
`Templates Bulk Upload/attendance-monthly-summary-template.csv`.

- `presentDays` is days **actually worked** - not weekly offs, holidays or leave.
- **There is no absent-days column.** Absent days are worked out the way generated attendance
  works them out: **working days - present days - leave days**, where working days are the days
  of the month the employee was on the books, less their weekly offs (the weekly off on the
  employee record; Sunday when none is set) and less the mandatory holidays on the Holidays
  screen. This is worked out again when payroll runs, so a holiday added after the upload
  counts. Someone who worked on a weekly off simply has no absent days.
- Each stored row also returns `payBaseDays` - what pay is measured against: 26 (the
  day-wise base) for a day-wise employee, the days of the month for a monthly salary. It is
  for display; absent days are always worked out from `workingDays`, and so are paid leave
  and earned leave. The salary slip carries the same `payBaseDays` ("Payable days 28 / 30").
- `daysInMonth` is optional and only checked: it must be the real length of the month, which
  catches a sheet filled in for another month. An `absentDays` column in an older file is
  ignored.

| Who | What to give | How it is paid |
|---|---|---|
| Monthly salary (permanent and the like) | present, CL, SL, EL days; `overtimeHours` if the employee is overtime-eligible | The absent days worked out above are loss of pay. Payable days = days in the month - absent days. Weekly offs and holidays are not entered; they are paid with the month. OT allowance = `overtimeHours` x the employee's hourly rate x the rule's overtime multiplier, the same as generated overtime |
| Day-wise (paid per attended day) | present days and `totalHours` (required). Do **not** count holidays or leave in either | Payable days = present days, capped at the monthly base (26). Overtime hours = `totalHours` - present days (capped at 26) x standard hours a day (8), plus paid leave days x 8, plus the month's mandatory holidays from the Holidays screen x 8 (not one on the employee's own weekly off, not outside joining/leaving dates). A worker who is **not** overtime-eligible gets each holiday as one more payable day instead, since overtime would pay them nothing |

Worked examples, September 2026 (30 days, four Sundays, so 26 working days with no holiday):

| Employee | Row | Result |
|---|---|---|
| Permanent, gross 30,000 (Basic+DA 15,000) | present 22, SL 1, EL 1 | absent 26 - 22 - 2 = 2, LOP 2, paid leave 2, payable 28 of 30, Basic+DA earned 14,000.00; SL and EL balances each go down by 1 |
| Permanent, same | present 26, nothing else | absent 0, LOP 0, payable 30, Basic+DA 15,000.00 |
| Permanent, same, a mandatory holiday on the 10th (25 working days) | present 21, SL 1, EL 1 | absent 25 - 21 - 2 = 2, LOP 2, payable 28 |
| Permanent, same, the holiday added after the upload | present 24 | absent 2 when uploaded; when payroll runs, 25 - 24 = 1, LOP 1, payable 29 |
| Permanent, same, worked one Sunday | present 26, SL 1 | absent 0, LOP 0, paid leave 1, payable 30 |
| Permanent, overtime-eligible, same gross | present 26, overtimeHours 10 | payable 30, overtime 10 hours, OT allowance = 10 x hourly rate |
| Day-wise, gross 20,800 (800 a day, 100 an hour) | present 20, hours 170 | payable 20, overtime 170 - 160 = 10 hours, OT allowance 1,000.00, Basic+DA 10,400 x 20 / 26 = 8,000.00 |
| Day-wise, same | present 28, hours 230 | payable 26 (the cap), overtime 230 - 208 = 22 hours |
| Day-wise, same | present 20, hours 150 | payable 20, overtime 0 |
| Day-wise, same, one mandatory holiday in the month | present 20, hours 170 | payable 20, Basic+DA 8,000.00; overtime 170 - 160 = 10, plus 8 for the holiday = 18 hours = 1,800.00 |
| Day-wise, gross 65,165, October 2026 with 2 October a holiday | present 23, SL 3, hours 237.28 | payable 23; overtime 237.28 - 184 = 53.28, plus 3 SL x 8 = 24, plus the holiday 8 = 85.28 hours x 313.29 = 26,717.37; salary structure 57,645.96 |
| Day-wise, same, not overtime-eligible | present 23, SL 3, hours 237.28 | payable 24 (the holiday as a day), salary structure 60,152.32, no overtime |

An uploaded month is paid exactly as the same month would be if it were generated from
punches - checked figure by figure in `UploadedSummaryMatchesGeneratedTest`.

Rules:

- **One source per employee per month.** A month that already has generated days is refused
  (409). `POST /attendance/generate` leaves an employee with an uploaded month alone and
  lists them in `employeesWithUploadedSummary`.
- **Leave in the row is leave taken.** CL, SL and EL days come off the balance; a row asking
  for more than the balance holds is refused. Sending the month again changes the balance by
  the difference only. Removing the row gives the days back.
- **Refused figures:** negative days; days not in half-day steps; present + leave more than
  the days in the month; `daysInMonth` that is not the month's real length; `totalHours` missing for a day-wise employee, or more than
  24 hours a present day; `overtimeHours` for an employee who is not overtime-eligible (it
  would not be paid) or for a day-wise employee (theirs comes from `totalHours`).
- **Payroll locks the row.** `POST /attendance/{userId}/unlock?month=` reopens it; upload
  again, then regenerate payroll (a new revision).
- The payroll row carries `attendanceSource: "UPLOADED_SUMMARY"`.
- **Where the leave shows.** The leave in a summary has a month but no dates, so it is not a
  leave request and is not in `GET /leaves/employee/{userId}` (what the phone app reads).
  It is listed separately by `GET /api/leaves/monthly-summary?userId=EMP001` (one person's
  history) or `?fromDate=2026-10-01&toDate=2026-10-31` (everyone the caller may see, for
  the calendar): one entry per employee, month and leave type -
  `{userId, employeeName, month, leaveType, days, locked}`. Same permission and reach as
  the leave history (`LEAVE_READ`; someone you may not see answers 404).
- Permission: `ATTENDANCE_CORRECT` to upload or remove, `ATTENDANCE_READ` to list. Nobody
  uploads their own month; another company's employee answers 404.

**Assumed - confirm with your CA / client:**

1. *(Decided 17 November 2026.)* A day-wise worker's mandatory holidays are read from the
   Holidays screen automatically, so a holiday must **not** be counted in `presentDays`, or it
   is paid twice. For an overtime-eligible worker each holiday is paid as 8 overtime hours,
   like their paid leave, and the salary structure stays at the days actually worked. This is
   the same for generated attendance. A worker who is not overtime-eligible gets the holiday
   as a payable day.
2. *(Decided 17 November 2026: added.)* A permanent, overtime-eligible employee's overtime
   is the `overtimeHours` typed in the row. Nothing checks it against hours worked - there
   are none in the row to check against.
3. Earned leave accrual for the month is worked out from the uploaded present days, by the
   same leave rule as before.

## 7. Leave

### Leave rules (who gets what)

A rule per leave type and population, in **Leave -> Rules**. The population is
the same chain every other rule here uses - one employee, a designation, a
category, a department, an employment type, or the whole company - and the most
specific rule wins outright.

| Given as | What it does |
|---|---|
| A yearly amount | The whole year's days up front, pro-rated for a mid-year joiner |
| A few days each month | A flat credit for each whole month on the books, posted when that month's payroll runs |
| Earned from attendance | Earned leave only: days counted are working days minus LOP, never below the legal floor |
| Not entitled | None of that type, for that population |

`yearlyAccrualCap` caps what a year may accrue in total, for either kind of
monthly accrual - the month that reaches it credits the remainder and the rest
credit nothing. Leave it blank for no ceiling. It is separate from the
carry-forward cap, which is applied at year end to what is left unused.

### Balances

Quotas are seeded on first read: casual 12, sick 8, LWP unlimited/unpaid.

```bash
curl "http://localhost:8080/api/leave-balances/EMP001?year=2026"
```

Override a quota:

```bash
curl -X PUT "http://localhost:8080/api/leave-balances/EMP001?year=2026&leaveType=CASUAL_LEAVE&quota=15"
```

A quota cannot be set below what the employee has already used.

### The workflow

```
Employee applies -> Supervisor endorses -> HR approves
```

**1. Apply** (returns the leave `id`):

```bash
curl -X POST http://localhost:8080/api/leaves -H 'Content-Type: application/json' -d '{"userId":"EMP001","leaveType":"CASUAL_LEAVE","fromDate":"2026-09-24","toDate":"2026-09-25","duration":"FULL_DAY","reason":"Family function"}'
```

`duration` is `FULL_DAY`, `FIRST_HALF` or `SECOND_HALF`. A half day is only
valid when `fromDate` and `toDate` are the same date.

Rejected up front: overlapping open or approved leave, a range spanning two
calendar years, and insufficient balance - so an approver never hits an empty
quota.

**2. Supervisor endorses:**

```bash
curl -X POST http://localhost:8080/api/leaves/1/supervisor-approve -H 'Content-Type: application/json' -d '{"approverId":"SUP001"}'
```

**3. HR gives final approval** - this is the step that consumes balance:

```bash
curl -X POST http://localhost:8080/api/leaves/1/approve -H 'Content-Type: application/json' -d '{"approverId":"HR001","comments":"Approved"}'
```

**Reject** (balance untouched) or **cancel** (balance restored if it was already
approved):

```bash
curl -X POST http://localhost:8080/api/leaves/1/cancel -H 'Content-Type: application/json' -d '{"approverId":"HR001","comments":"Withdrawn by employee"}'
```

### HR entering an already-approved leave directly

For backfilling a day that already happened - an employee took time off
informally and HR wants attendance/payroll to reflect it - not for a
forward-looking request. Skips apply and supervisor-endorsement entirely:
the leave is created `APPROVED` immediately and consumes balance the same
moment, same hard-block on insufficient balance as the normal flow:

```bash
curl -X POST http://localhost:8080/api/leaves/hr-create -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"userId":"EMP001","leaveType":"CASUAL_LEAVE","fromDate":"2026-09-24","toDate":"2026-09-24","duration":"FULL_DAY","reason":"Backfilling an informal day off"}'
```

Requires `LEAVE_APPROVE` - the same trust bar as final approval, since this
*is* an approval, just without a preceding request to approve. The response
carries `"origin":"HR_DIRECT"` (`"origin":"SELF_SERVICE"` for a leave that
went through the normal chain) so reports and history can tell the two
apart even once both sit at `APPROVED`.

**Bulk CSV variant**, for backfilling several employees/periods at once -
same independently-failable-row contract as `/api/employees/bulk-import`:

```bash
curl -X POST http://localhost:8080/api/leaves/bulk-import -H "Authorization: Bearer $TOKEN" -F "file=@leaves.csv;type=text/csv"
```

CSV header (case-insensitive, any column order):

```
userId,leaveType,fromDate,toDate,duration,reason
```

Only `userId`, `leaveType`, `fromDate` and `toDate` are required; `duration`
defaults to `FULL_DAY` when blank, `reason` is optional. A row that fails
(bad date, unknown leave type, overlapping leave, insufficient balance) is
reported in `errors` and never blocks the rest of the file - identical
`{totalRows, successCount, failureCount, succeeded, errors}` shape as every
other bulk/CSV endpoint.

### Queues and calendar

```bash
curl http://localhost:8080/api/leaves/pending/SUP001
```

```bash
curl "http://localhost:8080/api/leaves?status=SUPERVISOR_APPROVED"
```

```bash
curl "http://localhost:8080/api/leaves/calendar?fromDate=2026-09-01&toDate=2026-09-30"
```

Clear every pending request before running payroll - only `APPROVED` paid leave
offsets LOP.

---

## 8. Run payroll

Payroll pays from the attendance you generated in step 7 and **refuses to run
if the period was never generated** - nobody gets paid off numbers nobody
reviewed. Generating also locks the month, so the slip stays reproducible.

### One employee

```bash
curl -X POST http://localhost:8080/api/payroll/generate -H 'Content-Type: application/json' -d '{"employeeId":"EMP001","month":9,"year":2026,"tds":0,"canteen":300,"bonus":0,"incentive":0,"generatedBy":"HR001"}'
```

To correct attendance after payroll has run: unlock, fix, regenerate.

```bash
curl -X POST "http://localhost:8080/api/attendance/EMP001/unlock?month=2026-09&actorId=HR001"
```

You supply **only** the manual amounts. Everything else - attendance, leave,
LOP, proration, PF, ESIC, professional tax, overtime, loan/advance/fine
recovery and net pay - is derived.

Note what is *absent* from that body: `advanceDeduction`, `loanDeduction`,
`fine` and `otherDeduction`. Those four are read from the employee's recovery
ledger (§9), not typed here. Omitting one means "recover whatever is
scheduled"; sending a number overrides it for that period only, and an
explicit `0` deliberately skips the instalment. Omitting is not the same as
sending `0` - that distinction is what lets the two bulk paths below collect
anything at all.

### Everyone at once

Skips anyone whose period is already generated, so it is safe to re-run.

```bash
curl -X POST "http://localhost:8080/api/payroll/generate-all?month=9&year=2026&generatedBy=HR001"
```

This uses zero for bonus, incentive, TDS and canteen - amounts that can't be
derived from anything on file. Loans, advances and fines *are* recovered, from
each employee's own outstanding balance.

### Bulk generate from CSV, with per-employee amounts

`/generate-all` above is all-or-nothing on the manual amounts (always zero).
When bonus/incentive/canteen differ per employee for the month, or you want to
override a recovery for one person, upload a CSV instead - one row per
employee, `month`/`year` apply to the whole file:

```bash
curl -X POST "http://localhost:8080/api/payroll/bulk-generate?month=9&year=2026" -H "Authorization: Bearer $TOKEN" -F "file=@payroll.csv;type=text/csv"
```

CSV header (only `employeeId` is required):

```
employeeId,bonus,incentive,tds,canteen,advanceDeduction,loanDeduction,fine,otherDeduction
```

`bonus`, `incentive`, `tds` and `canteen` default to `0` when blank. The four
recovery columns do **not**: blank means "recover whatever this employee's
ledger schedules", and a `0` there overrides the schedule to skip that
instalment for the month. Leave them empty unless you mean to override.

Same per-row behavior as the other bulk/CSV endpoints: an employee with no
attendance generated for the period, or one already paid this month, fails
only that row (`{"totalRows":..., "succeeded":[...], "errors":[...]}`).
Add `&regenerate=true` to recompute rows that are already generated as a new
revision instead of erroring them - the same choice `/regenerate` gives a
single employee. The amount columns tolerate Excel-style formatting the same
way the employee import does (§3.4.2) - thousands separators, `₹`/`$`, and
stray whitespace are stripped before parsing.

### Reading the result

| Field | Meaning |
|---|---|
| `workingDays` / `presentDays` / `paidLeaveDays` | Attendance the pay is based on. `presentDays` is capped at `dayWiseDaysInMonth` for `DAY_WISE` (matching `payableDays` below), even if attendance recorded more - a worker with no weekly off at all can be present more days than one standard month |
| `lopDays` | `workingDays - presentDays - paidLeaveDays` (not applicable to `DAY_WISE` - attendance *is* the pay there) |
| `payableDays` | Days actually paid. `DAY_WISE`: `presentDays` alone, capped at `dayWiseDaysInMonth` - paid leave earns no share of the fixed structure (only its own overtime credit, see `overtimeHours` below). Everyone else: working days minus LOP |
| `earnBasicDA`, `earnHra`, ... | Each component prorated by payable days |
| `overtimeHours` | `PERMANENT`/`CONTRACT`/`INTERN`: sum of each day's own excess over its shift. `DAY_WISE`: `max(0, totalHours - min(presentDays, dayWiseDaysInMonth) x standardHoursPerDay)` **plus** `paidLeaveDays x standardHoursPerDay` added on top - approved paid leave always contributes its own overtime hours, never absorbed by the present-days cap |
| `otAllowance` | `overtimeHours` x per-hour rate x multiplier |
| `totalEarnings` | Earnings + bonus + incentive + overtime |
| `pf` vs `pfDeduction` | Full-month PF (informational) vs what is actually deducted |
| `esic` | 0.75% (configurable) of earned `basicDA` - **not** the full earned gross - while it stays at or under `esicWageCeiling`; zero above it |
| `lopDeduction` | **Shown for transparency, not added to the total** |
| `mlwf` | Labour Welfare Fund - non-zero only in the June and December payroll run |
| `advanceDeduction`, `loanDeduction`, `fine`, `otherDeduction` | Recovered from the employee's outstanding balance (§9), capped at what the period can afford |
| `loanOpeningBalance` / `loanClosingBalance` | What was owed before this run and what is left after it. Same pair for advance, fine and other |
| `recoveryCarriedForward` | Due this period but unaffordable under the net-pay floor - still owed, and taken from the next period |
| `totalDeduction` | PF + ESIC + PT + MLWF + TDS + canteen + advance + loan + fine + other deduction |
| `netSalary` | `totalEarnings - totalDeduction` |

`lopDeduction` is not subtracted because the earnings were already prorated down
by the same days - counting it again would deduct twice.

### Correcting a month

Running `/generate` twice returns **409** on purpose. To correct a period, use
regenerate - it writes a new revision and marks the old one `SUPERSEDED` rather
than overwriting, so what you already paid stays reproducible:

```bash
curl -X POST http://localhost:8080/api/payroll/regenerate -H 'Content-Type: application/json' -d '{"employeeId":"EMP001","month":9,"year":2026,"advanceDeduction":1000,"canteen":300,"generatedBy":"HR001"}'
```

See the audit trail:

```bash
curl "http://localhost:8080/api/payroll/employee/EMP001/revisions?month=9&year=2026"
```

Every payroll row snapshots the salary structure, the rule percentages and the
attendance figures at generation time - so raising someone's salary today never
changes last month's payslip.

### Other reads

```bash
curl "http://localhost:8080/api/payroll?month=9&year=2026"
```

```bash
curl http://localhost:8080/api/payroll/employee/EMP001
```

### Debugging a wrong number

`GET /api/payroll?month=&year=` returns the stored `Payroll` rows as-is - the
full snapshot, but only what was true at generation time. When a net salary
looks wrong and you need to see *why* without recomputing by hand:

```bash
curl "http://localhost:8080/api/payroll/debug?month=9&year=2026" -H "Authorization: Bearer $TOKEN"
```

Same scope as the call above, but every row also carries a live re-read of
the employee's current `grossSalary`/`pfBasic` and the company's current
`SalaryRule` percentages next to what was actually stored, plus two flags:

| Field | True means |
|---|---|
| `masterDataDrifted` | The employee's salary/PF-basic changed *after* this payroll was generated |
| `ruleDrifted` | The company's `SalaryRule` percentages changed *after* this payroll was generated |

A `true` on either explains "why does this month look different" better than
re-deriving the calculation - the payroll was correct for the data it was
computed from, that data has since moved.

---

## 9. Loans, advances and fines

Anything an employee owes the company - a loan, a salary advance, a fine, or
any other recoverable amount - is held as a **balance**, not as a number
retyped on the payroll screen every month. Payroll reads that balance, so a
whole-company run recovers instalments with nobody entering an amount, and
"how much is left on this loan?" always has an answer.

### Giving a loan

```bash
curl -X POST http://localhost:8080/api/recoveries -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"employeeId":"EMP001","type":"LOAN","principalAmount":60000,"tenureMonths":12,"reason":"Home repair"}'
```

`type` is `LOAN`, `ADVANCE`, `FINE` or `OTHER`. Give either an
`installmentAmount` or a `tenureMonths` to spread it evenly; give neither and
the whole amount is recovered by the first payroll that can afford it - which
is what a fine usually wants. A loan starts recovering the month *after* it was
disbursed; everything else starts the month it was raised. Override with
`startMonth`/`startYear`, supplied together.

A loan can be recorded on any day, before or after a payroll run. `issuedOn`
defaults to today and accepts past, current or future dates; issuing requires
no generated attendance or payroll. An explicit start period may be the issue
month or any later month, never an earlier one. The loan default remains the
following month. Issuing or changing terms never rewrites an already-generated
payroll or payslip: the next eligible run uses it, or an explicitly regenerated
period recomputes it. Amounts must remain positive after rounding to two
decimal places.

Raise many at once from a CSV - a month's fine list, or a festival advance run:

```bash
curl -X POST http://localhost:8080/api/recoveries/bulk -H "Authorization: Bearer $TOKEN" -F "file=@loans.csv;type=text/csv"
```

```
employeeId,type,principalAmount,installmentAmount,tenureMonths,startMonth,startYear,issuedOn,reason,remarks
```

### What payroll does with it

Statutory and fixed deductions are settled first and in full - PF, ESIC, PT,
MLWF, TDS and canteen are obligations, not negotiable against a loan
instalment. Whatever is left above the net-pay floor is the budget recoveries
compete for, in this order:

```
ADVANCE -> LOAN -> FINE -> OTHER
```

**Whatever the month cannot afford is not lost.** It stays outstanding and is
taken from the next period, and the payroll row records the shortfall as
`recoveryCarriedForward` so a short recovery is visible rather than showing up
only as a balance that mysteriously failed to move. An ad-hoc `fine` or
`otherDeduction` typed straight onto the generate screen with nothing on file
behind it behaves the same way: the unaffordable part is raised as a recovery
for next month instead of being silently dropped.

The floor itself is `SalaryRule.recoveryMinimumNetPercent` (§3.1). At its
default of `0`, recoveries simply can never push net pay below zero; set it to
`30` and the employee always keeps at least 30% of what they earned that month,
however much they owe.

### Checking a balance

```bash
curl "http://localhost:8080/api/recoveries" -H "Authorization: Bearer $TOKEN"
curl "http://localhost:8080/api/recoveries/employee/EMP001/statement" -H "Authorization: Bearer $TOKEN"
curl "http://localhost:8080/api/recoveries/employee/EMP001/schedule?month=9&year=2026" -H "Authorization: Bearer $TOKEN"
```

The register lists everything the company is owed; the statement adds the full
ledger behind each balance; the schedule says what the next run will take - it
is what the Generate screen pre-fills so payroll is run seeing the amounts that
are about to apply.

An employee can read their own balance and their own slip shows it. Reading
another person's recoveries follows the same scoped pay-visibility rules as
salary data, including `PAY_READ`. `RECOVERY_MANAGE` authorizes a write, and
the target must also be an employee the caller may manage; HR cannot change
their own recoveries. Company admin accounts and contractor workers are not
recovery subjects.

### Settling one outside payroll

```bash
curl -X POST http://localhost:8080/api/recoveries/12/adjust -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"amount":5000,"remarks":"Paid by bank transfer"}'
curl -X POST http://localhost:8080/api/recoveries/12/waive  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"amount":2000,"remarks":"Written off on separation"}'
```

`adjust` records money that came back another way; `waive` writes it off.
Both need a reason and both write a ledger row - a balance is never edited in
place. `PUT /api/recoveries/{id}` reschedules the instalment or puts it
`ON_HOLD` (balance intact) while someone is on unpaid leave.
Paused loans remain outstanding in statements, payroll balances and final
settlements, but have no scheduled deduction. Settling the entire balance of
an active or paused loan closes it and removes it from the open register.
`POST /api/recoveries/{id}/cancel` withdraws one raised in error, and is
refused once anything has been recovered against it - waive the remainder
instead, so the ledger still explains where the money went.

### Regenerating a period

Payroll history is immutable: regenerating supersedes the old revision rather
than editing it. A recovery is a mutable balance, so the two only stay
consistent if every superseded recovery is explicitly handed back - which is
what `/api/payroll/regenerate` does before it recomputes. The reversal reads
the amount off the repayment row rather than recalculating it, because what a
period actually took depends on what it could afford, and an attendance
correction or a mid-period salary revision changes that.

The upshot: **regenerating never recovers the same instalment twice**, and
`regenerate=true` on a CSV bulk run is safe across a whole company. The
statement shows it plainly - `ISSUE`, `REPAYMENT`, `REVERSAL`, `REPAYMENT`.

---

## 10. Salary slips

### Print-ready

`GET /api/salary-slips/{employeeId}/print?month=9&year=2026` returns the slip as one
self-contained HTML page, with the company's logo at the top when the company has one.
It needs the bearer token like every other call, so it cannot be opened by typing the
address into a browser; the web app fetches it and opens it in a new tab, from where the
browser prints or saves it as PDF.

```bash
curl "http://localhost:8080/api/salary-slips/EMP001/print?month=9&year=2026" -H "Authorization: Bearer $TOKEN" -o slip.html
```

The layout is a Thymeleaf template, `src/main/resources/templates/salary-slip.html`.
Change the look there; the figures come from `SalarySlipService`.

### JSON

```bash
curl "http://localhost:8080/api/salary-slips/EMP001?month=9&year=2026"
```

Includes the attendance summary, itemised earnings and deductions, net pay and
the amount in words (Indian numbering - lakh/crore).

### CSV for the whole month

```bash
curl -OJ "http://localhost:8080/api/salary-slips/export?month=9&year=2026"
```

Slips are read straight from the payroll snapshot - nothing is recalculated, so
reprinting an old month always gives the same figures.

---

## 11. Reports and dashboard

```bash
curl "http://localhost:8080/api/dashboard?asOf=2026-09-15"
```

Cards: total employees, present today, absent today, on leave, pending leave
requests, unscheduled tomorrow, payroll generated this month, upcoming birthdays
and work anniversaries. Charts: 14-day attendance trend, department strength,
6-month payroll cost, leave usage by type.

| Report | Endpoint |
|---|---|
| Employee master | `GET /api/reports/employees` |
| Monthly attendance | `GET /api/reports/attendance/monthly?month=2026-09` |
| Late coming | `GET /api/reports/attendance/late-coming?month=2026-09` |
| Absent | `GET /api/reports/attendance/absent?month=2026-09` |
| Overtime | `GET /api/reports/attendance/overtime?month=2026-09` |
| LOP | `GET /api/reports/attendance/lop?month=2026-09` |
| Leave balances | `GET /api/reports/leave-balances?year=2026` |
| Payroll | `GET /api/reports/payroll?month=9&year=2026` |
| Payroll by department | `GET /api/reports/payroll/by-department?month=9&year=2026` |
| Payroll by company | `GET /api/reports/payroll/by-company?month=9&year=2026` |
| PF | `GET /api/reports/statutory/pf?month=9&year=2026` |
| Professional tax | `GET /api/reports/statutory/professional-tax?month=9&year=2026` |
| ESIC | `GET /api/reports/statutory/esic?month=9&year=2026` |

Reports aggregate what attendance and payroll already recorded - they never
recalculate, so a report can never disagree with a salary slip.

Attendance reports use `month=yyyy-MM`; payroll reports use separate `month` and
`year` numbers.

Every report above covers **your own employees only**. A labour contractor's
workers are excluded from all of them - including the PF, ESIC and
professional-tax returns, which is the point: you do not file statutory
returns for somebody else's staff. Their attendance has its own reports below.

### 11.1 Contractor attendance reports

The whole point of registering a contractor's workers is to hand the
contractor a defensible attendance sheet they can run their own payroll from.

```bash
# The month's sheet for one contractor: a cover line plus one row per worker
curl "http://localhost:8080/api/contractors/2/reports/attendance/monthly?month=2026-09"

# The same thing as a CSV to send them - the contractor's totals are appended
# below the rows, so the figure they invoice against travels in the same file
curl -OJ "http://localhost:8080/api/contractors/2/reports/attendance/monthly/export?month=2026-09"

# The day-by-day register behind those totals, for when a figure is queried
curl "http://localhost:8080/api/contractors/2/reports/attendance/daily?from=2026-09-01&to=2026-09-30"

# Every contractor's month, one line each - the side-by-side view when you
# have more than one agency on site
curl "http://localhost:8080/api/contractors/reports/attendance/summary?month=2026-09"
```

| Report | Endpoint |
|---|---|
| One contractor's month | `GET /api/contractors/{id}/reports/attendance/monthly?month=2026-09` |
| ... as CSV | `GET /api/contractors/{id}/reports/attendance/monthly/export?month=2026-09` |
| Daily register | `GET /api/contractors/{id}/reports/attendance/daily?from=&to=` |
| ... as CSV | `GET /api/contractors/{id}/reports/attendance/daily/export?from=&to=` |
| All contractors, one line each | `GET /api/contractors/reports/attendance/summary?month=2026-09` |
| ... as CSV | `GET /api/contractors/reports/attendance/summary/export?month=2026-09` |

Two figures on these are worth knowing before you send one out:

- **`workersWithoutAttendance`** on the summary line counts workers with no
  generated attendance for the period at all. Anything above zero means the
  report is not ready - generate it first, or those people read as having
  worked nothing.
- **`recordStatus`** on each day of the register is `GENERATED` or `MANUAL`.
  A day somebody corrected by hand is disclosed as such rather than presented
  as a device reading, which is the difference between a report that survives
  a dispute and one that does not.

The order for a contractor is the same as for your own staff, minus payroll:
onboard the contractor, add their workers, roster them, generate, report.

```bash
# 1. Onboard the contractor
curl -X POST http://localhost:8080/api/contractors -H 'Content-Type: application/json' -d '{
  "contractorCode": "ACME", "contractorName": "Acme Manpower Services",
  "contactPerson": "Sanjay Kale", "email": "sanjay@acmemanpower.example"
}'

# 2. Add a worker. Identity and a supervisor of yours - nothing else. There is
#    deliberately no salary field: you do not pay these people.
curl -X POST http://localhost:8080/api/contractors/2/employees -H 'Content-Type: application/json' -d '{
  "userId": "ACM001", "employeeCode": "AC-001", "employeeName": "Ravi Kumar",
  "supervisorUserId": "SUP001", "joiningDate": "2026-08-01"
}'

# 3. Roster them - the ordinary shift-schedule endpoints, on your own shifts
curl -X POST http://localhost:8080/api/shift-schedules/bulk -H 'Content-Type: application/json' -d '{
  "userIds": ["ACM001"], "fromDate": "2026-09-01", "toDate": "2026-09-30",
  "shiftCode": "GENERAL", "weekOffDays": ["SUNDAY"], "skipHolidays": true
}'

# 4. Generate their attendance. Scoped to this contractor - it never touches
#    your own staff, and POST /api/attendance/generate never touches theirs.
curl -X POST "http://localhost:8080/api/contractors/2/attendance/generate?month=2026-09"
```

`includeUnrostered` defaults to **false** here, the opposite of the company
console. A contractor's workers are rostered only for the days they are
actually sent in, so an unrostered day means "not deployed" - marking it
absent would put a dispute on their invoice rather than surface a rostering
gap. Set `?includeUnrostered=true` only if you roster the contractor for every
calendar day.

---

## 12. Full API reference

| Module | Base path |
|---|---|
| Auth (login/refresh/logout/change-password) | `/api/auth` - see [SECURITY.md](SECURITY.md) |
| Companies | `/api/companies` (`POST /onboard` creates the company plus its first admin - see [SECURITY.md](SECURITY.md)); `GET`/`PUT`/`DELETE /{id}/logo` for the company's logo |
| Departments | `/api/departments` |
| Designations | `/api/designations` |
| Categories | `/api/categories` (employee grade - Worker, Supervisor, Manager, Director, ...; company-defined, same pattern as departments/designations) |
| Employees | `/api/employees` (`POST /bulk-import` - CSV bulk onboarding, `?format=csv` for a downloadable credentials sheet; `POST /{id}/salary-revision`, `GET /{id}/salary-revisions` - hike/promotion history). Your own staff only - a labour contractor's workers are never returned here, and never accepted for a write |
| Contractors | `/api/contractors` - labour contractors, the workforce they deploy, that workforce's attendance and the reports sent back to them. See [section 11.1](#111-contractor-attendance-reports) |
| Shift master | `/api/shifts` |
| Shift scheduling | `/api/shift-schedules` (`POST /bulk/varied`, `POST /bulk/csv` - per-employee shift, unlike `/bulk`'s one-shift-for-all; `GET /{userId}?includeUsual=true` - one roster with the usual shift filled in) |
| Attendance | `/api/attendance` (`POST /generate`, `GET /{userId}/records`, `PUT /{userId}/{date}`, `POST /{userId}/unlock`, `POST /bulk-upload` and `POST /bulk-upload/csv` - declare days with no punch times; `POST /summary-upload`, `POST /summary-upload/csv?month=`, `GET /summary-upload?month=`, `DELETE /summary-upload/{userId}?month=` - attendance kept by hand, one line of totals per employee per month) |
| Attendance rules | `/api/attendance-rules` |
| Holidays | `/api/holidays` |
| Leave | `/api/leaves` (`GET /monthly-summary` - leave entered in monthly attendance summaries, undated) (`POST /hr-create` - HR-direct already-approved entry; `POST /bulk-import` - its CSV bulk variant). Every response carries `approvalFlow`: `SUPERVISOR_THEN_HR`, `HR_ONLY` or `AUTO_APPROVE` |
| Leave balances | `/api/leave-balances` |
| Salary rules | `/api/salary-rules` |
| Payroll | `/api/payroll` (`POST /bulk-generate` - CSV bulk run; `GET /debug` - full per-employee breakdown with live drift flags) |
| Loans & recoveries | `/api/recoveries` (`POST /bulk` - CSV bulk issue; `GET /employee/{id}/statement` - balances plus the full ledger; `GET /employee/{id}/schedule` - what the next run will take; `POST /{id}/waive`, `/adjust`, `/cancel`) |
| Salary slips | `/api/salary-slips` |
| Reports | `/api/reports` |
| Dashboard | `/api/dashboard` |
| Audit logs | `/api/audit-logs` - ADMIN/platform only, see [SECURITY.md](SECURITY.md) |

Masters follow standard REST: `POST` create, `PUT /{id}` update, `GET /{id}`,
`GET` list, `DELETE /{id}`.

### Error format

Every failure returns the same shape:

```json
{
  "timestamp": "2026-08-03T11:24:17.874335Z",
  "status": 400,
  "error": "Bad Request",
  "message": "Supervisor SUP001 does not manage employee HR001",
  "path": "/api/shift-schedules"
}
```

| Status | Means |
|---|---|
| `400` | Validation failure or a broken business rule - the message says which |
| `404` | Referenced record does not exist |
| `409` | Duplicate code, or the payroll period is already generated |

---

## 13. Troubleshooting

**Everyone shows as absent, whole month is LOP**
No shift roster for that month. Assign shifts, then re-read attendance.

**An employee shows zero attendance while others are fine**
Their `userId` does not match the `user_id` the device writes. Check with:

```bash
psql -h localhost -U postgres -d alsama -c "SELECT DISTINCT user_id FROM device_logs;"
```

**`invalidPunches` is high**
People are badging once. Those days are flagged rather than silently counted as
absent - fix the punches in `device_logs`, then re-read attendance.

If it is specifically **long overtime days** being flagged, the exit punch fell
outside the shift's `overtimeWindowMinutes` (default 4 hours past the scheduled
end). Raise it on that shift and re-read attendance.

**Approved leave still shows as LOP**
It is only `SUPERVISOR_APPROVED`, not `APPROVED`. Only final HR approval counts.
Also check the leave falls on scheduled working days - leave on a weekly off or
holiday is not consumed and does not offset LOP.

**`409 Payroll already generated`**
Use `/api/payroll/regenerate` instead of `/generate`.

**Salary breakup looks wrong after changing the salary rule**
The breakup is computed at write time, so an existing employee is not
recomputed just because the rule changed. Fix one employee with `POST
/api/employees/{id}/salary-structure/regenerate`, or every non-overridden
employee at once with `POST /api/employees/salary-structure/regenerate-all`.
See §3.4.1.

**Overtime hours are recorded but nothing is paid**
The employee has `overtimeEligible: false`.

**Sundays are being counted as absent**
The roster was created without `weekOffDays`. Re-run the bulk assignment with
`"weekOffDays":["SUNDAY"]` and `"overwriteExisting":true`.

**Holidays are being counted as working days**
Either the holiday is not in `/api/holidays`, or it is marked
`optionalHoliday: true` (optional holidays stay working days by design).

---

## 14. Before going live

For an existing database, apply
[`2026-10-10-recoveries-attendance-exemption.sql`](docs/migrations/2026-10-10-recoveries-attendance-exemption.sql)
before starting this restored feature. It initializes the new employee
`attendance_exempt` flag to false and the salary-rule recovery floor to zero,
then enforces their defaults. Existing payroll recovery-balance snapshots stay
null; no historical amount is guessed or recomputed. The script is supplied
for deployment and has not been executed against a production database.

**All `/api/**` endpoints require a bearer token, and each one requires a
specific permission** (see [SECURITY.md](SECURITY.md) for the full matrix) -
log in via `POST /api/auth/login` first. Multi-tenant company isolation,
"view only my own data" self-service scoping, full audit coverage with
retention/export, and dynamic role/permission management are all built now
(Phases 3-10) - see [SECURITY.md](SECURITY.md) for the phase-by-phase
detail and the current, much shorter "Not yet built" list (mainly: a true
self-service password-recovery flow, since there's no email delivery
infrastructure to build it on - an ADMIN/HR-triggered reset exists instead).

Also worth doing before real use:

- Set `hrms.seed.enabled=false` and remove the demo employees.
- Set `DB_USERNAME`/`DB_PASSWORD`/`JWT_SECRET` via environment variables - see
  [SECURITY.md](SECURITY.md). The values in `application.properties` are
  local-development defaults only.
- Move off `ddl-auto=update` to managed migrations.
- If this database predates Phase 6 (`SECURITY.md`), run
  [`docs/migrations/2026-08-08-per-company-masters.sql`](docs/migrations/2026-08-08-per-company-masters.sql)
  by hand once - `ddl-auto=update` adds the new `company_id` columns on its
  own, but cannot drop the old single-column unique index on
  `department`/`designation`/`shift`, so two companies can't share a code
  until that manual step runs.
