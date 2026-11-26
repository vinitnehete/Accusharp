package com.accusharp.hrms.service.payroll;

import com.accusharp.hrms.dto.PayrollDebugRow;
import com.accusharp.hrms.dto.PayrollRequest;
import com.accusharp.hrms.entity.AttendanceSummaryUpload;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.MonthlyAttendanceSummary;
import com.accusharp.hrms.entity.Payroll;
import com.accusharp.hrms.entity.SalaryRevision;
import com.accusharp.hrms.entity.SalaryRule;
import com.accusharp.hrms.entity.WorkPolicy;
import com.accusharp.hrms.enums.AuditOutcome;
import com.accusharp.hrms.enums.PayrollMode;
import com.accusharp.hrms.enums.PayrollStatus;
import com.accusharp.hrms.enums.StatutoryDeduction;
import com.accusharp.hrms.enums.RecoveryType;
import com.accusharp.hrms.exception.ConflictException;
import com.accusharp.hrms.exception.NotFoundException;
import com.accusharp.hrms.repository.PayrollRepository;
import com.accusharp.hrms.repository.SalaryRevisionRepository;
import com.accusharp.hrms.service.AuditService;
import com.accusharp.hrms.service.EmployeeService;
import com.accusharp.hrms.service.HolidayService;
import com.accusharp.hrms.service.SalaryRuleService;
import com.accusharp.hrms.service.attendance.AttendanceService;
import com.accusharp.hrms.service.attendance.AttendanceSummaryUploadService;
import com.accusharp.hrms.service.calculation.DeductionCalculationService;
import com.accusharp.hrms.service.calculation.LopCalculationService;
import com.accusharp.hrms.service.calculation.SalaryCalculationService;
import com.accusharp.hrms.service.leave.LeaveAccrualService;
import com.accusharp.hrms.service.policy.WorkPolicyResolver;
import com.accusharp.hrms.service.recovery.RecoveryPlan;
import com.accusharp.hrms.service.recovery.RecoveryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The final aggregation layer. Payroll consumes employee master data,
 * attendance, leave, the holiday calendar, the shift roster and the salary
 * rules, and writes one immutable record per employee per period.
 *
 * <p>Immutability is real: regenerating does not overwrite. The existing row is
 * marked {@link PayrollStatus#SUPERSEDED} and a new revision is inserted, so a
 * salary slip printed last month can always be reproduced exactly.
 *
 * <p>Two payment models are supported:
 * <ul>
 *   <li><b>DAY_WISE</b> - paid against attended days over a fixed payable-day
 *       base (26 by default), with overtime on hours beyond the standard day.</li>
 *   <li><b>everyone else</b> - salaried against the full calendar month
 *       (week-offs included, unlike DAY_WISE), reduced only by whatever LOP
 *       the generated attendance found. Overtime is still computed and shown
 *       as its own line, never part of this proration.</li>
 * </ul>
 *
 * <p>Loan, advance, fine and other recoveries are not numbers this receives -
 * they are read from the employee's balance (see {@code RecoveryService}) and
 * clamped to what the period can afford, with the shortfall left outstanding
 * for the next one. That is why {@link #regenerate} has to hand back what the
 * superseded revision recovered before recomputing: immutable payroll history
 * and a mutable balance only stay consistent if every superseded recovery is
 * explicitly reversed.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PayrollService {

    /** {@link Payroll#getAttendanceSource()} for a month paid from an uploaded monthly summary. */
    public static final String ATTENDANCE_FROM_UPLOADED_SUMMARY = "UPLOADED_SUMMARY";

    private static final int SCALE = SalaryCalculationService.SCALE;

    private final PayrollRepository payrollRepository;
    private final SalaryRevisionRepository salaryRevisionRepository;
    private final EmployeeService employeeService;
    private final SalaryRuleService salaryRuleService;
    private final AttendanceService attendanceService;
    private final SalaryCalculationService salaryCalculationService;
    private final DeductionCalculationService deductionCalculationService;
    private final LopCalculationService lopCalculationService;
    private final PayBehaviourResolver payBehaviourResolver;
    private final RecoveryService recoveryService;
    private final AuditService auditService;
    private final LeaveAccrualService leaveAccrualService;
    private final WorkPolicyResolver workPolicyResolver;
    private final AttendanceSummaryUploadService summaryUploadService;
    private final HolidayService holidayService;

    /**
     * Generates the period once; a second call is a conflict.
     *
     * <p>Tenant-checks {@code employeeId} before the existence check below,
     * not after - otherwise a cross-company id's 409-vs-404 would leak
     * whether that other company already generated payroll for this period,
     * a one-bit information leak {@code build()}'s own (later) check
     * wouldn't have prevented.
     */
    @Transactional
    public Payroll generate(PayrollRequest request) {
        employeeService.getEntityByUserId(request.getEmployeeId());
        payrollRepository.findByEmployeeIdAndMonthAndYearAndStatus(
                        request.getEmployeeId(), request.getMonth(), request.getYear(), PayrollStatus.GENERATED)
                .ifPresent(existing -> {
                    throw new ConflictException("Payroll already generated for " + request.getEmployeeId()
                            + " for " + request.getMonth() + "/" + request.getYear()
                            + " - use the regenerate endpoint");
                });
        return build(request, 1);
    }

    /**
     * Recomputes the period from current data. The previous revision is kept
     * and marked superseded rather than edited.
     *
     * <p>Tenant-checks {@code employeeId} before touching {@code current} -
     * otherwise a cross-company id would get marked {@link
     * PayrollStatus#SUPERSEDED} and persisted before {@code build()}'s own
     * check ever ran, saved from actually happening only by this whole
     * method being one transaction that then rolls back - correct by
     * accident, not by design.
     */
    @Transactional
    public Payroll regenerate(PayrollRequest request) {
        employeeService.getEntityByUserId(request.getEmployeeId());
        Payroll current = payrollRepository.findByEmployeeIdAndMonthAndYearAndStatus(
                        request.getEmployeeId(), request.getMonth(), request.getYear(), PayrollStatus.GENERATED)
                .orElseThrow(() -> NotFoundException.of("Payroll",
                        request.getEmployeeId() + " " + request.getMonth() + "/" + request.getYear()));

        current.setStatus(PayrollStatus.SUPERSEDED);
        payrollRepository.save(current);

        // Give back whatever the superseded revision recovered against the
        // employee's loans, advances and fines before the replacement runs -
        // otherwise every regeneration collects the same instalment a second
        // time, and a CSV bulk run with regenerate=true does it across the
        // whole company at once. Reverses the recorded amounts rather than
        // recomputing them: what a period actually took depends on what it
        // could afford, which an attendance correction or a mid-period salary
        // revision changes. Safe to do before build(): this method is one
        // transaction, so a failure below rolls the restored balances back
        // with everything else.
        recoveryService.reverseForPayroll(current, request.getGeneratedBy());

        log.info("payroll.regenerate employeeId={} period={}/{} previousRevision={}",
                request.getEmployeeId(), request.getMonth(), request.getYear(), current.getRevision());
        return build(request, current.getRevision() + 1);
    }

    /**
     * Employee ids in the caller's active roster that don't yet have a
     * {@link PayrollStatus#GENERATED} row for this period - what the
     * whole-company batch loops over.
     *
     * <p>Deliberately just a list, not the generation itself: generating each
     * employee has to happen as its own top-level call through {@link
     * #generate}, each in its own transaction, so that one employee's failure
     * (a roster gap, missing attendance) can't roll back everyone else's
     * already-committed payroll for the same run. A single {@code
     * @Transactional} method looping over the whole batch could not do that
     * - see {@code PayrollController#generateForAll}, which is where that
     * per-employee isolation actually lives, the same pattern {@code
     * PayrollController#bulkGenerate} already used for the CSV path.
     */
    @Transactional(readOnly = true)
    public List<String> pendingGenerationEmployeeIds(int month, int year) {
        // Everyone on the books that month, leavers included - their final month is paid.
        List<Employee> employees = employeeService.getEntitiesOnBooksInExceptCaller(YearMonth.of(year, month));

        // One IN-clause query for "who's already generated this period" instead
        // of one findBy... per employee.
        List<String> employeeIds = employees.stream().map(Employee::getUserId).toList();
        Set<String> alreadyGenerated = payrollRepository
                .findAllByEmployeeIdInAndMonthAndYearAndStatus(employeeIds, month, year, PayrollStatus.GENERATED)
                .stream().map(Payroll::getEmployeeId).collect(Collectors.toSet());

        return employeeIds.stream().filter(id -> !alreadyGenerated.contains(id)).toList();
    }

    /**
     * Every read below resolves the owning employee through
     * {@code EmployeeService} before returning anything - that is where
     * tenant isolation actually lives (see {@code EmployeeService}'s
     * Javadoc), so a numeric payroll id or an employee id string from
     * another company yields the identical 404 an unknown one would.
     */
    @Transactional(readOnly = true)
    public Payroll getById(Long id) {
        Payroll payroll = payrollRepository.findById(id).orElseThrow(() -> NotFoundException.of("Payroll", id));
        employeeService.getEntityByUserId(payroll.getEmployeeId());
        employeeService.assertSelfOrManages(payroll.getEmployeeId());
        employeeService.assertCanSeePayOf(payroll.getEmployeeId());
        return payroll;
    }

    @Transactional(readOnly = true)
    public Payroll getCurrent(String employeeId, int month, int year) {
        employeeService.getEntityByUserId(employeeId);
        employeeService.assertSelfOrManages(employeeId);
        employeeService.assertCanSeePayOf(employeeId);
        return payrollRepository.findByEmployeeIdAndMonthAndYearAndStatus(
                        employeeId, month, year, PayrollStatus.GENERATED)
                .orElseThrow(() -> NotFoundException.of("Payroll", employeeId + " " + month + "/" + year));
    }

    @Transactional(readOnly = true)
    public List<Payroll> getRevisions(String employeeId, int month, int year) {
        employeeService.getEntityByUserId(employeeId);
        employeeService.assertSelfOrManages(employeeId);
        employeeService.assertCanSeePayOf(employeeId);
        return payrollRepository.findAllByEmployeeIdAndMonthAndYearOrderByRevisionDesc(employeeId, month, year);
    }

    @Transactional(readOnly = true)
    public List<Payroll> getHistory(String employeeId) {
        employeeService.getEntityByUserId(employeeId);
        employeeService.assertSelfOrManages(employeeId);
        employeeService.assertCanSeePayOf(employeeId);
        return payrollRepository.findAllByEmployeeIdOrderByYearDescMonthDesc(employeeId);
    }

    /**
     * A period's generated payroll, for exactly the employees the caller may
     * see: HR/ADMIN the whole company, a SUPERVISOR their own team, an EMPLOYEE
     * themselves (see {@link EmployeeService#getVisibleEntities()}).
     *
     * <p>{@code Payroll} has no {@code company_id} column of its own (only a
     * denormalized {@code companyName} string), so it is filtered by those
     * employees' {@code userId}s - deactivated employees included, since a
     * paid period must stay auditable after someone leaves.
     *
     * <p>The only way to read a period. Reports and the dashboard used to read
     * an unrestricted company-wide version, which handed any SUPERVISOR the
     * whole company's payroll through the API.
     */
    @Transactional(readOnly = true)
    public List<Payroll> getPeriodForCaller(int month, int year) {
        Set<String> visibleUserIds = employeeService.getVisibleEntities().stream()
                .map(Employee::getUserId)
                .collect(Collectors.toSet());
        // Scope decides whose records; pay visibility decides whose pay - a
        // supervisor's team scope alone yields only their own payroll.
        Predicate<String> seesPay = employeeService.payVisibility();
        if (visibleUserIds.isEmpty()) {
            return List.of();
        }
        // Asked for by employee: another company's payroll rows are never loaded.
        return payrollRepository.findAllByEmployeeIdInAndMonthAndYearAndStatus(
                        visibleUserIds, month, year, PayrollStatus.GENERATED).stream()
                .filter(payroll -> seesPay.test(payroll.getEmployeeId()))
                .toList();
    }

    /**
     * Same scope as {@link #getPeriodForCaller}, but every field the
     * calculation consumed and produced, plus a live re-read of the
     * employee's master salary data and the company's current {@code
     * SalaryRule} - so a wrong number can be traced to its cause (bad
     * attendance input, a stale rule the payroll predates, a rule or salary
     * edited after generation) without recomputing anything by hand. See
     * {@link PayrollDebugRow}.
     */
    @Transactional(readOnly = true)
    public List<PayrollDebugRow> getPeriodDebugForCaller(int month, int year) {
        List<Payroll> period = getPeriodForCaller(month, year);
        Map<String, Employee> employeesByUserId = employeeService.getAllEntities().stream()
                .collect(Collectors.toMap(Employee::getUserId, Function.identity(), (a, b) -> a));

        // Total still owed right now, so the debug row can show the live
        // balance beside the closing balance this payroll snapshotted - the
        // drift that says "a loan was issued, waived or recovered elsewhere
        // after this run". Batched for the whole period rather than read per
        // row, same as the already-generated lookup in
        // pendingGenerationEmployeeIds.
        Map<String, BigDecimal> liveOutstanding = recoveryService.outstandingByEmployee(
                period.stream().map(Payroll::getEmployeeId).collect(Collectors.toSet()));

        return period.stream()
                .sorted(Comparator.comparing(Payroll::getEmployeeId))
                .map(payroll -> toDebugRow(payroll, employeesByUserId.get(payroll.getEmployeeId()),
                        liveOutstanding.getOrDefault(payroll.getEmployeeId(),
                                BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_UP))))
                .toList();
    }

    private PayrollDebugRow toDebugRow(Payroll p, Employee employee, BigDecimal liveTotalOutstanding) {
        BigDecimal liveGrossSalary = employee == null ? null : employee.getGrossSalary();
        BigDecimal livePfBasic = employee == null ? null : employee.getPfBasic();
        SalaryRule liveRule = employee == null ? null
                : salaryRuleService.getActiveRuleForCompany(employee.getCompany());

        boolean masterDataDrifted = employee != null
                && (differs(p.getGrossSalary(), liveGrossSalary) || differs(p.getPfBasic(), livePfBasic));
        boolean ruleDrifted = liveRule != null
                && (differs(p.getRuleBasicDaPercent(), liveRule.getBasicDaPercent())
                    || differs(p.getRulePfPercent(), liveRule.getPfPercent())
                    || differs(p.getRuleEsicPercent(), liveRule.getEsicPercent())
                    || differsInt(p.getRuleDayWiseDaysInMonth(), liveRule.getDayWiseDaysInMonth())
                    || differs(p.getRuleStandardHoursPerDay(), liveRule.getStandardHoursPerDay())
                    || differs(p.getRuleOvertimeRateMultiplier(), liveRule.getOvertimeRateMultiplier())
                    || differs(p.getRuleRecoveryMinimumNetPercent(), liveRule.getRecoveryMinimumNetPercent()));

        return new PayrollDebugRow(
                p.getId(), p.getEmployeeId(), p.getEmployeeName(), p.getEmployeeCode(), p.getCompanyName(),
                p.getDepartmentName(), p.getDesignationName(),
                p.getEmploymentStatus() == null ? null : p.getEmploymentStatus().name(),
                p.getRevision(), p.getStatus() == null ? null : p.getStatus().name(),
                p.getGeneratedAt() == null ? null : p.getGeneratedAt().toString(), p.getGeneratedBy(),

                p.getDaysInMonth(), p.getWorkingDays(), p.getPresentDays(), p.getPaidLeaveDays(), p.getLopDays(),
                p.getPayableDays(), p.getTotalHours(), p.getOvertimeHours(), p.getPerDay(), p.getPerHour(),

                p.getEarnBasicDA(), p.getEarnHra(), p.getEarnConveyance(), p.getEarnEducation(), p.getEarnMedical(),
                p.getEarnOther(), p.getBonus(), p.getIncentive(), p.getOtAllowance(), p.getEarnGrossSalary(),
                p.getTotalEarnings(),

                p.getPf(), p.getEarnPf(), p.getPfDeduction(), p.getEsic(), p.getProfessionalTax(), p.getMlwf(),
                p.getTds(), p.getAdvanceDeduction(), p.getLoanDeduction(), p.getFine(), p.getOtherDeduction(),
                p.getCanteen(), p.getLopDeduction(), p.getTotalDeduction(), p.getNetSalary(),

                p.getLoanOpeningBalance(), p.getLoanClosingBalance(),
                p.getAdvanceOpeningBalance(), p.getAdvanceClosingBalance(),
                p.getFineOpeningBalance(), p.getFineClosingBalance(),
                p.getOtherOpeningBalance(), p.getOtherClosingBalance(),
                p.getRecoveryCarriedForward(), liveTotalOutstanding,

                p.getGrossSalary(), liveGrossSalary, p.getPfBasic(), livePfBasic,

                p.getRuleBasicDaPercent(), liveRule == null ? null : liveRule.getBasicDaPercent(),
                p.getRulePfPercent(), liveRule == null ? null : liveRule.getPfPercent(),
                p.getRuleEsicPercent(), liveRule == null ? null : liveRule.getEsicPercent(),
                p.getRuleDayWiseDaysInMonth(), liveRule == null ? null : liveRule.getDayWiseDaysInMonth(),
                p.getRuleStandardHoursPerDay(), liveRule == null ? null : liveRule.getStandardHoursPerDay(),
                p.getRuleOvertimeRateMultiplier(), liveRule == null ? null : liveRule.getOvertimeRateMultiplier(),
                p.getRuleRecoveryMinimumNetPercent(),
                liveRule == null ? null : liveRule.getRecoveryMinimumNetPercent(),

                masterDataDrifted, ruleDrifted);
    }

    private static boolean differs(BigDecimal stored, BigDecimal live) {
        if (stored == null || live == null) {
            return false;
        }
        return stored.compareTo(live) != 0;
    }

    private static boolean differsInt(Integer stored, Integer live) {
        if (stored == null || live == null) {
            return false;
        }
        return !stored.equals(live);
    }

    // ---- the calculation ---------------------------------------------------

    private Payroll build(PayrollRequest request, int revision) {
        Employee employee = employeeService.getEntityByUserId(request.getEmployeeId());
        employeeService.assertNotCompanyAccount(employee);
        employeeService.assertNotSelf(employee.getUserId());
        // The employee's own company's rule, not the caller's - correct regardless of who is asking.
        SalaryRule rule = salaryRuleService.getActiveRuleForCompany(employee.getCompany());
        YearMonth period = YearMonth.of(request.getYear(), request.getMonth());

        EmployedWindow window = employedWindow(employee, period);

        // What process this employee actually follows. Nothing configured is the
        // state every company starts in: tracked, and paid from that attendance.
        Optional<WorkPolicy> workPolicy = workPolicyResolver.policyFor(employee, period.atEndOfMonth());
        boolean fixedMonthly = workPolicy.map(WorkPolicy::isFixedMonthly).orElse(false);

        // Pay from the attendance HR generated and reviewed - never from a
        // fresh recompute, which would discard their corrections. Refuses
        // outright if the period was never generated - unless this population is
        // paid a fixed monthly salary, where attendance is neither consulted nor
        // required and the month reads as employed throughout.
        // A month whose attendance was given as totals is paid from those totals;
        // otherwise from the days generated from punches.
        Optional<AttendanceSummaryUpload> uploaded = fixedMonthly ? Optional.empty()
                : summaryUploadService.find(employee.getUserId(), period);
        MonthlyAttendanceSummary attendance = fixedMonthly
                ? employedMonth(employee, period, window)
                : uploaded.isPresent()
                ? summaryUploadService.toSummary(uploaded.get(), employee)
                : attendanceService.getGeneratedSummary(employee, period);

        // Locked immediately after reading it, not after the calculation below -
        // otherwise a correction landing in that window commits successfully
        // (nothing locked yet) while this payroll is computed from what's now
        // stale data, and only gets locked afterward, hiding that it happened.
        // Safe to do this early: if anything below throws (including the
        // duplicate-insert race generate()/regenerate() already guard against),
        // this whole method's transaction rolls back and takes this lock write
        // with it - a failed generation never leaves a month locked with no
        // payroll to show for it.
        // Either source is frozen once it has been paid from - see the unlock.
        if (uploaded.isPresent()) {
            summaryUploadService.lock(uploaded.get(), employee);
        } else if (!fixedMonthly) {
            attendanceService.lockMonth(employee, period);
        }

        // Earned leave is credited here, from the same locked attendance this
        // payroll pays from - the one moment those figures cannot move again.
        // Idempotent per month, so a regeneration adjusts the credit rather than
        // adding a second one; a company with no EL rule posts nothing.
        leaveAccrualService.accrueMonth(employee, period, attendance);

        Payroll payroll = new Payroll();
        payroll.setEmployeeId(employee.getUserId());
        payroll.setMonth(request.getMonth());
        payroll.setYear(request.getYear());
        payroll.setRevision(revision);
        payroll.setStatus(PayrollStatus.GENERATED);

        // How this employee is paid, from their employment type if they have one
        // and otherwise from the legacy EmployeeStatus semantics - see
        // PayBehaviourResolver. Every `dayWise` branch below used to read
        // `employee.getStatus().isPaidPerAttendedDay()` directly; each is now a
        // named field, so a company can change one without changing the others.
        PayBehaviour behaviour = payBehaviourResolver.resolve(employee, rule);
        boolean dayWise = behaviour.isPaidPerAttendedDay();

        snapshotEmployee(payroll, employee);
        snapshotRule(payroll, rule);
        snapshotBehaviour(payroll, behaviour);
        payroll.setPayrollMode(fixedMonthly ? PayrollMode.FIXED_MONTHLY : PayrollMode.ATTENDANCE_BASED);
        payroll.setAttendanceSource(uploaded.isPresent() ? ATTENDANCE_FROM_UPLOADED_SUMMARY : null);
        workPolicy.ifPresent(policy -> {
            payroll.setWorkPolicyScope(policy.getScope());
            payroll.setWorkPolicyVersion(policy.getVersion());
        });

        // Base of the proration: the denominator every earning is divided by.
        // A per-attended-day type is paid against a fixed payable-day base;
        // a calendar-day type is salaried against the full month - week-offs
        // included, reduced only by whatever LOP the generated attendance found.
        BigDecimal totalDays = dayWise && !fixedMonthly
                ? BigDecimal.valueOf(behaviour.payableDaysCap())
                : BigDecimal.valueOf(period.lengthOfMonth());

        BigDecimal presentDays = attendance.getPresentDays();
        BigDecimal paidLeaveDays = paidLeaveDays(attendance);

        BigDecimal lopDays;
        BigDecimal payableDays;
        // Mandatory holidays paid into payableDays below; stays zero for every
        // model that already pays a holiday through the calendar month.
        BigDecimal paidHolidayDays = BigDecimal.ZERO;
        // Whether those holidays are paid as overtime hours rather than as days -
        // see holidaysPaidAsOvertime.
        boolean holidaysAsOvertime = false;
        if (fixedMonthly) {
            // The salary structure for the days employed: a full month pays in
            // full, and only a mid-period joiner or leaver is prorated. There is
            // nothing to be absent from, so there is no loss of pay either.
            lopDays = BigDecimal.ZERO.setScale(1, RoundingMode.HALF_UP);
            payableDays = window.days().min(totalDays);
        } else if (!behaviour.lopApplies()) {
            // Attendance is the pay: no LOP concept, you are paid what you worked.
            // Whether paid leave also earns a share of the fixed structure is now
            // its own flag rather than being implied by the same boolean - a
            // company can have a per-attended-day type that does pay for leave.
            lopDays = BigDecimal.ZERO.setScale(1, RoundingMode.HALF_UP);
            // A mandatory holiday is a paid day, not a day off without pay. The
            // other models already pay it (the salary covers the whole month and
            // a holiday is never LOP); here nothing did, because a holiday is
            // not a working day, so presentDays never counts it. Only the
            // employed window counts - a leaver is not paid a holiday after
            // relieving. presentDays itself is left alone; see
            // monthlyOvertimeHours for how the holiday meets the cap.
            // Less any a sandwich rule took away for not working either side of it.
            // A month given as totals has no stored days to read the holidays
            // from, so they come from the holiday calendar itself.
            long holidays = uploaded.isPresent()
                    ? calendarHolidayDays(employee, window)
                    : attendanceService.paidHolidayDays(employee.getUserId(), window.from(), window.to());
            paidHolidayDays = BigDecimal.valueOf(holidays)
                    .subtract(attendance.getSandwichHolidayDays()).max(BigDecimal.ZERO);
            BigDecimal attendedDays = behaviour.paidLeaveAddsPayableDays()
                    ? presentDays.add(paidLeaveDays)
                    : presentDays;
            holidaysAsOvertime = holidaysPaidAsOvertime(employee, behaviour);
            payableDays = attendedDays.add(holidaysAsOvertime ? BigDecimal.ZERO : paidHolidayDays).min(totalDays);
        } else {
            lopDays = attendance.getLopDays();
            // Capped by how many days of this period the employee was actually
            // employed - joiningDate/relievingDate may fall inside the period,
            // and attendance/roster data simply doesn't exist for days before
            // joining or after relieving, so lopDays alone never reflects that
            // gap. Without this, a mid-month joiner or leaver was paid for the
            // full calendar month instead of the days they were on the books.
            // A min(), not a further subtraction: if stray roster/attendance
            // rows exist past the employment window (e.g. relievingDate set
            // after a roster was already generated further out) they already
            // show up as LOP once, via calculatePayableDays below - subtracting
            // the employment-window gap again on top would double-penalize the
            // same days.
            payableDays = lopCalculationService.calculatePayableDays(totalDays, lopDays).min(window.days());
        }

        payroll.setDaysInMonth(period.lengthOfMonth());
        payroll.setWorkingDays((int) attendance.getWorkingDays());
        // DAY_WISE presentDays is capped at dayWiseDaysInMonth (26 by default)
        // to match payableDays, which is already capped the same way - a
        // day-wise worker present more days than the standard month (no
        // weekly off at all) is only ever paid for 26 of them, so the stored
        // figure shouldn't imply otherwise. Everyone else keeps the raw
        // attendance figure; they have no such cap.
        payroll.setPresentDays(dayWise ? presentDays.min(totalDays).setScale(1, RoundingMode.HALF_UP) : presentDays);
        payroll.setPaidLeaveDays(paidLeaveDays);
        payroll.setLopDays(lopDays);
        payroll.setPayableDays(payableDays);
        payroll.setTotalHours(attendance.getTotalHours());
        // A per-attended-day type has no fixed daily shift to measure each day's
        // overtime against - only a monthly expectation the month's total hours
        // are compared to. A calendar-day type keeps the attendance engine's
        // daily-summed value (each day measured against that day's own shift
        // length, and now against that day's own OVERTIME policy rule).
        // A holiday paid as hours is not a payable day, so it takes no slot of the
        // base either; it is one standard day's hours on top, as paid leave is.
        BigDecimal overtimeHours = behaviour.usesMonthlyOvertime()
                ? monthlyOvertimeHours(attendance.getTotalHours(), presentDays, paidLeaveDays,
                        holidaysAsOvertime ? BigDecimal.ZERO : paidHolidayDays, rule, behaviour)
                        .add(holidaysAsOvertime
                                ? paidHolidayDays.multiply(rule.getStandardHoursPerDay())
                                : BigDecimal.ZERO)
                        .setScale(SCALE, RoundingMode.HALF_UP)
                : attendance.getOvertimeHours();
        payroll.setOvertimeHours(overtimeHours);
        payroll.setHolidaysPaidAsOvertime(behaviour.isPaidPerAttendedDay() ? holidaysAsOvertime : null);

        // ---- earnings ------------------------------------------------------
        // Gross-derived lines (basicDA/hra/conveyance/education) are split across
        // any salary revision that took effect mid-period - see
        // resolveGrossSalarySegments's Javadoc for why overridden employees and
        // dayWise (no calendar-month proration to begin with) skip this and keep
        // the single current-structure calculation used everywhere else.
        if (behaviour.segmentedRevisionEarnings() && !employee.isSalaryStructureOverridden()) {
            setSegmentedGrossEarnings(payroll, employee, rule, window, totalDays, payableDays);
        } else {
            payroll.setEarnBasicDA(salaryCalculationService.prorate(employee.getBasicDA(), totalDays, payableDays));
            payroll.setEarnHra(salaryCalculationService.prorate(employee.getHra(), totalDays, payableDays));
            payroll.setEarnConveyance(salaryCalculationService.prorate(
                    employee.getConveyanceAllowance(), totalDays, payableDays));
            payroll.setEarnEducation(salaryCalculationService.prorate(
                    employee.getEducationAllowance(), totalDays, payableDays));
        }
        payroll.setEarnMedical(salaryCalculationService.prorate(
                employee.getMedicalAllowance(), totalDays, payableDays));
        payroll.setEarnOther(salaryCalculationService.prorate(
                employee.getOtherAllowance(), totalDays, payableDays));

        BigDecimal earnGross = deductionCalculationService.sum(
                payroll.getEarnBasicDA(), payroll.getEarnHra(), payroll.getEarnConveyance(),
                payroll.getEarnEducation(), payroll.getEarnMedical(), payroll.getEarnOther());
        payroll.setEarnGrossSalary(earnGross);

        BigDecimal perDay = salaryCalculationService.divide(employee.getGrossSalary(), totalDays);
        BigDecimal perHour = salaryCalculationService.divide(perDay, rule.getStandardHoursPerDay());
        payroll.setPerDay(perDay);
        payroll.setPerHour(perHour);
        payroll.setOtAllowance(overtimeAllowance(employee, overtimeHours, perHour, rule));

        payroll.setBonus(salaryCalculationService.scaled(request.getBonus()));
        payroll.setIncentive(salaryCalculationService.scaled(request.getIncentive()));

        BigDecimal totalEarnings = deductionCalculationService.sum(
                earnGross, payroll.getBonus(), payroll.getIncentive(), payroll.getOtAllowance());
        payroll.setTotalEarnings(totalEarnings);

        // ---- deductions ----------------------------------------------------
        // A work policy may leave statutory deductions out - a director outside
        // PF, say. Zero rather than skipped, so the PF/ESI/PT registers (which
        // list only non-zero rows) leave these people out too.
        Set<StatutoryDeduction> excluded = workPolicy.map(WorkPolicy::getExcludedDeductions).orElse(Set.of());
        BigDecimal earnPf = unlessExcluded(excluded, StatutoryDeduction.PF,
                deductionCalculationService.calculateEarnPf(employee.getPfBasic(), totalDays, payableDays));
        payroll.setPf(unlessExcluded(excluded, StatutoryDeduction.PF,
                deductionCalculationService.calculatePf(employee.getPfBasic(), rule)));
        payroll.setEarnPf(earnPf);
        payroll.setPfDeduction(deductionCalculationService.calculatePfDeduction(earnPf, rule));
        // Ceiling and percentage both apply to earnBasicDA (this period's earned
        // basicDA, attendance-prorated), not the full earnGross.
        payroll.setEsic(unlessExcluded(excluded, StatutoryDeduction.ESIC,
                deductionCalculationService.calculateEsic(payroll.getEarnBasicDA(), rule)));
        payroll.setProfessionalTax(unlessExcluded(excluded, StatutoryDeduction.PROFESSIONAL_TAX,
                deductionCalculationService.calculateProfessionalTax(employee.getGrossSalary(), rule)));
        payroll.setMlwf(unlessExcluded(excluded, StatutoryDeduction.MLWF,
                deductionCalculationService.calculateMlwf(request.getMonth(), rule)));
        payroll.setTds(salaryCalculationService.scaled(request.getTds()));
        payroll.setCanteen(salaryCalculationService.scaled(request.getCanteen()));

        // Reported for transparency only - the earnings above were already
        // prorated down by the same days, so adding it would deduct twice.
        payroll.setLopDeduction(deductionCalculationService.calculateLopDeduction(
                employee.getGrossSalaryWage(), totalDays, lopDays));

        // ---- recoveries ----------------------------------------------------
        // Statutory and fixed deductions are settled first and in full: PF,
        // ESIC, PT, MLWF, TDS and the canteen bill are obligations, not
        // negotiable against a loan instalment. Whatever is left above the
        // net-pay floor is the budget the recoveries compete for, in
        // RecoveryType order, and whatever doesn't fit stays outstanding for
        // the next period - which is what makes an unaffordable month a
        // deferral rather than a write-off.
        BigDecimal fixedDeductions = deductionCalculationService.sum(
                payroll.getPfDeduction(), payroll.getEsic(), payroll.getProfessionalTax(), payroll.getMlwf(),
                payroll.getTds(), payroll.getCanteen());
        BigDecimal recoveryBudget = recoveryBudget(totalEarnings, fixedDeductions, rule);

        RecoveryPlan recoveries = recoveryService.plan(
                employee.getUserId(), period, requestedRecoveries(request), recoveryBudget);
        applyRecoveries(payroll, recoveries);

        BigDecimal totalDeduction = fixedDeductions.add(recoveries.totalApplied())
                .setScale(SCALE, RoundingMode.HALF_UP);
        payroll.setTotalDeduction(totalDeduction);

        payroll.setNetSalary(totalEarnings.subtract(totalDeduction).setScale(SCALE, RoundingMode.HALF_UP));

        payroll.setGeneratedAt(Instant.now());
        payroll.setGeneratedBy(request.getGeneratedBy());

        log.info("payroll.generate employeeId={} period={}/{} revision={} payableDays={} net={}",
                payroll.getEmployeeId(), payroll.getMonth(), payroll.getYear(), revision,
                payableDays, payroll.getNetSalary());

        // Two concurrent generate()/regenerate() calls for the same employee/
        // period/revision can both pass the upfront existence check before
        // either commits; uk_payroll_period_revision then rejects the second
        // INSERT. Translate that race into the same friendly ConflictException
        // generate()'s own check throws, instead of the generic "Request
        // violates a database constraint" a raw DataIntegrityViolationException
        // would otherwise surface as.
        Payroll saved;
        try {
            saved = payrollRepository.save(payroll);
        } catch (DataIntegrityViolationException duplicate) {
            throw new ConflictException("Payroll already generated for " + employee.getUserId()
                    + " for " + payroll.getMonth() + "/" + payroll.getYear()
                    + " - use the regenerate endpoint");
        }
        // Only now can the ledger point at this payroll: the amounts had to be
        // known while the row was still being built (they set totalDeduction
        // and netSalary), but a REPAYMENT row needs the saved row's id to be
        // reversible if this revision is later superseded. Same transaction
        // throughout, so the balances and the payroll commit or roll back
        // together - a failed generation never leaves a loan half-recovered.
        recoveryService.commit(saved, recoveries, request.getGeneratedBy());

        auditService.record("PAYROLL_GENERATE", "Payroll", employee.getUserId(), AuditOutcome.SUCCESS,
                "period=" + payroll.getMonth() + "/" + payroll.getYear() + " revision=" + revision);

        return saved;
    }

    /**
     * What the period can spare for recoveries: everything earned, less the
     * deductions that are not negotiable, less the floor that protects the
     * employee's take-home ({@code SalaryRule.recoveryMinimumNetPercent} -
     * zero by default, which still means net pay can never go negative).
     *
     * <p>Never negative itself: a month whose statutory deductions already
     * exceed the floor recovers nothing at all rather than recovering a
     * negative amount, and the whole outstanding rolls to the next period.
     */
    private BigDecimal recoveryBudget(BigDecimal totalEarnings, BigDecimal fixedDeductions, SalaryRule rule) {
        BigDecimal floorPercent = rule.getRecoveryMinimumNetPercent() == null
                ? BigDecimal.ZERO
                : rule.getRecoveryMinimumNetPercent();
        BigDecimal floor = salaryCalculationService.percentOf(totalEarnings, floorPercent);
        return totalEarnings.subtract(fixedDeductions).subtract(floor)
                .max(BigDecimal.ZERO).setScale(SCALE, RoundingMode.HALF_UP);
    }

    /**
     * The caller's per-period overrides, keyed by type. A null entry is not
     * zero - it means "no override, use whatever the ledger schedules" (see
     * {@link PayrollRequest}), which is exactly what {@code generate-all} and
     * a CSV row with the column omitted send, and why those now recover
     * against outstanding loans instead of collecting nothing.
     */
    private Map<RecoveryType, BigDecimal> requestedRecoveries(PayrollRequest request) {
        Map<RecoveryType, BigDecimal> requested = new EnumMap<>(RecoveryType.class);
        putIfPresent(requested, RecoveryType.ADVANCE, request.getAdvanceDeduction());
        putIfPresent(requested, RecoveryType.LOAN, request.getLoanDeduction());
        putIfPresent(requested, RecoveryType.FINE, request.getFine());
        putIfPresent(requested, RecoveryType.OTHER, request.getOtherDeduction());
        return requested;
    }

    private void putIfPresent(Map<RecoveryType, BigDecimal> requested, RecoveryType type, BigDecimal amount) {
        if (amount != null) {
            requested.put(type, amount);
        }
    }

    /**
     * Writes the recovery figures onto the payroll: what was deducted, and
     * the balance either side of it.
     *
     * <p>The opening and closing balances are snapshotted for the same reason
     * every other figure on the row is - a slip reprinted next year has to
     * show what was owed at the time, not what {@code EmployeeRecovery} says
     * today - and {@code recoveryCarriedForward} records what the month was
     * due to take but couldn't afford, so a short recovery is visible on the
     * slip instead of only surfacing as a balance that mysteriously failed to
     * move.
     */
    private void applyRecoveries(Payroll payroll, RecoveryPlan plan) {
        payroll.setAdvanceDeduction(plan.applied(RecoveryType.ADVANCE));
        payroll.setAdvanceOpeningBalance(plan.opening(RecoveryType.ADVANCE));
        payroll.setAdvanceClosingBalance(plan.closing(RecoveryType.ADVANCE));

        payroll.setLoanDeduction(plan.applied(RecoveryType.LOAN));
        payroll.setLoanOpeningBalance(plan.opening(RecoveryType.LOAN));
        payroll.setLoanClosingBalance(plan.closing(RecoveryType.LOAN));

        payroll.setFine(plan.applied(RecoveryType.FINE));
        payroll.setFineOpeningBalance(plan.opening(RecoveryType.FINE));
        payroll.setFineClosingBalance(plan.closing(RecoveryType.FINE));

        payroll.setOtherDeduction(plan.applied(RecoveryType.OTHER));
        payroll.setOtherOpeningBalance(plan.opening(RecoveryType.OTHER));
        payroll.setOtherClosingBalance(plan.closing(RecoveryType.OTHER));

        payroll.setRecoveryCarriedForward(plan.totalCarriedForward());
    }

    /**
     * Overtime is paid only to eligible employees, on whichever
     * {@code overtimeHours} figure this employee's status uses - the
     * attendance engine's daily-summed value for everyone salaried, or
     * {@link #monthlyOvertimeHours} for DAY_WISE (see {@link #build}).
     */
    private BigDecimal overtimeAllowance(Employee employee, BigDecimal overtimeHours,
                                         BigDecimal perHour, SalaryRule rule) {
        if (!employee.isOvertimeEligible() || overtimeHours == null) {
            return BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_UP);
        }
        return overtimeHours
                .multiply(perHour)
                .multiply(rule.getOvertimeRateMultiplier())
                .setScale(SCALE, RoundingMode.HALF_UP);
    }

    /**
     * Sets the four gross-derived earning lines, splitting them across a
     * mid-period salary revision when one applies (see {@link
     * #resolveGrossSalarySegments}). When there's no such revision this
     * resolves to the exact same single calculation used before this existed
     * - the segment list is just the one segment at the employee's current
     * gross, so the {@code employee.getXxx()} fields (already derived from
     * that same gross by {@code SalaryCalculationService.applyCalculatedFields})
     * and a freshly re-derived structure agree to the cent.
     */
    private void setSegmentedGrossEarnings(Payroll payroll, Employee employee, SalaryRule rule,
                                            EmployedWindow window, BigDecimal totalDays, BigDecimal payableDays) {
        List<SalarySegment> segments = resolveGrossSalarySegments(employee, window);

        BigDecimal earnBasicDA = BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_UP);
        BigDecimal earnHra = BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_UP);
        BigDecimal earnConveyance = BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_UP);
        BigDecimal earnEducation = BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_UP);

        long totalWindowDays = Math.max(ChronoUnit.DAYS.between(window.from(), window.to()) + 1, 1);
        BigDecimal remainingPayableDays = payableDays;

        for (int i = 0; i < segments.size(); i++) {
            SalarySegment segment = segments.get(i);
            boolean lastSegment = i == segments.size() - 1;
            // The last segment absorbs whatever payableDays remains, so the
            // segments' payable days always sum to exactly payableDays despite
            // each share being individually rounded.
            BigDecimal segmentPayableDays = lastSegment
                    ? remainingPayableDays
                    : payableDays.multiply(BigDecimal.valueOf(segment.calendarDays()))
                            .divide(BigDecimal.valueOf(totalWindowDays), 1, RoundingMode.HALF_UP);
            if (!lastSegment) {
                remainingPayableDays = remainingPayableDays.subtract(segmentPayableDays);
            }

            SalaryCalculationService.DerivedStructure structure =
                    salaryCalculationService.deriveStructure(segment.grossSalary(), rule);
            earnBasicDA = earnBasicDA.add(
                    salaryCalculationService.prorate(structure.basicDA(), totalDays, segmentPayableDays));
            earnHra = earnHra.add(
                    salaryCalculationService.prorate(structure.hra(), totalDays, segmentPayableDays));
            earnConveyance = earnConveyance.add(
                    salaryCalculationService.prorate(structure.conveyanceAllowance(), totalDays, segmentPayableDays));
            earnEducation = earnEducation.add(
                    salaryCalculationService.prorate(structure.educationAllowance(), totalDays, segmentPayableDays));
        }

        payroll.setEarnBasicDA(earnBasicDA);
        payroll.setEarnHra(earnHra);
        payroll.setEarnConveyance(earnConveyance);
        payroll.setEarnEducation(earnEducation);
    }

    /**
     * DAY_WISE overtime against how many days this employee was actually on
     * the books for, not the sum of each day's own shift overtime - a
     * day-wise worker has no fixed daily shift to measure against.
     *
     * <p>Two parts, kept separate on purpose:
     * <ul>
     *   <li>Worked-hours OT: {@code totalHours - (min(presentDays, dayWiseDaysInMonth)
     *       * standardHoursPerDay)}. Present days alone are capped at {@code
     *       dayWiseDaysInMonth} (26 by default) so a month worked without a day
     *       off doesn't inflate the baseline past one standard month's hours.</li>
     *   <li>Paid-leave OT: {@code paidLeaveDays * standardHoursPerDay}, added on
     *       top unconditionally.</li>
     * </ul>
     * Approved paid leave must always add its own hours, not just fill
     * whatever headroom is left under the 26-day cap - capping {@code
     * presentDays + paidLeaveDays} together (the first version of this
     * method) let leave get silently absorbed by the cap for any employee
     * already present close to 26 days, which is the common case, so it
     * almost never actually counted. Uncapped and additive is the only form
     * that reliably behaves like "if you have approved leave, it goes into
     * the OT hours" for every attendance mix, not just the sparse ones.
     *
     * <p>A paid holiday takes one of the cap's days, so the baseline caps
     * present days at {@code cap - paidHolidayDays}. Without that, a worker
     * present 26 days in a month with a holiday got the same 26-day base as
     * one present 25 days plus the holiday, and the regular hours of one
     * attended day were paid nowhere. Below the cap this changes nothing:
     * {@code presentDays} is the smaller figure either way.
     */
    private BigDecimal monthlyOvertimeHours(BigDecimal totalHours, BigDecimal presentDays,
                                            BigDecimal paidLeaveDays, BigDecimal paidHolidayDays,
                                            SalaryRule rule, PayBehaviour behaviour) {
        BigDecimal cap = BigDecimal.valueOf(behaviour.payableDaysCap() != null
                ? behaviour.payableDaysCap() : rule.getDayWiseDaysInMonth());
        BigDecimal attendedDaysInBase = cap.subtract(paidHolidayDays).max(BigDecimal.ZERO);
        BigDecimal baseHours = presentDays.min(attendedDaysInBase).multiply(rule.getStandardHoursPerDay());
        BigDecimal workedOvertime = totalHours.subtract(baseHours).max(BigDecimal.ZERO);
        // Whether leave earns its own hours is now a property of the employment
        // type rather than something every per-attended-day type must do.
        BigDecimal leaveOvertime = behaviour.paidLeaveEarnsOvertime()
                ? paidLeaveDays.multiply(rule.getStandardHoursPerDay())
                : BigDecimal.ZERO;
        return workedOvertime.add(leaveOvertime).setScale(SCALE, RoundingMode.HALF_UP);
    }

    /**
     * How many days of this calendar period the employee was actually on the
     * books - the intersection of the period with [{@code joiningDate},
     * {@code relievingDate}]. A joiner/leaver never has attendance/roster
     * data for the days outside that window (see {@code DefaultRosterResolver}),
     * so this is what keeps proration from treating those invisible days as
     * fully worked. An employee with no {@code joiningDate} on record (legacy
     * data predating the field) is treated as employed for the whole period,
     * matching the previous behaviour for that case.
     */
    /**
     * The month as a fixed-monthly population lives it: employed throughout,
     * nothing absent, no loss of pay. Built rather than read, and never stored -
     * these employees have no attendance rows, which is the point of the policy.
     * Earned leave still accrues from it, so a director's leave balance grows
     * like everybody else's - counting every day they were on the books as
     * worked, since nobody recorded which days they did. That is never less
     * than the law requires, and a rule's {@code yearlyAccrualCap} is how a
     * company holds it to a figure of its own.
     */
    private MonthlyAttendanceSummary employedMonth(Employee employee, YearMonth period, EmployedWindow window) {
        BigDecimal days = window.days();
        BigDecimal zeroDays = BigDecimal.ZERO.setScale(1, RoundingMode.HALF_UP);
        BigDecimal zeroHours = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        return MonthlyAttendanceSummary.builder()
                .userId(employee.getUserId())
                .month(period.toString())
                .workingDays(days.longValue())
                .presentDays(days)
                .absentDays(zeroDays)
                .halfDays(0)
                .leaveDays(zeroDays)
                .holidayDays(0)
                .weekOffDays(0)
                .lateCount(0)
                .earlyExitCount(0)
                .invalidPunches(0)
                .totalHours(zeroHours)
                .overtimeHours(zeroHours)
                .lopDays(zeroDays)
                .build();
    }

    private EmployedWindow employedWindow(Employee employee, YearMonth period) {
        LocalDate periodStart = period.atDay(1);
        LocalDate periodEnd = period.atEndOfMonth();

        LocalDate employedFrom = employee.getJoiningDate() == null || employee.getJoiningDate().isBefore(periodStart)
                ? periodStart
                : employee.getJoiningDate();
        LocalDate employedTo = employee.getRelievingDate() == null || employee.getRelievingDate().isAfter(periodEnd)
                ? periodEnd
                : employee.getRelievingDate();

        long days = Math.max(ChronoUnit.DAYS.between(employedFrom, employedTo) + 1, 0);
        return new EmployedWindow(employedFrom, employedTo, BigDecimal.valueOf(days).setScale(1, RoundingMode.HALF_UP));
    }

    private record EmployedWindow(LocalDate from, LocalDate to, BigDecimal days) {
    }

    /** One stretch of this employed window paid at one gross salary. */
    private record SalarySegment(LocalDate from, LocalDate to, BigDecimal grossSalary) {
        long calendarDays() {
            return ChronoUnit.DAYS.between(from, to) + 1;
        }
    }

    /**
     * Splits the employed window at every {@link SalaryRevision#getEffectiveDate()}
     * that falls inside it, so a raise given mid-period is earned only from its
     * effective date on - not for the whole period, and not retroactively for
     * days before it either. Also corrects the opposite direction: if the most
     * recent revision on record is not yet effective within this window (a
     * future-dated raise entered today for next month), {@link Employee#getGrossSalary()}
     * has already moved on to that new value, so this resolves the value that
     * was actually in force for each day from {@link SalaryRevision#getPreviousGrossSalary()}/
     * {@link SalaryRevision#getNewGrossSalary()} instead of trusting the live field.
     *
     * <p>Only the gross-derived structure (basicDA/hra/conveyance/education) can
     * be reconstructed this way - medical/other allowances are fixed amounts
     * untouched by a revision, and an <em>overridden</em> employee's structure
     * isn't gross-derived at all and has no historical snapshot to reconstruct,
     * so {@link #build} only asks for segments when neither applies.
     */
    private List<SalarySegment> resolveGrossSalarySegments(Employee employee, EmployedWindow window) {
        List<SalaryRevision> revisions =
                salaryRevisionRepository.findByEmployeeIdOrderByEffectiveDateAsc(employee.getUserId());

        List<SalaryRevision> splitsInWindow = revisions.stream()
                .filter(r -> r.getEffectiveDate().isAfter(window.from()) && !r.getEffectiveDate().isAfter(window.to()))
                .toList();

        BigDecimal openingGross = revisions.stream()
                .filter(r -> !r.getEffectiveDate().isAfter(window.from()))
                .max(Comparator.comparing(SalaryRevision::getEffectiveDate))
                .map(SalaryRevision::getNewGrossSalary)
                .orElseGet(() -> revisions.isEmpty()
                        ? employee.getGrossSalary()
                        : revisions.get(0).getPreviousGrossSalary());

        List<SalarySegment> segments = new ArrayList<>();
        LocalDate segmentStart = window.from();
        BigDecimal currentGross = openingGross;
        for (SalaryRevision revision : splitsInWindow) {
            segments.add(new SalarySegment(segmentStart, revision.getEffectiveDate().minusDays(1), currentGross));
            segmentStart = revision.getEffectiveDate();
            currentGross = revision.getNewGrossSalary();
        }
        segments.add(new SalarySegment(segmentStart, window.to(), currentGross));
        return segments;
    }

    /**
     * The summary records total leave days; the paid share is what offsets LOP.
     * Unpaid leave is already excluded from the LOP figure the summary carries,
     * so deriving it back keeps the two consistent.
     */
    /** The amount, or zero when this employee's work policy leaves the deduction out. */
    private static BigDecimal unlessExcluded(Set<StatutoryDeduction> excluded, StatutoryDeduction deduction,
                                             BigDecimal amount) {
        return excluded.contains(deduction) ? BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_UP) : amount;
    }

    /**
     * A per-attended-day worker's mandatory holiday is paid the way their paid
     * leave is: as one standard day's hours in overtime, leaving the salary
     * structure at the days actually attended - when their employment type pays
     * leave that way and they are overtime-eligible. Anyone else gets the holiday
     * as a payable day, because overtime would pay them nothing for it. The same
     * for generated and uploaded months.
     */
    private static boolean holidaysPaidAsOvertime(Employee employee, PayBehaviour behaviour) {
        return behaviour.usesMonthlyOvertime() && behaviour.paidLeaveEarnsOvertime()
                && employee.isOvertimeEligible();
    }

    /**
     * The paid holidays of an uploaded month: the company's mandatory holidays
     * inside the days the employee was on the books, leaving out any that fall on
     * their weekly off - the same days generated attendance would have flagged
     * "holiday, not week off". The uploaded row must therefore not count a holiday
     * among its present days, or it is paid twice.
     */
    private long calendarHolidayDays(Employee employee, EmployedWindow window) {
        Long companyId = employee.getCompany() == null ? null : employee.getCompany().getId();
        return holidayService.mandatoryHolidayDates(companyId, window.from(), window.to()).stream()
                .filter(date -> !employee.hasConfiguredWeekOffOn(date))
                .count();
    }

    private BigDecimal paidLeaveDays(MonthlyAttendanceSummary attendance) {
        // A holiday a sandwich rule took is LOP but not a working day, so it is
        // left out here - it must not also read as a day of unpaid leave.
        BigDecimal implied = BigDecimal.valueOf(attendance.getWorkingDays())
                .subtract(attendance.getPresentDays())
                .subtract(attendance.getLopDays().subtract(attendance.getSandwichHolidayDays()))
                .max(BigDecimal.ZERO);
        return implied.min(attendance.getLeaveDays()).setScale(1, RoundingMode.HALF_UP);
    }

    /**
     * Freezes how this period was paid, not just who it was paid to. See
     * {@link Payroll#getPayBasis()} - an employment type is an editable row now,
     * so the reports must read what was true when the payroll ran rather than
     * what is true today.
     */
    private void snapshotBehaviour(Payroll payroll, PayBehaviour behaviour) {
        payroll.setEmploymentTypeCode(behaviour.typeCode());
        payroll.setPayBasis(behaviour.payBasis());
        payroll.setPayableDaysCap(behaviour.payableDaysCap());
    }

    private void snapshotEmployee(Payroll payroll, Employee employee) {
        payroll.setEmployeeName(employee.getEmployeeName());
        payroll.setEmployeeCode(employee.getEmployeeCode());
        payroll.setCompanyName(employee.getCompany() == null ? null : employee.getCompany().getCompanyName());
        payroll.setDepartmentName(employee.getDepartment() == null ? null
                : employee.getDepartment().getDepartmentName());
        payroll.setDesignationName(employee.getDesignation() == null ? null
                : employee.getDesignation().getDesignationName());
        payroll.setEmploymentStatus(employee.getStatus());
        payroll.setGrossSalary(employee.getGrossSalary());
        payroll.setGrossSalaryWage(employee.getGrossSalaryWage());
        payroll.setPfBasic(employee.getPfBasic());
    }

    private void snapshotRule(Payroll payroll, SalaryRule rule) {
        payroll.setRuleBasicDaPercent(rule.getBasicDaPercent());
        payroll.setRulePfPercent(rule.getPfPercent());
        payroll.setRuleEsicPercent(rule.getEsicPercent());
        payroll.setRuleDayWiseDaysInMonth(rule.getDayWiseDaysInMonth());
        payroll.setRuleStandardHoursPerDay(rule.getStandardHoursPerDay());
        payroll.setRuleOvertimeRateMultiplier(rule.getOvertimeRateMultiplier());
        payroll.setRuleRecoveryMinimumNetPercent(rule.getRecoveryMinimumNetPercent());
    }
}
