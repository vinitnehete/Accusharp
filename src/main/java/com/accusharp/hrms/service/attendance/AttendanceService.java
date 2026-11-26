package com.accusharp.hrms.service.attendance;

import com.accusharp.hrms.dto.AttendanceBulkUploadResponse;
import com.accusharp.hrms.dto.AttendanceBulkUploadRow;
import com.accusharp.hrms.dto.AttendanceCorrectionRequest;
import com.accusharp.hrms.dto.AttendanceGenerationRequest;
import com.accusharp.hrms.dto.AttendanceGenerationResponse;
import com.accusharp.hrms.dto.AttendanceRecordResponse;
import com.accusharp.hrms.dto.DailyAttendanceResponse;
import com.accusharp.hrms.dto.MonthlyAttendanceResponse;
import com.accusharp.hrms.entity.AttendancePolicyApplication;
import com.accusharp.hrms.entity.AttendancePolicyOutcome;
import com.accusharp.hrms.entity.AttendancePolicyRule;
import com.accusharp.hrms.entity.AttendanceRule;
import com.accusharp.hrms.entity.AttendanceSummaryUpload;
import com.accusharp.hrms.entity.DailyAttendance;
import com.accusharp.hrms.entity.DeviceLog;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.LeaveRequest;
import com.accusharp.hrms.entity.MonthlyAttendanceSummary;
import com.accusharp.hrms.entity.Shift;
import com.accusharp.hrms.entity.ShiftSchedule;
import com.accusharp.hrms.enums.AttendanceRecordStatus;
import com.accusharp.hrms.enums.AttendanceStatus;
import com.accusharp.hrms.enums.AuditOutcome;
import com.accusharp.hrms.enums.PermissionCode;
import com.accusharp.hrms.exception.BusinessRuleException;
import com.accusharp.hrms.exception.ConflictException;
import com.accusharp.hrms.exception.NotFoundException;
import com.accusharp.hrms.repository.AttendancePolicyApplicationRepository;
import com.accusharp.hrms.repository.AttendancePolicyOutcomeRepository;
import com.accusharp.hrms.repository.DailyAttendanceRepository;
import com.accusharp.hrms.repository.DeviceLogRepository;
import com.accusharp.hrms.repository.MonthlyAttendanceSummaryRepository;
import com.accusharp.hrms.repository.ShiftScheduleRepository;
import com.accusharp.hrms.security.AuthorizationService;
import com.accusharp.hrms.service.AttendanceRuleService;
import com.accusharp.hrms.service.AuditService;
import com.accusharp.hrms.service.EmployeeService;
import com.accusharp.hrms.service.HolidayService;
import com.accusharp.hrms.service.calculation.AttendanceCalculationService;
import com.accusharp.hrms.service.calculation.AttendanceWindowResolver;
import com.accusharp.hrms.service.calculation.LopCalculationService;
import com.accusharp.hrms.service.shift.DefaultRosterResolver;
import com.accusharp.hrms.service.shift.ShiftService;
import com.accusharp.hrms.service.policy.AttendancePolicyResolver;
import com.accusharp.hrms.service.policy.WorkPolicyResolver;
import com.accusharp.hrms.service.policy.MonthPolicyEvaluator;
import com.accusharp.hrms.service.policy.SandwichLeaveEvaluator;
import com.accusharp.hrms.service.policy.ResolvedPolicy;
import com.accusharp.hrms.service.leave.LeaveCalculationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Attendance is an explicit, stored artifact - not a view that re-derives
 * itself on every read.
 *
 * <p>The lifecycle is generate, review, correct, pay:
 * <pre>
 *   generate(month)  -&gt; one DailyAttendance row per rostered day, GENERATED
 *   correct(day)     -&gt; row becomes MANUAL and survives the next generation
 *   payroll          -&gt; reads the stored rows and locks them
 * </pre>
 *
 * <p>Two rules make the corrections stick, and both are load-bearing: a
 * regeneration preserves {@code MANUAL} rows unless told otherwise, and a
 * <em>read</em> never writes. Before this existed, both a plain monthly GET and
 * payroll itself recomputed from raw punches, so any correction an admin made
 * was destroyed by the next request that happened to touch the month.
 *
 * <p>Monthly summaries remain a cache, but of the stored days rather than of
 * raw punches - so LOP and payroll inherit corrections automatically.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AttendanceService {

    private static final int DAY_SCALE = 1;
    private static final int HOUR_SCALE = 2;
    private static final BigDecimal HALF = new BigDecimal("0.5");

    private final DeviceLogRepository deviceLogRepository;
    private final DailyAttendanceRepository dailyAttendanceRepository;
    private final ShiftScheduleRepository shiftScheduleRepository;
    private final MonthlyAttendanceSummaryRepository monthlyAttendanceSummaryRepository;
    private final AttendanceCalculationService attendanceCalculationService;
    private final AttendanceWindowResolver windowResolver;
    private final DefaultRosterResolver defaultRosterResolver;
    private final ShiftService shiftService;
    private final LeaveCalculationService leaveCalculationService;
    private final LopCalculationService lopCalculationService;
    private final HolidayService holidayService;
    private final EmployeeService employeeService;
    private final AuthorizationService authorizationService;
    private final AuditService auditService;
    private final AttendanceRuleService attendanceRuleService;
    private final AttendancePolicyResolver attendancePolicyResolver;
    private final WorkPolicyResolver workPolicyResolver;
    private final MonthPolicyEvaluator monthPolicyEvaluator;
    private final SandwichLeaveEvaluator sandwichLeaveEvaluator;
    private final PlatformTransactionManager transactionManager;
    private final AttendanceSummaryUploadService summaryUploadService;
    private final AttendancePolicyApplicationRepository policyApplicationRepository;
    private final AttendancePolicyOutcomeRepository policyOutcomeRepository;

    // ---- generation --------------------------------------------------------

    /**
     * Builds the stored attendance for the period from raw punches and the
     * roster. Safe to rerun: locked days are left alone and manual corrections
     * are preserved unless {@code overwriteManual} is set.
     *
     * <p>Not one transaction: each employee is generated and committed on their
     * own, so a run over a whole company holds no long transaction and one
     * employee that fails costs nobody else their month. Those are returned in
     * {@code failures}; the answer is still 200.
     */
    public AttendanceGenerationResponse generate(AttendanceGenerationRequest request) {
        YearMonth month = request.getMonth();
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();

        // Who the run covers, and whether the caller may run it at all, is decided
        // once, up front: a refusal here refuses the request, it is not a
        // per-employee failure.
        List<String> uploaded = new ArrayList<>();
        List<GenerationTarget> targets = inTransaction(true, () -> {
            assertActorCan(request.getGeneratedBy(), PermissionCode.ATTENDANCE_GENERATE, "Generating attendance");
            List<Employee> tracked = tracked(resolveEmployees(request.getUserIds(), month), month);
            // A month given as an uploaded summary is not also generated from punches.
            uploaded.addAll(summaryUploadService.userIdsWithSummary(
                    tracked.stream().map(Employee::getUserId).toList(), month));
            return tracked.stream()
                    .filter(employee -> !uploaded.contains(employee.getUserId()))
                    .map(employee -> new GenerationTarget(employee.getId(), employee.getUserId(),
                            employee.getEmployeeName()))
                    .toList();
        });

        int generated = 0;
        int unrostered = 0;
        int manualPreserved = 0;
        int lockedSkipped = 0;
        List<String> withoutRoster = new ArrayList<>();
        List<AttendanceGenerationResponse.DayChange> changes = new ArrayList<>();
        List<AttendanceGenerationResponse.Failure> failures = new ArrayList<>();

        Map<Long, CompanyGenerationContext> contextsByCompany = new HashMap<>();

        // Each employee in a transaction of their own: generated, rolled up and
        // committed before the next one starts. One that fails takes back only its
        // own rows and is reported by name; the run carries on.
        for (GenerationTarget target : targets) {
            GenerationTally tally;
            try {
                tally = inTransaction(false, () -> {
                    Employee employee = employeeService.getEntityById(target.id());
                    Long companyId = employee.getCompany() == null ? null : employee.getCompany().getId();
                    CompanyGenerationContext context = contextsByCompany.get(companyId);
                    if (context == null) {
                        context = resolveCompanyContext(companyId, first, last);
                        contextsByCompany.put(companyId, context);
                    }
                    return generateFor(employee, month, request.getGeneratedBy(),
                            request.isOverwriteManual(), request.isDryRun(),
                            request.isIncludeUnrostered(), context);
                });
            } catch (RuntimeException failure) {
                log.warn("attendance.generate.failed month={} userId={} - nothing saved for this employee",
                        month, target.userId(), failure);
                failures.add(new AttendanceGenerationResponse.Failure(
                        target.userId(), target.employeeName(), reasonFor(failure)));
                continue;
            }

            generated += tally.generated();
            unrostered += tally.unrosteredGenerated();
            manualPreserved += tally.manualPreserved();
            lockedSkipped += tally.lockedSkipped();
            changes.addAll(tally.changes());
            if (tally.rosterDays() == 0) {
                withoutRoster.add(target.userId());
            }
        }

        int processed = targets.size() - failures.size();
        log.info("attendance.generate month={} employees={} failed={} generated={} unrostered={} "
                        + "manualPreserved={} lockedSkipped={} dryRun={}",
                month, processed, failures.size(), generated, unrostered, manualPreserved, lockedSkipped,
                request.isDryRun());
        if (unrostered > 0) {
            log.warn("attendance.generate.unrostered month={} days={} employeesWithNoRosterAtAll={} - these days "
                            + "were written blank and ABSENT because nobody rostered them, and each one is loss "
                            + "of pay. Fix the roster and regenerate rather than correcting them one by one.",
                    month, unrostered, withoutRoster.size());
        }

        return new AttendanceGenerationResponse(month, processed, generated, unrostered,
                manualPreserved, lockedSkipped, withoutRoster, request.isDryRun(), changes, failures, uploaded);
    }

    /** One employee of a generation run, by what survives outside the transaction that read them. */
    private record GenerationTarget(Long id, String userId, String employeeName) {
    }

    /**
     * Runs in a transaction of its own, whatever the caller has open, so what it
     * writes is committed - or taken back - when it returns.
     */
    private <T> T inTransaction(boolean readOnly, Supplier<T> work) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.setReadOnly(readOnly);
        return template.execute(status -> work.get());
    }

    /**
     * What the person who pressed Generate is told. A rule of the application
     * speaks for itself; anything else is a defect whose detail belongs in the
     * log, not on the screen.
     */
    private static String reasonFor(RuntimeException failure) {
        if (failure instanceof BusinessRuleException || failure instanceof NotFoundException
                || failure instanceof ConflictException) {
            return failure.getMessage();
        }
        return "Unexpected error. Nothing was saved for this employee - ask support to check the server log.";
    }

    private CompanyGenerationContext resolveCompanyContext(Long companyId, LocalDate first, LocalDate last) {
        AttendanceRule rule = attendanceRuleService.getActiveRuleForCompany(companyId);
        Set<LocalDate> holidays = holidayService.mandatoryHolidayDates(companyId, first, last);
        // Loaded once per company alongside the rule and the holiday calendar,
        // not once per employee per day per rule type - the same batching this
        // method already exists to do. Empty for every company that has
        // configured nothing, which is what makes resolution free for them.
        List<AttendancePolicyRule> policyRules = attendancePolicyResolver.loadCompanyRules(companyId, last);
        return new CompanyGenerationContext(rule, holidays, policyRules);
    }

    private GenerationTally generateFor(Employee employee, YearMonth month, String generatedBy,
                                        boolean overwriteManual, boolean dryRun,
                                        boolean includeUnrostered,
                                        CompanyGenerationContext context) {
        AttendanceRule rule = context.rule();
        Set<LocalDate> holidays = context.holidays();
        String userId = employee.getUserId();
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();

        Map<LocalDate, LeaveCalculationService.LeaveDay> leaveDays =
                leaveCalculationService.approvedLeaveDaysBetween(userId, first.minusDays(1), last);

        // Resolved from the day before the period, not the first of it. The last
        // night shift of the previous month reaches into this one, and if that
        // day was generated before this month's roster existed it claimed
        // punches this month's first day now legitimately owns. Recomputing it
        // here is what stops the same punch being counted by two stored days -
        // the failure only appears when a month is generated before the next
        // period is rostered, so nothing about generating in order reveals it.
        LocalDate previousDay = first.minusDays(1);
        ResolvedRange resolved = resolve(employee, previousDay, last, rule);

        Map<LocalDate, DailyAttendance> existing = indexByDate(dailyAttendanceRepository
                .findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(userId, previousDay, last));

        List<DailyAttendance> toSave = new ArrayList<>();
        List<AttendancePolicyApplication> policyTrace = new ArrayList<>();
        List<LocalDate> rewrittenDates = new ArrayList<>();
        int rosterDays = 0;
        int generated = 0;
        int unrosteredGenerated = 0;
        int manualPreserved = 0;
        int lockedSkipped = 0;
        boolean previousMonthTouched = false;

        for (AttendanceWindowResolver.DayWindow window : resolved.days()) {
            ShiftSchedule schedule = window.schedule();
            LocalDate date = schedule.getShiftDate();
            DailyAttendance current = existing.get(date);
            boolean isNeighbour = date.isBefore(first);

            // The trailing day of the previous month is refreshed, never created:
            // generating June must not quietly bring 31 May into existence, and a
            // day nobody has generated yet has nothing that needs correcting.
            if (isNeighbour && current == null) {
                continue;
            }
            if (!isNeighbour) {
                rosterDays++;
            }

            if (current != null && current.isLocked()) {
                if (!isNeighbour) {
                    lockedSkipped++;
                }
                continue;
            }
            if (current != null && current.getRecordStatus().survivesRegeneration() && !overwriteManual) {
                if (!isNeighbour) {
                    manualPreserved++;
                }
                continue;
            }

            AttendanceCalculationService.PolicyAwareDay computed = computeDay(employee, window,
                    resolved.punchesOn(date), holidays, leaveDays, rule, context.policyRules());
            DailyAttendance record = current != null ? current : new DailyAttendance();
            applyComputed(record, userId, schedule, computed.day(), holidays.contains(date));
            record.setConfiguredWeekOff(employee.hasConfiguredWeekOffOn(date));

            // The trace is rebuilt with the day it explains. Only days this run
            // actually writes get here - a locked or MANUAL day was skipped
            // above, so it keeps whatever trace it already had.
            rewrittenDates.add(date);
            policyTrace.addAll(computed.trace());

            record.setRecordStatus(AttendanceRecordStatus.GENERATED);
            record.setRemarks(null);
            record.setUpdatedBy(null);
            record.setUpdatedAt(null);
            record.setGeneratedAt(Instant.now());
            record.setGeneratedBy(generatedBy);

            toSave.add(record);
            if (isNeighbour) {
                previousMonthTouched = true;
            } else {
                generated++;
            }
        }

        // Days nobody rostered. The roster loop above can only ever produce a
        // day the roster already knows about, so before this an employee HR
        // forgot to schedule generated nothing at all - see
        // AttendanceGenerationRequest#includeUnrostered for why a blank ABSENT
        // day beats no day.
        if (includeUnrostered) {
            Set<LocalDate> rostered = resolved.days().stream()
                    .map(AttendanceWindowResolver.DayWindow::date)
                    .collect(Collectors.toSet());
            List<LocalDate> gaps = unrosteredDates(employee, first, last, rostered);
            Map<LocalDate, List<DeviceLog>> loose = loosePunchesByDate(userId, gaps, resolved);

            for (LocalDate date : gaps) {
                DailyAttendance current = existing.get(date);
                if (current != null && current.isLocked()) {
                    lockedSkipped++;
                    continue;
                }
                if (current != null && current.getRecordStatus().survivesRegeneration() && !overwriteManual) {
                    manualPreserved++;
                    continue;
                }

                DailyAttendance record = current != null ? current : new DailyAttendance();
                applyUnrostered(record, userId, date, loose.getOrDefault(date, List.of()),
                        holidays.contains(date), leaveDays.containsKey(date),
                        employee.hasConfiguredWeekOffOn(date));

                // No trace to write - the day-scoped policy engine reads the
                // shift (grace, working hours, overtime window) that this day by
                // definition has none of - but any trace a previous run left
                // behind, from when the day still had a roster row, must go.
                rewrittenDates.add(date);

                record.setRecordStatus(AttendanceRecordStatus.GENERATED);
                record.setRemarks(null);
                record.setUpdatedBy(null);
                record.setUpdatedAt(null);
                record.setGeneratedAt(Instant.now());
                record.setGeneratedBy(generatedBy);

                toSave.add(record);
                generated++;
                unrosteredGenerated++;
            }
        }

        if (!dryRun) {
            dailyAttendanceRepository.saveAll(toSave);
            // Delete-then-insert rather than merge: the trace is derived, so a
            // rerun must replace it wholesale rather than accumulate a second
            // row per rule per run. Scoped to the dates this run rewrote.
            if (!rewrittenDates.isEmpty()) {
                policyApplicationRepository.deleteByUserIdAndAttendanceDateIn(userId, rewrittenDates);
            }
            if (!policyTrace.isEmpty()) {
                policyApplicationRepository.saveAll(policyTrace);
            }
            rebuildSummary(employee, month);
            if (previousMonthTouched) {
                rebuildSummary(employee, month.minusMonths(1));
            }
        }

        return new GenerationTally(rosterDays, generated, unrosteredGenerated, manualPreserved,
                lockedSkipped, describeChanges(toSave, existing, dryRun));
    }

    /**
     * The days of the period this employee was employed for but nobody
     * rostered.
     *
     * <p>Bounded by joining and relieving on purpose: nobody is absent before
     * they were hired or after they left, and payroll already caps payable days
     * by the same window - filling outside it would manufacture loss of pay for
     * days the employee was not on the books, which is the one error this whole
     * feature must not make.
     */
    private List<LocalDate> unrosteredDates(Employee employee, LocalDate first, LocalDate last,
                                            Set<LocalDate> rostered) {
        LocalDate joined = employee.getJoiningDate();
        LocalDate relieved = employee.getRelievingDate();

        List<LocalDate> gaps = new ArrayList<>();
        for (LocalDate date = first; !date.isAfter(last); date = date.plusDays(1)) {
            if (rostered.contains(date)) {
                continue;
            }
            if (joined != null && date.isBefore(joined)) {
                continue;
            }
            if (relieved != null && date.isAfter(relieved)) {
                continue;
            }
            gaps.add(date);
        }
        return gaps;
    }

    /**
     * Punches on unrostered days, keyed by their own calendar date.
     *
     * <p>Recorded rather than dropped. Someone who badged in on a day HR forgot
     * to schedule still gets {@code ABSENT} - with no shift there is nothing to
     * measure the day against, so no threshold can call it present - but the
     * times are the evidence that says the roster is what is wrong, and a day
     * that decides pay is the last place to throw evidence away.
     *
     * <p>A punch a rostered day already claimed is excluded: a night shift's
     * exit falls on the next calendar date, and if that date happens to be
     * unrostered the punch belongs to the shift that earned it, not to the gap
     * it landed in. Ownership is compared by punch time, which
     * {@link AttendanceWindowResolver#dedupe} has already made unique.
     *
     * <p>Calendar date, not a window, is the rule here for the same reason the
     * status is blank: without a shift there is no window to speak of.
     */
    private Map<LocalDate, List<DeviceLog>> loosePunchesByDate(String userId, List<LocalDate> gaps,
                                                              ResolvedRange resolved) {
        if (gaps.isEmpty()) {
            return Map.of();
        }
        // One query, over the gap dates only - and none at all for the common
        // case of an unrostered employee who never punched, where it comes back
        // empty. The resolved range's own fetch cannot be reused: it spans the
        // rostered windows, so a gap before the first or after the last of them
        // was never read.
        Set<LocalDateTime> alreadyOwned = resolved.resolution().punchesByDate().values().stream()
                .flatMap(List::stream)
                .map(DeviceLog::getLogDate)
                .collect(Collectors.toSet());

        List<DeviceLog> punches = windowResolver.dedupe(deviceLogRepository
                .findAllByUserIdAndLogDateGreaterThanEqualAndLogDateLessThanOrderByLogDateAsc(
                        userId, gaps.getFirst().atStartOfDay(), gaps.getLast().plusDays(1).atStartOfDay()));

        Set<LocalDate> gapDates = new HashSet<>(gaps);
        Map<LocalDate, List<DeviceLog>> byDate = new HashMap<>();
        for (DeviceLog punch : punches) {
            LocalDate date = punch.getLogDate().toLocalDate();
            if (!gapDates.contains(date) || alreadyOwned.contains(punch.getLogDate())) {
                continue;
            }
            byDate.computeIfAbsent(date, d -> new ArrayList<>()).add(punch);
        }
        return byDate;
    }

    /**
     * A day with no shift behind it: blank, and worth nothing until someone
     * either rosters it or corrects it.
     *
     * <p>Hours stay at zero even when punches exist, because every figure the
     * engine derives - worked minutes net of the break, lateness against grace,
     * overtime past the shift length - is measured against a shift. Inventing
     * those from a missing roster would be a guess, and it would be a guess
     * that changes pay.
     *
     * <p>{@code weekOff} is false unless the employee has a weekly off
     * configured for this date (see {@code Employee#hasConfiguredWeekOffOn}).
     * Otherwise nothing said this day was off, which makes it a working day and
     * therefore loss of pay - the whole point, since the gap is then visible in
     * the figure HR reviews rather than silently absent from it. A configured
     * weekly off stays {@code WEEKLY_OFF} even with punches on it: with no shift
     * assigned the day is not worked, by the rule HR set, but the punches are
     * kept and {@link DailyAttendance#isUnrosteredPunchOnWeekOff} puts the day
     * in front of HR. A mandatory holiday still reads as a holiday, and approved
     * leave still reads as leave, so neither can be turned into LOP by a
     * missing roster row.
     */
    private void applyUnrostered(DailyAttendance record, String userId, LocalDate date,
                                 List<DeviceLog> punches, boolean holiday, boolean onLeave,
                                 boolean configuredWeekOff) {
        record.setUserId(userId);
        record.setAttendanceDate(date);
        record.setShiftCode(null);
        record.setFirstIn(punches.isEmpty() ? null : punches.getFirst().getLogDate());
        record.setLastOut(punches.size() < 2 ? null : punches.getLast().getLogDate());
        record.setWorkingHours(zeroHours());
        record.setBreakHours(zeroHours());
        record.setOvertimeHours(zeroHours());
        record.setLateMinutes(0);
        record.setEarlyExitMinutes(0);
        // Not an invalid punch: the device worked, the roster is what is
        // missing. Flagging it here would send HR to fix a reader that is fine.
        record.setInvalidPunch(false);
        record.setWeekOff(configuredWeekOff);
        record.setConfiguredWeekOff(configuredWeekOff);
        record.setHoliday(holiday);
        record.setStatus(unrosteredStatus(holiday, onLeave, configuredWeekOff));
    }

    /**
     * Mirrors {@code AttendanceCalculationService.resolveNonWorkingStatus},
     * precedence included, minus the one case a day with no shift cannot be in:
     * a lone punch is not {@code INVALID_PUNCH} here because no window was
     * violated. The weekly off comes from the employee's own configuration,
     * since there is no roster row to declare one.
     */
    private AttendanceStatus unrosteredStatus(boolean holiday, boolean onLeave, boolean weekOff) {
        if (onLeave) {
            return AttendanceStatus.ON_LEAVE;
        }
        if (holiday) {
            return AttendanceStatus.HOLIDAY;
        }
        if (weekOff) {
            return AttendanceStatus.WEEKLY_OFF;
        }
        return AttendanceStatus.ABSENT;
    }

    /**
     * What a run changed, per day, for the dry-run report. Built only when a
     * dry run asked for it - a real run reports counts, and the stored rows
     * themselves are the record.
     */
    private List<AttendanceGenerationResponse.DayChange> describeChanges(
            List<DailyAttendance> toSave, Map<LocalDate, DailyAttendance> existingBefore, boolean dryRun) {
        if (!dryRun) {
            return List.of();
        }
        List<AttendanceGenerationResponse.DayChange> changes = new ArrayList<>();
        for (DailyAttendance record : toSave) {
            DailyAttendance before = existingBefore.get(record.getAttendanceDate());
            AttendanceStatus previousStatus = before == null ? null : before.getStatus();
            if (previousStatus == record.getStatus()
                    && before != null
                    && Objects.equals(before.getFirstIn(), record.getFirstIn())
                    && Objects.equals(before.getLastOut(), record.getLastOut())) {
                continue;
            }
            changes.add(new AttendanceGenerationResponse.DayChange(
                    record.getUserId(), record.getAttendanceDate(), record.getShiftCode(),
                    previousStatus, record.getStatus(),
                    before == null ? null : before.getFirstIn(), record.getFirstIn(),
                    before == null ? null : before.getLastOut(), record.getLastOut()));
        }
        return changes;
    }

    // ---- correction --------------------------------------------------------

    /**
     * Corrects one generated day. Supplied punch times are run back through
     * {@link AttendanceCalculationService} - the identical path a device punch
     * takes - so a hand-fixed day can never obey different rules from a
     * machine-read one.
     */
    @Transactional
    public AttendanceRecordResponse correctDay(String userId, LocalDate date,
                                               AttendanceCorrectionRequest request) {
        assertActorCan(request.getUpdatedBy(), PermissionCode.ATTENDANCE_CORRECT, "Correcting attendance");
        // Tenant check on the record being WRITTEN to, not just the caller's own identity above -
        // found during a full security audit: this method previously never resolved the target
        // userId at all, so an HR/ADMIN at any company could correct another company's attendance
        // by userId, having only proven they hold HR/ADMIN *somewhere*.
        Employee employee = employeeService.getEntityByUserId(userId);
        userId = employee.getUserId();
        employeeService.assertManages(userId);
        Long companyId = employee.getCompany() == null ? null : employee.getCompany().getId();

        DailyAttendance record = dailyAttendanceRepository.findByUserIdAndAttendanceDate(userId, date)
                .orElseThrow(() -> NotFoundException.of("Attendance",
                        employee.getUserId() + " on " + date + " - generate the month first"));

        if (record.isLocked()) {
            throw new BusinessRuleException("Attendance for " + userId + " on " + date
                    + " is locked because payroll has been generated - unlock the month first");
        }

        boolean hasPunches = request.getFirstIn() != null && request.getLastOut() != null;
        if (!hasPunches && request.getStatus() == null) {
            throw new BusinessRuleException(
                    "Provide both firstIn and lastOut, or a status to force");
        }
        if (hasPunches && !request.getLastOut().isAfter(request.getFirstIn())) {
            throw new BusinessRuleException("lastOut must be after firstIn");
        }

        // Resolved the way generation resolves it, not read straight off the
        // roster table. Permanent staff have no stored roster rows any more -
        // their GENERAL days are derived - and reading the table alone refused
        // every correction on those days, and saved a forced PRESENT with zero
        // hours because the hours come from the same missing shift.
        ShiftSchedule schedule = scheduleForCorrection(employee, date, request);
        if (schedule == null && request.getStatus() == null) {
            throw new BusinessRuleException("No shift is rostered for " + userId + " on " + date
                    + " - choose the shift in the correction, or supply an explicit status");
        }

        if (hasPunches && schedule != null) {
            Set<LocalDate> holidays = holidayService.mandatoryHolidayDates(companyId, date, date);
            Map<LocalDate, LeaveCalculationService.LeaveDay> leaveDays =
                    leaveCalculationService.approvedLeaveDaysBetween(userId, date, date);
            AttendanceRule rule = attendanceRuleService.getActiveRuleForCompany(companyId);

            List<DeviceLog> corrected = List.of(
                    DeviceLog.builder().userId(userId).logDate(request.getFirstIn()).build(),
                    DeviceLog.builder().userId(userId).logDate(request.getLastOut()).build());

            // The same day-scoped policy a device-read day gets. Attendance.md's
            // promise is that a hand-fixed day "derives its hours, lateness and
            // overtime by identical rules - there is no second code path that
            // can drift", and exempting corrections from policy would create
            // exactly that second path: the same punches would score differently
            // depending on whether a device or a human supplied them. An
            // explicit `status` in the request still overrides whatever policy
            // concluded, immediately below - HR remains the final word.
            ResolvedPolicy policy = attendancePolicyResolver.resolve(
                    attendancePolicyResolver.loadCompanyRules(companyId, date), employee, date);

            AttendanceCalculationService.PolicyAwareDay computed =
                    attendanceCalculationService.calculateDay(
                            userId, date, schedule.getShift(), corrected, schedule.isWeekOff(),
                            holidays.contains(date), leaveDays.containsKey(date), rule, policy);

            applyComputed(record, userId, schedule, computed.day(), holidays.contains(date));

            // The correction's own trace replaces the generated one for this day.
            policyApplicationRepository.deleteByUserIdAndAttendanceDateIn(userId, List.of(date));
            if (!computed.trace().isEmpty()) {
                policyApplicationRepository.saveAll(computed.trace());
            }

            // An explicit status still wins - the admin may know the day was
            // half a day even though the corrected times say otherwise.
            if (request.getStatus() != null) {
                record.setStatus(request.getStatus());
            }
        } else {
            applyForcedStatus(record, schedule, request.getStatus());
            // Supplied punches on an unrostered day are kept as the record of
            // what the device saw, even though no hours could be derived from
            // them - the same reason generation stores them rather than
            // dropping them.
            if (hasPunches) {
                record.setFirstIn(request.getFirstIn());
                record.setLastOut(request.getLastOut());
            }
        }

        record.setRecordStatus(AttendanceRecordStatus.MANUAL);
        record.setInvalidPunch(false);
        record.setRemarks(request.getRemarks());
        record.setUpdatedBy(request.getUpdatedBy());
        record.setUpdatedAt(Instant.now());

        // Snapshotted here as well as at generation: a corrected day is the one
        // most likely to be argued about, and "was this their weekly off" has to
        // answer the same way for it as for every other day.
        record.setConfiguredWeekOff(employee.hasConfiguredWeekOffOn(date));

        DailyAttendance saved = dailyAttendanceRepository.save(record);
        rebuildSummary(employee, YearMonth.from(date));

        log.info("attendance.correct userId={} date={} status={} by={}",
                userId, date, saved.getStatus(), request.getUpdatedBy());
        auditService.record("ATTENDANCE_CORRECT", "DailyAttendance", userId + " " + date,
                AuditOutcome.SUCCESS, "status=" + saved.getStatus() + " remarks=" + request.getRemarks());
        return AttendanceRecordResponse.of(saved);
    }

    /**
     * The shift a correction measures its times against.
     *
     * <p>Whatever generation would have used - a stored roster row, or the day
     * derived from the employee's fixed shift and weekly off. A shift named in
     * the request only ever fills a gap: it is assigned for real, as a roster
     * row, when the day has no shift at all or only a derived one (which was
     * only ever a default). A shift somebody actually rostered is refused rather
     * than silently replaced - changing a real assignment belongs on the roster
     * screen, with its own audit trail and rest-gap warnings, not as a side
     * effect of fixing a punch time.
     *
     * <p>Stored rather than applied to this one correction because the roster
     * is what everything else reads: the planner, the dashboard, and the next
     * regeneration, which would otherwise write the day straight back to blank.
     */
    private ShiftSchedule scheduleForCorrection(Employee employee, LocalDate date,
                                                AttendanceCorrectionRequest request) {
        String userId = employee.getUserId();
        List<ShiftSchedule> stored = shiftScheduleRepository.findByUserIdAndShiftDate(userId, date)
                .map(List::of).orElse(List.of());
        ShiftSchedule current = defaultRosterResolver.merge(employee, stored, date, date).stream()
                .findFirst().orElse(null);

        String requested = request.getShiftCode();
        if (requested == null || requested.isBlank()) {
            return current;
        }
        if (current != null && current.getShift().getShiftCode().equals(requested)) {
            return current;
        }
        if (current != null && !current.isDefaulted()) {
            throw new BusinessRuleException(userId + " is rostered on the " + current.getShift().getShiftCode()
                    + " shift on " + date + " - change it on the roster, then correct the day");
        }

        Long companyId = employee.getCompany() == null ? null : employee.getCompany().getId();
        Shift shift = shiftService.getByCode(requested, companyId);
        ShiftSchedule assigned = shiftScheduleRepository.save(ShiftSchedule.builder()
                .userId(userId).shiftDate(date).shift(shift).weekOff(false)
                .assignedBy(request.getUpdatedBy()).build());
        auditService.record("SHIFT_SCHEDULE_ASSIGN", "ShiftSchedule", userId + " " + date,
                AuditOutcome.SUCCESS, "shift=" + shift.getShiftCode() + " via attendance correction");
        return assigned;
    }

    /**
     * One day for an employee who does not punch at all: what the roster says
     * the day was, with no punch-derived figures on it.
     *
     * <p>Deliberately written as {@link AttendanceRecordStatus#GENERATED} by
     * the caller rather than {@code MANUAL} - nobody corrected anything, the
     * run derived it. That layering is what lets a bulk upload's {@code
     * MANUAL} rows (a day the director was actually absent) survive the next
     * regeneration while the ordinary days stay recomputable.
     */
    private void applyRosterOnlyDay(DailyAttendance record, String userId, ShiftSchedule schedule,
                                    boolean holiday, boolean onLeave) {
        record.setUserId(userId);
        record.setAttendanceDate(schedule.getShiftDate());
        record.setShiftCode(schedule.getShift().getShiftCode());
        record.setWeekOff(schedule.isWeekOff());
        record.setHoliday(holiday);
        record.setInvalidPunch(false);

        // Same precedence the punch path uses in resolveNonWorkingStatus: leave
        // explains an absence, a holiday outranks a week off, and only what is
        // left over is a day actually worked.
        AttendanceStatus status;
        if (onLeave) {
            status = AttendanceStatus.ON_LEAVE;
        } else if (holiday) {
            status = AttendanceStatus.HOLIDAY;
        } else if (schedule.isWeekOff()) {
            status = AttendanceStatus.WEEKLY_OFF;
        } else {
            status = AttendanceStatus.PRESENT;
        }
        applyForcedStatus(record, schedule, status);
    }

    /**
     * A day with no punches at all to correct. Hours follow the shift, because
     * declaring someone present means declaring they worked the shift.
     *
     * @param schedule the rostered shift, or null for a day nobody rostered -
     *                 where the hours stay zero because there is no shift to
     *                 say how long a full day is. The status still carries the
     *                 day's value for payroll, which pays from
     *                 {@code presentDays} rather than from these hours.
     */
    private void applyForcedStatus(DailyAttendance record, ShiftSchedule schedule, AttendanceStatus status) {
        BigDecimal shiftHours = schedule == null
                ? BigDecimal.ZERO
                : BigDecimal.valueOf(schedule.getShift().getWorkingHours());

        BigDecimal workingHours = switch (status) {
            case PRESENT -> shiftHours;
            case HALF_DAY -> shiftHours.multiply(HALF);
            default -> BigDecimal.ZERO;
        };

        record.setStatus(status);
        record.setFirstIn(null);
        record.setLastOut(null);
        record.setWorkingHours(workingHours.setScale(HOUR_SCALE, RoundingMode.HALF_UP));
        record.setBreakHours(zeroHours());
        record.setOvertimeHours(zeroHours());
        record.setLateMinutes(0);
        record.setEarlyExitMinutes(0);
    }

    // ---- bulk upload -------------------------------------------------------

    /**
     * Declares a stretch of days outright, for one employee, without any punch
     * times - the bulk form of {@link #correctDay}'s forced-status mode.
     *
     * <p>Exists for the people the biometric device never sees. Senior staff
     * marked {@link Employee#isAttendanceExempt()} are already handled by
     * generation and need nothing uploaded; this is the override on top of
     * that - a day one of them was genuinely absent - and the fallback for
     * anybody else when the device was down for a week.
     *
     * <p>Four kinds of day are reported back rather than written, because each
     * would be a wrong salary if it were silently overwritten:
     * <ul>
     *   <li><b>locked</b> - payroll already ran; unlock the month first, exactly
     *       as {@link #correctDay} refuses;</li>
     *   <li><b>approved leave</b> - the leave workflow already decided that day,
     *       and a blanket "present all month" must not erase a deduction
     *       somebody approved;</li>
     *   <li><b>week off or holiday</b> - a range spanning a month would
     *       otherwise turn every Sunday into a working day. Recording work on
     *       one is a deliberate single-day act, so it stays with
     *       {@link #correctDay};</li>
     *   <li><b>not rostered</b> - no shift to declare hours against.</li>
     * </ul>
     *
     * <p>Rows land as {@link AttendanceRecordStatus#MANUAL} and so survive the
     * next regeneration, the same as any hand correction.
     */
    @Transactional
    public AttendanceBulkUploadResponse uploadDays(AttendanceBulkUploadRow row) {
        assertActorCan(row.getUploadedBy(), PermissionCode.ATTENDANCE_CORRECT, "Uploading attendance");
        Employee employee = employeeService.getEntityByUserId(row.getUserId());
        employeeService.assertManages(employee.getUserId());

        LocalDate from = row.getFromDate();
        LocalDate to = row.effectiveToDate();
        if (to.isBefore(from)) {
            throw new BusinessRuleException("toDate must be on or after fromDate");
        }

        String userId = employee.getUserId();
        Long companyId = employee.getCompany() == null ? null : employee.getCompany().getId();

        // A partial upload must not make omitted days disappear from payroll's
        // denominator. Establish the complete month through normal generation
        // first, preserving every locked/manual day, then apply the range.
        for (YearMonth month = YearMonth.from(from); !month.isAfter(YearMonth.from(to));
             month = month.plusMonths(1)) {
            if (!workPolicyResolver.tracksAttendance(employee, month.atEndOfMonth())) {
                throw new BusinessRuleException("Attendance is not tracked for " + userId + " in " + month
                        + " under the work policy");
            }
            generateFor(employee, month, row.getUploadedBy(), false, false, true,
                    resolveCompanyContext(companyId, month.atDay(1), month.atEndOfMonth()));
        }

        Set<LocalDate> holidays = holidayService.mandatoryHolidayDates(companyId, from, to);
        Map<LocalDate, LeaveCalculationService.LeaveDay> leaveDays =
                leaveCalculationService.approvedLeaveDaysBetween(userId, from, to);

        List<ShiftSchedule> stored = shiftScheduleRepository
                .findAllByUserIdAndShiftDateBetweenOrderByShiftDateAsc(userId, from, to);
        Map<LocalDate, ShiftSchedule> roster = defaultRosterResolver.merge(employee, stored, from, to).stream()
                .collect(Collectors.toMap(ShiftSchedule::getShiftDate, Function.identity(), (a, b) -> a));
        Map<LocalDate, DailyAttendance> existing = indexByDate(dailyAttendanceRepository
                .findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(userId, from, to));

        List<DailyAttendance> toSave = new ArrayList<>();
        List<AttendanceBulkUploadResponse.SkippedDay> skipped = new ArrayList<>();
        Set<YearMonth> touchedMonths = new HashSet<>();

        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            ShiftSchedule schedule = roster.get(date);
            if (schedule == null) {
                skipped.add(skip(userId, date, AttendanceBulkUploadResponse.Reason.NOT_ROSTERED,
                        "No shift rostered for this date"));
                continue;
            }
            if (schedule.isWeekOff() || holidays.contains(date)) {
                skipped.add(skip(userId, date, AttendanceBulkUploadResponse.Reason.NON_WORKING_DAY,
                        schedule.isWeekOff() ? "Weekly off" : "Holiday"));
                continue;
            }
            if (leaveDays.containsKey(date)) {
                skipped.add(skip(userId, date, AttendanceBulkUploadResponse.Reason.ON_LEAVE,
                        "Approved leave already covers this day"));
                continue;
            }
            DailyAttendance current = existing.get(date);
            if (current != null && current.isLocked()) {
                skipped.add(skip(userId, date, AttendanceBulkUploadResponse.Reason.LOCKED,
                        "Payroll has been generated - unlock the month first"));
                continue;
            }

            DailyAttendance record = current != null ? current : new DailyAttendance();
            record.setUserId(userId);
            record.setAttendanceDate(date);
            record.setShiftCode(schedule.getShift().getShiftCode());
            record.setWeekOff(false);
            record.setConfiguredWeekOff(employee.hasConfiguredWeekOffOn(date));
            record.setHoliday(false);
            record.setInvalidPunch(false);
            applyForcedStatus(record, schedule, row.effectiveStatus());

            record.setRecordStatus(AttendanceRecordStatus.MANUAL);
            record.setRemarks(row.getRemarks());
            record.setUpdatedBy(row.getUploadedBy());
            record.setUpdatedAt(Instant.now());
            if (record.getGeneratedAt() == null) {
                // A legacy/manual row preserved by baseline generation may
                // still have no generation stamp.
                record.setGeneratedAt(Instant.now());
                record.setGeneratedBy(row.getUploadedBy());
            }

            toSave.add(record);
            touchedMonths.add(YearMonth.from(date));
        }

        List<DailyAttendance> saved = dailyAttendanceRepository.saveAll(toSave);
        if (!saved.isEmpty()) {
            policyApplicationRepository.deleteByUserIdAndAttendanceDateIn(userId,
                    saved.stream().map(DailyAttendance::getAttendanceDate).toList());
        }
        touchedMonths.forEach(month -> rebuildSummary(employee, month));

        log.info("attendance.bulkUpload userId={} from={} to={} status={} applied={} skipped={} by={}",
                userId, from, to, row.effectiveStatus(), saved.size(), skipped.size(), row.getUploadedBy());
        auditService.record("ATTENDANCE_BULK_UPLOAD", "DailyAttendance", userId + " " + from + ".." + to,
                AuditOutcome.SUCCESS, "status=" + row.effectiveStatus() + " applied=" + saved.size()
                        + " skipped=" + skipped.size() + " remarks=" + row.getRemarks());

        return new AttendanceBulkUploadResponse(1, saved.size(), skipped.size(),
                saved.stream().map(AttendanceRecordResponse::of).toList(), skipped, List.of());
    }

    private AttendanceBulkUploadResponse.SkippedDay skip(String userId, LocalDate date,
                                                          AttendanceBulkUploadResponse.Reason reason,
                                                          String detail) {
        return new AttendanceBulkUploadResponse.SkippedDay(userId, date, reason, detail);
    }

    // ---- locking -----------------------------------------------------------

    /** Freezes the month so an already-paid period stays reproducible. */
    @Transactional
    public int lockMonth(String userId, YearMonth month) {
        Employee employee = employeeService.getEntityByUserId(userId); // tenant check; see unlockMonth's Javadoc
        return lockMonth(employee, month);
    }

    /**
     * Same as {@link #lockMonth(String, YearMonth)}, for a caller (e.g.
     * {@code PayrollService.build}) that already resolved and tenant-checked
     * the target {@link Employee} in the same transaction - skips the
     * otherwise-redundant repeat lookup.
     */
    @Transactional
    public int lockMonth(Employee employee, YearMonth month) {
        return setLocked(employee.getUserId(), month, true);
    }

    /**
     * Reopens a paid month for correction. The payroll already generated is not
     * touched - regenerate it afterwards to pick the corrections up.
     *
     * <p>Resolves {@code userId} through the tenant-checked
     * {@code EmployeeService} before touching anything - found missing during
     * a full security audit, alongside the identical gap in
     * {@link #correctDay}. {@code assertActorCan} only proves the <em>caller</em>
     * holds the permission; it says nothing about which company - or, for a
     * supervisor, which team - the records being unlocked belong to.
     */
    @Transactional
    public int unlockMonth(String userId, YearMonth month, String actorId) {
        assertActorCan(actorId, PermissionCode.ATTENDANCE_UNLOCK, "Unlocking attendance");
        Employee employee = employeeService.getEntityByUserId(userId);
        userId = employee.getUserId();
        employeeService.assertManages(userId);
        log.info("attendance.unlock userId={} month={} by={}", userId, month, actorId);
        int updated = setLocked(userId, month, false) + summaryUploadService.unlock(userId, month);
        auditService.record("ATTENDANCE_UNLOCK", "DailyAttendance", userId + " " + month,
                AuditOutcome.SUCCESS, "daysUnlocked=" + updated);
        return updated;
    }

    private int setLocked(String userId, YearMonth month, boolean locked) {
        List<DailyAttendance> records = dailyAttendanceRepository
                .findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(
                        userId, month.atDay(1), month.atEndOfMonth()).stream()
                .filter(record -> record.isLocked() != locked)
                .peek(record -> record.setLocked(locked))
                .toList();
        dailyAttendanceRepository.saveAll(records);
        return records.size();
    }

    // ---- reads -------------------------------------------------------------

    /**
     * Day-by-day attendance for an arbitrary window: the stored record where
     * one exists, a transient preview computed from punches where it does not.
     * Nothing is written either way.
     */
    @Transactional(readOnly = true)
    public List<DailyAttendanceResponse> getDailyAttendance(String userId, LocalDate fromDate, LocalDate toDate) {
        Employee employee = employeeService.getEntityByUserId(userId);
        userId = employee.getUserId();
        employeeService.assertSelfOrManages(userId);
        if (fromDate.isAfter(toDate)) {
            throw new BusinessRuleException("fromDate must be on or before toDate");
        }

        Map<LocalDate, DailyAttendance> stored = indexByDate(dailyAttendanceRepository
                .findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(userId, fromDate, toDate));

        Long companyId = employee.getCompany() == null ? null : employee.getCompany().getId();
        AttendanceRule rule = attendanceRuleService.getActiveRuleForCompany(companyId);
        Set<LocalDate> holidays = holidayService.mandatoryHolidayDates(companyId, fromDate, toDate);
        // Read across the whole window, not just the first month of it.
        Map<LocalDate, LeaveCalculationService.LeaveDay> leaveDays =
                leaveCalculationService.approvedLeaveDaysBetween(userId, fromDate, toDate);

        List<AttendancePolicyRule> policyRules =
                attendancePolicyResolver.loadCompanyRules(companyId, toDate);

        ResolvedRange resolved = resolve(employee, fromDate, toDate, rule);

        Map<LocalDate, DailyAttendanceResponse> byDate = new HashMap<>();
        for (AttendanceWindowResolver.DayWindow window : resolved.days()) {
            LocalDate date = window.date();
            DailyAttendance record = stored.get(date);
            byDate.put(date, record != null
                    ? toDailyResponse(record)
                    : computeDay(employee, window, resolved.punchesOn(date), holidays, leaveDays,
                            rule, policyRules).day());
        }
        // A stored day whose roster row was deleted afterwards still exists, still
        // counts towards the month, and must not vanish from the day-by-day read
        // just because the roster no longer explains it.
        stored.forEach((date, record) -> byDate.putIfAbsent(date, toDailyResponse(record)));

        return byDate.values().stream()
                .sorted(Comparator.comparing(DailyAttendanceResponse::attendanceDate))
                .toList();
    }

    /**
     * The month's report. Reads the stored days once generated; otherwise
     * returns a preview computed from punches without persisting anything, so a
     * read can never overwrite a correction.
     */
    @Transactional(readOnly = true)
    public MonthlyAttendanceResponse getMonthlyAttendance(String userId, YearMonth month) {
        Employee employee = employeeService.getEntityByUserId(userId);
        userId = employee.getUserId();
        employeeService.assertSelfOrManages(userId);
        List<DailyAttendance> stored = storedDays(userId, month);

        // A month kept by hand shows the figures that were uploaded for it, not
        // a preview from punches that month does not have.
        Optional<AttendanceSummaryUpload> uploaded = stored.isEmpty()
                ? summaryUploadService.find(userId, month) : Optional.empty();
        MonthlyAttendanceResponse report = uploaded.isPresent()
                ? uploadedMonth(employee, month, uploaded.get())
                : stored.isEmpty()
                ? previewMonth(employee, month)
                : aggregateStored(employee, month, inputsFor(employee, month, stored));
        return report.withAttendanceTracked(workPolicyResolver.tracksAttendance(employee, month.atEndOfMonth()));
    }

    /** The stored attendance rows for a period. */
    @Transactional(readOnly = true)
    public List<AttendanceRecordResponse> getRecords(String userId, YearMonth month) {
        Employee employee = employeeService.getEntityByUserId(userId);
        userId = employee.getUserId();
        employeeService.assertSelfOrManages(userId);
        return storedDays(userId, month).stream().map(AttendanceRecordResponse::of).toList();
    }

    /**
     * The summary payroll consumes. Refuses rather than silently deriving one,
     * because paying against attendance nobody generated is the failure this
     * whole feature exists to prevent.
     */
    @Transactional
    public MonthlyAttendanceSummary getGeneratedSummary(String userId, YearMonth month) {
        return getGeneratedSummary(employeeService.getEntityByUserId(userId), month);
    }

    /**
     * Same as {@link #getGeneratedSummary(String, YearMonth)}, for a caller
     * (e.g. {@code PayrollService.build}) that already resolved and
     * tenant-checked the target {@link Employee} in the same transaction -
     * skips the otherwise-redundant repeat lookup.
     */
    @Transactional
    public MonthlyAttendanceSummary getGeneratedSummary(Employee employee, YearMonth month) {
        String userId = employee.getUserId();
        List<DailyAttendance> stored = storedDays(userId, month);
        if (stored.isEmpty()) {
            throw new BusinessRuleException("Attendance has not been generated for " + userId
                    + " for " + month + " - generate and review it before running payroll");
        }
        return rebuildSummary(employee, month, stored);
    }

    /**
     * Mandatory holidays between two dates that fell on a day the employee
     * would otherwise have worked - a stored day flagged {@code holiday} but
     * not {@code weekOff}. A holiday that lands on a weekly off took nothing
     * away, so it is not counted.
     *
     * <p>Read off the stored rows, like every other figure payroll pays from,
     * so a later edit to the holiday calendar cannot move a generated month.
     * Counted whatever the day's status: a holiday is paid because it is a
     * holiday, and working it is paid separately through overtime.
     */
    @Transactional(readOnly = true)
    public long paidHolidayDays(String userId, LocalDate fromDate, LocalDate toDate) {
        return dailyAttendanceRepository
                .findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(userId, fromDate, toDate)
                .stream()
                .filter(day -> day.isHoliday() && !day.isWeekOff())
                .count();
    }

    /**
     * Refreshes the cached summaries from the stored days. Employees with no
     * generated attendance are skipped rather than rebuilt from raw punches.
     */
    @Transactional
    public List<MonthlyAttendanceSummary> syncSummaries(YearMonth month) {
        return syncSummaries(month, employeeService.getActiveEntities());
    }

    /**
     * The same resync over an explicitly supplied population.
     *
     * <p>Exists because {@link EmployeeService#getActiveEntities()} above
     * deliberately excludes a labour contractor's workers (see
     * {@code Employee#getContractor()}), so the no-argument form cannot
     * refresh them - and a contractor's monthly report reads the same cached
     * {@link MonthlyAttendanceSummary} rows a company report does, which have
     * to be current before it is sent out. The caller owns authorization for
     * the batch it passes; {@code ContractorAttendanceReportService} resolves
     * its list through the contractor tenant check first.
     */
    @Transactional
    public List<MonthlyAttendanceSummary> syncSummaries(YearMonth month, List<Employee> employees) {
        if (employees.isEmpty()) {
            return List.of();
        }
        // Everything the rebuild reads, for all of them at once: one statement
        // per kind of row instead of one per employee. The days and the leave
        // reach a little past the month because the sandwich rule looks there.
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();
        LocalDate from = first.minusDays(SandwichLeaveEvaluator.LOOK_AROUND_DAYS);
        LocalDate to = last.plusDays(SandwichLeaveEvaluator.LOOK_AROUND_DAYS);
        String monthKey = month.toString();
        List<String> userIds = employees.stream().map(Employee::getUserId).toList();

        Map<String, List<DailyAttendance>> daysByUser = dailyAttendanceRepository
                .findAllByUserIdInAndAttendanceDateBetweenOrderByUserIdAscAttendanceDateAsc(userIds, from, to)
                .stream().collect(Collectors.groupingBy(DailyAttendance::getUserId));
        Map<String, List<LeaveRequest>> leaveByUser =
                leaveCalculationService.approvedLeaveByUser(userIds, from, to);
        Map<String, List<AttendancePolicyApplication>> appliedByUser = policyApplicationRepository
                .findAllByUserIdInAndAttendanceDateBetween(userIds, first, last)
                .stream().collect(Collectors.groupingBy(AttendancePolicyApplication::getUserId));
        Map<String, MonthlyAttendanceSummary> summaryByUser = monthlyAttendanceSummaryRepository
                .findAllByUserIdInAndMonth(userIds, monthKey)
                .stream().collect(Collectors.toMap(MonthlyAttendanceSummary::getUserId, Function.identity()));
        Map<String, List<AttendancePolicyOutcome>> outcomesByUser = policyOutcomeRepository
                .findAllByUserIdInAndMonth(userIds, monthKey)
                .stream().collect(Collectors.groupingBy(AttendancePolicyOutcome::getUserId));
        Map<Long, List<AttendancePolicyRule>> rulesByCompany = new HashMap<>();

        List<MonthlyAttendanceSummary> summaries = new ArrayList<>();
        for (Employee employee : employees) {
            String userId = employee.getUserId();
            List<DailyAttendance> around = daysByUser.getOrDefault(userId, List.of());
            List<DailyAttendance> stored = around.stream()
                    .filter(day -> YearMonth.from(day.getAttendanceDate()).equals(month))
                    .toList();
            if (stored.isEmpty()) {
                continue;
            }
            List<LeaveRequest> leave = leaveByUser.getOrDefault(userId, List.of());
            Long companyId = employee.getCompany() == null ? null : employee.getCompany().getId();
            MonthInputs inputs = new MonthInputs(stored,
                    LeaveCalculationService.leaveDaysOf(leave, first, last),
                    appliedByUser.getOrDefault(userId, List.of()),
                    rulesByCompany.computeIfAbsent(companyId,
                            id -> attendancePolicyResolver.loadCompanyRules(id, first)),
                    adjacentLeaveUnpaid -> sandwichCharge(around,
                            LeaveCalculationService.leaveDaysOf(leave, from, to), month, adjacentLeaveUnpaid));
            summaries.add(rebuildSummary(employee, month, inputs,
                    Optional.ofNullable(summaryByUser.get(userId)),
                    outcomesByUser.getOrDefault(userId, List.of())));
        }
        return summaries;
    }

    /**
     * Batched form of {@link #getDailyAttendance} for a single day across
     * many employees at once - reuses the identical per-employee
     * windowing/punch computation ({@link #windowedFrom},
     * {@link #computeFromPunches}) this class already uses for a
     * single-employee read, so the status for any one employee is
     * unchanged; only how the underlying data is fetched differs - a
     * handful of {@code IN}-clause queries for the whole batch instead of
     * the same half-dozen queries repeated once per employee. Built for
     * {@code DashboardService}'s "who was present" aggregates, previously
     * the single biggest source of redundant queries in the app (one
     * {@link #getDailyAttendance} call per employee per day).
     *
     * <p>Deliberately skips the per-target {@code assertSelfOrManages} check
     * {@link #getDailyAttendance} performs on every call - the caller is
     * expected to authorize the whole batch itself, once, up front - {@code
     * DashboardService} passes only {@code EmployeeService.getActiveVisibleEntities()},
     * the employees the caller may see.
     */
    @Transactional(readOnly = true)
    public Map<String, AttendanceStatus> statusesOn(List<Employee> employees, LocalDate date) {
        if (employees.isEmpty()) {
            return Map.of();
        }
        List<String> userIds = employees.stream().map(Employee::getUserId).toList();

        Map<String, AttendanceStatus> result = new HashMap<>();
        Map<String, DailyAttendance> storedByUser = dailyAttendanceRepository
                .findAllByUserIdInAndAttendanceDate(userIds, date).stream()
                .collect(Collectors.toMap(DailyAttendance::getUserId, Function.identity()));
        storedByUser.forEach((userId, record) -> result.put(userId, record.getStatus()));

        List<Employee> needPreview = employees.stream()
                .filter(employee -> !storedByUser.containsKey(employee.getUserId()))
                .toList();
        if (needPreview.isEmpty()) {
            return result;
        }
        List<String> previewUserIds = needPreview.stream().map(Employee::getUserId).toList();

        Map<Long, CompanyGenerationContext> contextsByCompany = new HashMap<>();
        Map<String, List<ShiftSchedule>> rosterByUser = shiftScheduleRepository
                .findAllByUserIdInAndShiftDateBetween(previewUserIds, date.minusDays(1), date.plusDays(1))
                .stream()
                .collect(Collectors.groupingBy(ShiftSchedule::getUserId));
        rosterByUser.values().forEach(list -> list.sort(Comparator.comparing(ShiftSchedule::getShiftDate)));

        Map<String, LeaveCalculationService.LeaveDay> leaveByUser =
                leaveCalculationService.approvedLeaveDayOn(previewUserIds, date);

        // Each employee's own windows for this day and its neighbours, built by
        // the identical resolver the single-employee path uses - just fed a
        // pre-fetched, per-employee roster slice instead of querying one at a
        // time. The punch partition needs the neighbouring days present or the
        // previous night's shift would not be competing for its own exit punch.
        Map<String, List<AttendanceWindowResolver.DayWindow>> windowsByUser = new HashMap<>();
        for (Employee employee : needPreview) {
            String userId = employee.getUserId();
            Long companyId = employee.getCompany() == null ? null : employee.getCompany().getId();
            CompanyGenerationContext context = contextsByCompany.computeIfAbsent(companyId,
                    id -> resolveCompanyContext(id, date, date));
            // Same merge the single-employee path applies, on the pre-fetched
            // slice: an employee on a fixed shift has a roster whether or not
            // anybody wrote one down, and the dashboard has to see it too or
            // every permanent employee reads as unscheduled.
            List<ShiftSchedule> roster = defaultRosterResolver.merge(employee,
                    rosterByUser.getOrDefault(userId, List.of()),
                    date.minusDays(1), date.plusDays(1));
            List<AttendanceWindowResolver.DayWindow> windows = windowResolver
                    .windowsFor(roster, context.rule());
            if (windows.stream().anyMatch(w -> w.date().equals(date))) {
                windowsByUser.put(userId, windows);
            }
            // No window on this date means not scheduled - left out of `result`
            // below exactly as an empty roster would leave isPresentOn false.
        }
        if (windowsByUser.isEmpty()) {
            return result;
        }

        // One punch fetch spanning every scheduled employee's own span for this
        // date, then partitioned per employee by the same resolver - the exact
        // ownership rule the per-employee path applies itself.
        LocalDateTime broadStart = windowsByUser.values().stream()
                .map(windowResolver::fetchFrom).min(LocalDateTime::compareTo).orElseThrow();
        LocalDateTime broadEnd = windowsByUser.values().stream()
                .map(windowResolver::fetchTo).max(LocalDateTime::compareTo).orElseThrow();
        Map<String, List<DeviceLog>> punchesByUser = deviceLogRepository
                .findAllByUserIdInAndLogDateBetweenOrderByLogDateAsc(
                        List.copyOf(windowsByUser.keySet()), broadStart, broadEnd)
                .stream()
                .collect(Collectors.groupingBy(DeviceLog::getUserId));

        for (Employee employee : needPreview) {
            String userId = employee.getUserId();
            List<AttendanceWindowResolver.DayWindow> windows = windowsByUser.get(userId);
            if (windows == null) {
                continue;
            }
            Long companyId = employee.getCompany() == null ? null : employee.getCompany().getId();
            CompanyGenerationContext context = contextsByCompany.get(companyId);

            List<DeviceLog> punches = windowResolver.dedupe(
                    punchesByUser.getOrDefault(userId, List.of()).stream()
                            .sorted(Comparator.comparing(DeviceLog::getLogDate))
                            .toList());
            AttendanceWindowResolver.Resolution resolution = windowResolver.assign(windows, punches);

            AttendanceWindowResolver.DayWindow window = windows.stream()
                    .filter(w -> w.date().equals(date)).findFirst().orElseThrow();
            Map<LocalDate, LeaveCalculationService.LeaveDay> leaveDaysForEmployee =
                    leaveByUser.containsKey(userId) ? Map.of(date, leaveByUser.get(userId)) : Map.of();

            AttendanceCalculationService.PolicyAwareDay computed = computeDay(employee, window,
                    resolution.punchesOn(date), context.holidays(), leaveDaysForEmployee,
                    context.rule(), context.policyRules());
            result.put(userId, computed.day().status());
        }

        return result;
    }

    // ---- internals ---------------------------------------------------------

    /**
     * One employee's roster and punches for a range, already partitioned.
     *
     * <p>The roster is read one day either side of the requested range so a
     * night shift on the last day of a month competes properly with the first
     * day of the next - and so the first day of the range knows whether the
     * previous night is still running. Only days inside the range are returned
     * in {@link ResolvedRange#days()}; the neighbours exist purely so the
     * partition is decided against the real roster rather than a truncated one.
     */
    private record ResolvedRange(List<AttendanceWindowResolver.DayWindow> days,
                                 AttendanceWindowResolver.Resolution resolution) {

        List<DeviceLog> punchesOn(LocalDate date) {
            return resolution.punchesOn(date);
        }
    }

    /** Resolves one employee's range: roster, punches, and who owns what. */
    private ResolvedRange resolve(Employee employee, LocalDate fromDate, LocalDate toDate,
                                  AttendanceRule rule) {
        List<ShiftSchedule> stored = shiftScheduleRepository
                .findAllByUserIdAndShiftDateBetweenOrderByShiftDateAsc(
                        employee.getUserId(), fromDate.minusDays(1), toDate.plusDays(1));
        // The default days are merged over the same one-day-either-side span the
        // stored rows are read across, not just the requested range. A night
        // shift on the last day of a month reaches into the next one, and the
        // partition can only decide that correctly if the neighbouring days are
        // present - a derived neighbour is as load-bearing there as a stored one.
        List<ShiftSchedule> roster = defaultRosterResolver.merge(
                employee, stored, fromDate.minusDays(1), toDate.plusDays(1));
        return resolveFrom(roster, employee.getUserId(), fromDate, toDate, rule);
    }

    /**
     * Same as {@link #resolve}, given the roster already fetched - lets a
     * batched caller ({@link #statusesOn}) supply one IN-clause roster fetch
     * across many employees instead of one query per employee. {@code roster}
     * must be ordered ascending by {@code shiftDate}.
     *
     * <p>Punches are fetched <b>once</b> for the whole range and partitioned in
     * memory. The previous design issued one range query per rostered day -
     * around thirty per employee per month - and decided ownership by whether
     * those ranges happened to overlap. Partitioning makes "a punch belongs to
     * at most one day" true by construction, and collapses the query count to
     * one per employee.
     */
    private ResolvedRange resolveFrom(List<ShiftSchedule> roster, String userId,
                                      LocalDate fromDate, LocalDate toDate, AttendanceRule rule) {
        List<AttendanceWindowResolver.DayWindow> windows = windowResolver.windowsFor(roster, rule);
        if (windows.isEmpty()) {
            return new ResolvedRange(List.of(),
                    new AttendanceWindowResolver.Resolution(Map.of(), Set.of(), List.of()));
        }

        List<DeviceLog> punches = windowResolver.dedupe(deviceLogRepository
                .findAllByUserIdAndLogDateBetweenOrderByLogDateAsc(
                        userId, windowResolver.fetchFrom(windows), windowResolver.fetchTo(windows)));

        return finishResolve(windows, punches, fromDate, toDate);
    }

    /** Shared tail of both resolve paths: partition, then keep only the days in range. */
    private ResolvedRange finishResolve(List<AttendanceWindowResolver.DayWindow> windows,
                                        List<DeviceLog> punches, LocalDate fromDate, LocalDate toDate) {
        AttendanceWindowResolver.Resolution resolution = windowResolver.assign(windows, punches);

        List<AttendanceWindowResolver.DayWindow> inRange = windows.stream()
                .filter(w -> !w.date().isBefore(fromDate) && !w.date().isAfter(toDate))
                .toList();

        if (!resolution.conflictDates().isEmpty()) {
            log.warn("attendance.roster-conflict dates={} - consecutive shifts overlap, so nobody "
                    + "could have worked both. Punches were assigned to the earlier shift date.",
                    resolution.conflictDates());
        }
        if (!resolution.unassigned().isEmpty()) {
            log.info("attendance.unassigned-punches count={} - punches inside no rostered day's window",
                    resolution.unassigned().size());
        }
        return new ResolvedRange(inRange, resolution);
    }

    /**
     * One day of attendance derived from the punches that day owns, with this
     * employee's day-scoped policy applied.
     *
     * <p>The policy is resolved per <b>date</b>, not once per employee: a rule
     * version effective mid-month must apply to the days after it and not the
     * days before, which is what stops a rule written in September re-pricing
     * August. {@code policyRules} is the whole company's rule set, loaded once
     * per generation run, so resolving per day costs no queries.
     */
    private AttendanceCalculationService.PolicyAwareDay computeDay(
            Employee employee, AttendanceWindowResolver.DayWindow window,
            List<DeviceLog> punches, Set<LocalDate> holidays,
            Map<LocalDate, LeaveCalculationService.LeaveDay> leaveDays,
            AttendanceRule rule, List<AttendancePolicyRule> policyRules) {
        ShiftSchedule schedule = window.schedule();
        LocalDate date = schedule.getShiftDate();

        if (employee.isAttendanceExempt()) {
            // This branch is shared by generation and every read-only preview:
            // an exempt employee's day follows the roster, not missing punches.
            DailyAttendance record = new DailyAttendance();
            applyRosterOnlyDay(record, employee.getUserId(), schedule, holidays.contains(date),
                    leaveDays.containsKey(date));
            return new AttendanceCalculationService.PolicyAwareDay(toDailyResponse(record), List.of(),
                    BigDecimal.ZERO, BigDecimal.ZERO);
        }

        ResolvedPolicy policy = attendancePolicyResolver.resolve(policyRules, employee, date);

        return attendanceCalculationService.calculateDay(employee.getUserId(), date, schedule.getShift(),
                punches, schedule.isWeekOff(), holidays.contains(date), leaveDays.containsKey(date),
                rule, policy);
    }

    private void applyComputed(DailyAttendance record, String userId, ShiftSchedule schedule,
                               DailyAttendanceResponse computed, boolean holiday) {
        record.setUserId(userId);
        record.setAttendanceDate(schedule.getShiftDate());
        record.setShiftCode(schedule.getShift().getShiftCode());
        record.setFirstIn(computed.firstIn());
        record.setLastOut(computed.lastOut());
        record.setWorkingHours(computed.workingHours());
        record.setBreakHours(computed.breakHours());
        record.setOvertimeHours(computed.overtimeHours());
        record.setLateMinutes(computed.lateMinutes());
        record.setEarlyExitMinutes(computed.earlyExitMinutes());
        record.setInvalidPunch(computed.invalidPunch());
        record.setWeekOff(schedule.isWeekOff());
        record.setHoliday(holiday);
        record.setStatus(computed.status());
    }

    private MonthlyAttendanceResponse uploadedMonth(Employee employee, YearMonth month,
                                                    AttendanceSummaryUpload upload) {
        MonthlyAttendanceSummary totals = summaryUploadService.toSummary(upload, employee);
        return new MonthlyAttendanceResponse(employee.getUserId(), employee.getEmployeeName(), month,
                totals.getWorkingDays(), totals.getPresentDays(), totals.getAbsentDays(), 0,
                totals.getLeaveDays(), 0, 0, 0, 0, 0, totals.getTotalHours(), totals.getOvertimeHours(),
                totals.getLopDays(), totals.getPolicyLopDays(), SandwichLeaveEvaluator.Charge.NONE,
                totals.getCompOffCreditDays(), totals.getPaidDayOffDays(), 0, 0, List.of(), true, List.of());
    }

    private MonthlyAttendanceResponse previewMonth(Employee employee, YearMonth month) {
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();

        Long companyId = employee.getCompany() == null ? null : employee.getCompany().getId();
        AttendanceRule rule = attendanceRuleService.getActiveRuleForCompany(companyId);
        Set<LocalDate> holidays = holidayService.mandatoryHolidayDates(companyId, first, last);
        Map<LocalDate, LeaveCalculationService.LeaveDay> leaveDays =
                leaveCalculationService.approvedLeaveDaysBetween(employee.getUserId(), first, last);

        List<AttendancePolicyRule> policyRules =
                attendancePolicyResolver.loadCompanyRules(companyId, last);

        ResolvedRange resolved = resolve(employee, first, last, rule);
        List<AttendanceWindowResolver.DayWindow> roster = resolved.days();

        List<DailyAttendanceResponse> days = new ArrayList<>(roster.size());
        Set<LocalDate> workingDates = new HashSet<>();
        // A preview persists nothing, so the trace it needs for the month-scoped
        // rules is the one it just computed in memory rather than the stored one.
        Set<LocalDate> latePenalised = new HashSet<>();
        BigDecimal compOff = BigDecimal.ZERO;
        BigDecimal paidDayOff = BigDecimal.ZERO;
        long weekOffWorked = 0;
        for (AttendanceWindowResolver.DayWindow window : roster) {
            LocalDate date = window.date();
            AttendanceCalculationService.PolicyAwareDay computed = computeDay(employee, window,
                    resolved.punchesOn(date), holidays, leaveDays, rule, policyRules);
            days.add(computed.day());
            computed.trace().stream()
                    .filter(row -> row.getRuleType() == com.accusharp.hrms.enums.RuleType.LATE_ARRIVAL)
                    .forEach(row -> latePenalised.add(row.getAttendanceDate()));
            compOff = compOff.add(computed.compOffCredit());
            paidDayOff = paidDayOff.add(computed.paidDayCredit());
            if (!window.schedule().isWeekOff() && !holidays.contains(date)) {
                workingDates.add(date);
            }
            boolean weeklyOff = window.schedule().isWeekOff() || employee.hasConfiguredWeekOffOn(date);
            if (weeklyOff && computed.day().status().dayFraction().signum() > 0) {
                weekOffWorked++;
            }
        }

        long holidayDays = roster.stream().filter(w -> holidays.contains(w.date())).count();
        long weekOffDays = roster.stream().filter(w -> w.schedule().isWeekOff()).count();

        // A preview covers rostered days only, so it can hold no unassigned
        // punches on a weekly off - those days only exist once generated.
        return aggregate(employee, month, days, workingDates, leaveDays, holidayDays, weekOffDays,
                latePenalised, compOff.setScale(DAY_SCALE, RoundingMode.HALF_UP),
                new WeekOffTally(paidDayOff.setScale(DAY_SCALE, RoundingMode.HALF_UP), weekOffWorked, 0),
                monthRules(employee, month),
                adjacentLeaveUnpaid -> sandwichLeaveEvaluator.charge(employee.getUserId(), month,
                        adjacentLeaveUnpaid));
    }

    /**
     * Rolls up the stored days. Week-off and holiday counts come from the
     * snapshotted flags rather than the status, because working a holiday
     * yields {@code PRESENT} - the day is still a holiday.
     */
    private MonthlyAttendanceResponse aggregateStored(Employee employee, YearMonth month, MonthInputs inputs) {
        List<DailyAttendance> stored = inputs.stored();
        List<AttendancePolicyApplication> applied = inputs.applied();
        return aggregate(employee, month,
                stored.stream().map(this::toDailyResponse).toList(),
                workingDatesOf(stored),
                inputs.leaveDays(),
                stored.stream().filter(DailyAttendance::isHoliday).count(),
                stored.stream().filter(DailyAttendance::isWeekOff).count(),
                latePenalisedDates(applied),
                sumCredit(applied, AttendancePolicyApplication::getCompOffCredit),
                new WeekOffTally(sumCredit(applied, AttendancePolicyApplication::getPaidDayCredit),
                        stored.stream().filter(DailyAttendance::isWorkedOnWeekOff).count(),
                        stored.stream().filter(DailyAttendance::isUnrosteredPunchOnWeekOff).count()),
                inputs.companyRules(), inputs.sandwichCharge());
    }

    /**
     * Everything a month's roll-up reads besides the employee: the stored days,
     * the approved leave, the policy rows (read once - the late days, the comp-off
     * and the paid-day-off credits all come from them), the company's rules, and
     * the sandwich rule's answer for a given "adjacent leave is unpaid" setting.
     * {@link #inputsFor} reads them for one employee; {@link #syncSummaries} reads
     * them for a whole population in one statement each.
     */
    private record MonthInputs(List<DailyAttendance> stored,
                               Map<LocalDate, LeaveCalculationService.LeaveDay> leaveDays,
                               List<AttendancePolicyApplication> applied,
                               List<AttendancePolicyRule> companyRules,
                               Function<Boolean, SandwichLeaveEvaluator.Charge> sandwichCharge) {
    }

    private MonthInputs inputsFor(Employee employee, YearMonth month, List<DailyAttendance> stored) {
        String userId = employee.getUserId();
        return new MonthInputs(stored,
                leaveCalculationService.approvedLeaveDaysInMonth(userId, month),
                policyApplicationRepository.findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(
                        userId, month.atDay(1), month.atEndOfMonth()),
                monthRules(employee, month),
                adjacentLeaveUnpaid -> sandwichLeaveEvaluator.charge(userId, month, adjacentLeaveUnpaid));
    }

    /** The sandwich rule over days and leave already in hand - what {@code SandwichLeaveEvaluator#charge} reads itself. */
    private static SandwichLeaveEvaluator.Charge sandwichCharge(
            List<DailyAttendance> around, Map<LocalDate, LeaveCalculationService.LeaveDay> leave,
            YearMonth month, boolean adjacentLeaveUnpaid) {
        return SandwichLeaveEvaluator.charge(around.stream()
                .map(day -> SandwichLeaveEvaluator.Day.of(day, leave.get(day.getAttendanceDate())))
                .toList(), month, adjacentLeaveUnpaid);
    }

    /** Rolls the stored days up and writes the cached summary. */
    private MonthlyAttendanceSummary rebuildSummary(Employee employee, YearMonth month) {
        return rebuildSummary(employee, month, storedDays(employee.getUserId(), month));
    }

    private MonthlyAttendanceSummary rebuildSummary(Employee employee, YearMonth month,
                                                    List<DailyAttendance> stored) {
        String monthKey = month.toString();
        return rebuildSummary(employee, month, inputsFor(employee, month, stored),
                monthlyAttendanceSummaryRepository.findByUserIdAndMonth(employee.getUserId(), monthKey),
                policyOutcomeRepository.findAllByUserIdAndMonth(employee.getUserId(), monthKey));
    }

    /** The same, for a caller that already holds what is stored for the month. */
    private MonthlyAttendanceSummary rebuildSummary(Employee employee, YearMonth month, MonthInputs inputs,
                                                    Optional<MonthlyAttendanceSummary> storedSummary,
                                                    List<AttendancePolicyOutcome> storedOutcomes) {
        String userId = employee.getUserId();
        MonthlyAttendanceResponse rolled = aggregateStored(employee, month, inputs);

        String monthKey = month.toString();
        MonthlyAttendanceSummary summary = storedSummary
                .orElseGet(() -> MonthlyAttendanceSummary.builder().userId(userId).month(monthKey).build());

        summary.setWorkingDays(rolled.workingDays());
        summary.setPresentDays(rolled.presentDays());
        summary.setAbsentDays(rolled.absentDays());
        summary.setHalfDays(rolled.halfDays());
        summary.setLeaveDays(rolled.leaveDays());
        summary.setHolidayDays(rolled.holidayDays());
        summary.setWeekOffDays(rolled.weekOffDays());
        summary.setLateCount(rolled.lateCount());
        summary.setEarlyExitCount(rolled.earlyExitCount());
        summary.setInvalidPunches(rolled.invalidPunches());
        summary.setTotalHours(rolled.totalHours());
        summary.setOvertimeHours(rolled.overtimeHours());
        summary.setLopDays(rolled.lopDays());
        summary.setPolicyLopDays(rolled.policyLopDays());
        summary.setSandwichHolidayDays(rolled.sandwich().holidayDays());
        summary.setCompOffCreditDays(rolled.compOffCreditDays());
        summary.setPaidDayOffDays(rolled.paidDayOffDays());
        summary.setWeekOffWorkedDays(rolled.weekOffWorkedDays());
        summary.setWeekOffUnrosteredPunchDays(rolled.weekOffUnrosteredPunchDays());

        // Replaced wholesale, never merged: the outcomes are derived from a
        // replay that starts at a zero accumulator, so a rebuild must leave
        // exactly what this replay concluded and nothing from the last one.
        // Left alone when the replay concluded the same thing again, which is
        // every rebuild but the one after something actually changed.
        if (!sameOutcomes(storedOutcomes, rolled.policyOutcomes())) {
            policyOutcomeRepository.deleteAllInBatch(storedOutcomes);
            policyOutcomeRepository.saveAll(rolled.policyOutcomes());
        }

        return monthlyAttendanceSummaryRepository.save(summary);
    }

    /**
     * A month's weekly-off figures: days a {@code DAY_OFF_WORK = PAID_DAY} rule
     * credited into presentDays, days a weekly off was worked, and days somebody
     * punched on their weekly off with no shift assigned.
     */
    private record WeekOffTally(BigDecimal paidDayOffDays, long workedDays, long unrosteredPunchDays) {
    }

    /** The one place month-level figures are derived, stored or preview. */
    private MonthlyAttendanceResponse aggregate(Employee employee, YearMonth month,
                                                List<DailyAttendanceResponse> days,
                                                Set<LocalDate> workingDates,
                                                Map<LocalDate, LeaveCalculationService.LeaveDay> leaveDays,
                                                long holidayDays, long weekOffDays,
                                                Set<LocalDate> latePenalisedDates,
                                                BigDecimal compOffCreditDays,
                                                WeekOffTally weekOffTally,
                                                List<AttendancePolicyRule> companyRules,
                                                Function<Boolean, SandwichLeaveEvaluator.Charge> sandwichCharge) {

        long workingDays = workingDates.size();

        // Attendance on the days they were expected to work. Absence is measured
        // against this alone, so a Tuesday missed and a Sunday worked in its
        // place still reads as one absence - the swap is visible, not hidden.
        BigDecimal attendedWorkingDays = days.stream()
                .filter(day -> workingDates.contains(day.attendanceDate()))
                .map(day -> attendanceCalculationService.dayFraction(day.status()))
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(DAY_SCALE, RoundingMode.HALF_UP);
        // Plus any worked day off a DAY_OFF_WORK = PAID_DAY rule credited - added
        // to presentDays and never to workingDays. For a per-attended-day
        // employee that is one more paid day up to the cap; for anyone carrying
        // LOP it offsets an absence, and LOP still floors at zero.
        BigDecimal presentDays = attendedWorkingDays.add(weekOffTally.paidDayOffDays())
                .setScale(DAY_SCALE, RoundingMode.HALF_UP);

        BigDecimal leaveDayCount = leaveCalculationService.totalLeaveDays(leaveDays, workingDates);
        BigDecimal paidLeaveDays = leaveCalculationService.paidLeaveDays(leaveDays, workingDates);

        BigDecimal absentDays = BigDecimal.valueOf(workingDays)
                .subtract(attendedWorkingDays)
                .subtract(leaveDayCount)
                .max(BigDecimal.ZERO)
                .setScale(DAY_SCALE, RoundingMode.HALF_UP);

        long halfDays = days.stream().filter(day -> day.status() == AttendanceStatus.HALF_DAY).count();
        long lateCount = days.stream().filter(day -> day.lateMinutes() > 0).count();
        long earlyExitCount = days.stream().filter(day -> day.earlyExitMinutes() > 0).count();
        long invalidPunches = days.stream().filter(DailyAttendanceResponse::invalidPunch).count();

        BigDecimal totalHours = sumHours(days, DailyAttendanceResponse::workingHours);
        BigDecimal overtimeHours = sumHours(days, DailyAttendanceResponse::overtimeHours);

        BigDecimal baseLop = lopCalculationService.calculateLopDays(
                BigDecimal.valueOf(workingDays), presentDays, paidLeaveDays);

        // Month-scoped rules replay HERE rather than in rebuildSummary, because
        // rebuildSummary and the read path both funnel through this method.
        // Hooking only the persisting one would make GET /{userId}/monthly
        // disagree with the summary payroll pays from, by exactly the penalty.
        MonthPolicyEvaluator.MonthPolicyResult policyResult = monthPolicyEvaluator.apply(
                employee.getUserId(), month, days, workingDates, latePenalisedDates,
                attendancePolicyResolver.resolve(companyRules, employee, month.atDay(1)), sandwichCharge);

        // Clamped to working days - a slip reading "22 working days, 31 LOP
        // days" is not something to print - except holidays a sandwich rule
        // took, which are not working days. See MonthPolicyResult#addTo.
        BigDecimal lopDays = policyResult.addTo(baseLop, workingDays);

        return new MonthlyAttendanceResponse(employee.getUserId(), employee.getEmployeeName(), month,
                workingDays, presentDays, absentDays, halfDays, leaveDayCount, holidayDays, weekOffDays,
                lateCount, earlyExitCount, invalidPunches, totalHours, overtimeHours, lopDays,
                policyResult.lopDays(), policyResult.sandwich(),
                compOffCreditDays, weekOffTally.paidDayOffDays(),
                weekOffTally.workedDays(), weekOffTally.unrosteredPunchDays(),
                policyResult.outcomes(), true, days);
    }

    /**
     * The month-scoped policy for one employee, resolved on the <b>first</b> day
     * of the month.
     *
     * <p>Not the last, and not per day. A budget or an occurrence counter is a
     * property of the month as a whole, so it needs one version for the whole
     * month; resolving on the month's end would let a rule created on the 28th
     * retroactively re-judge the preceding 27 days, which is precisely the
     * surprise effective dating exists to prevent. Resolving on the 1st means a
     * month-scoped rule takes effect from the first full month on or after its
     * {@code effectiveFrom} - predictable, and it can be explained to an
     * employee in one sentence: the budget for September was the one set before
     * September began.
     */
    private List<AttendancePolicyRule> monthRules(Employee employee, YearMonth month) {
        Long companyId = employee.getCompany() == null ? null : employee.getCompany().getId();
        return attendancePolicyResolver.loadCompanyRules(companyId, month.atDay(1));
    }

    /**
     * A credit summed off the month's stored policy rows - the comp-off days and
     * the paid days a {@code DAY_OFF_WORK} rule gave. Read back from the stored
     * trace so a summary rebuild cannot quietly take a credited day back.
     */
    private BigDecimal sumCredit(List<AttendancePolicyApplication> applied,
                                 Function<AttendancePolicyApplication, BigDecimal> credit) {
        return applied.stream()
                .map(credit)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(DAY_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * Days a {@code LATE_ARRIVAL} rule already downgraded. Excluded from the
     * late-mark count so one late arrival is never charged twice - see
     * {@link MonthPolicyEvaluator#apply}.
     */
    private Set<LocalDate> latePenalisedDates(List<AttendancePolicyApplication> applied) {
        return applied.stream()
                .filter(row -> row.getRuleType() == com.accusharp.hrms.enums.RuleType.LATE_ARRIVAL)
                .map(AttendancePolicyApplication::getAttendanceDate)
                .collect(Collectors.toSet());
    }

    /** Whether two sets of outcome rows say the same thing, whatever their ids and order. */
    private static boolean sameOutcomes(List<AttendancePolicyOutcome> stored, List<AttendancePolicyOutcome> rolled) {
        Function<AttendancePolicyOutcome, String> said = outcome -> outcome.getRuleId() + "|"
                + outcome.getRuleType() + "|" + outcome.getRuleVersion() + "|" + outcome.getScope() + "|"
                + outcome.getScopeRef() + "|" + outcome.getLopDays().stripTrailingZeros().toPlainString() + "|"
                + outcome.getExplanation();
        return stored.stream().map(said).sorted().toList().equals(rolled.stream().map(said).sorted().toList());
    }

    private List<DailyAttendance> storedDays(String userId, YearMonth month) {
        return dailyAttendanceRepository.findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(
                userId, month.atDay(1), month.atEndOfMonth());
    }

    /**
     * Expected working days read off the stored rows rather than re-read from
     * the roster - a frozen month must not shift because someone edited the
     * roster or the holiday calendar afterwards.
     */
    private Set<LocalDate> workingDatesOf(List<DailyAttendance> stored) {
        return stored.stream()
                .filter(DailyAttendance::isWorkingDay)
                .map(DailyAttendance::getAttendanceDate)
                .collect(Collectors.toSet());
    }

    private DailyAttendanceResponse toDailyResponse(DailyAttendance record) {
        return new DailyAttendanceResponse(record.getUserId(), record.getAttendanceDate(),
                record.getShiftCode(), record.getFirstIn(), record.getLastOut(), record.getWorkingHours(),
                record.getBreakHours(), record.getOvertimeHours(), record.getLateMinutes(),
                record.getEarlyExitMinutes(), record.isInvalidPunch(), record.getStatus());
    }

    /**
     * Who a generation run covers - only ever employees the caller manages (see
     * {@code EmployeeService#assertManages}), and only the ones whose work policy
     * says they are tracked at all. A population paid a fixed monthly salary
     * punches nothing and is rostered nothing, so generating a month of absences
     * for them would be noise on every report and a deduction nobody meant.
     */
    private List<Employee> resolveEmployees(List<String> userIds, YearMonth month) {
        if (userIds == null || userIds.isEmpty()) {
            // Everyone on the books that month - a leaver's final month included.
            return employeeService.getManagedEntitiesOnBooksIn(month);
        }
        return userIds.stream().map(userId -> {
            Employee employee = employeeService.getEntityByUserId(userId);
            employeeService.assertManages(userId);
            return employee;
        }).toList();
    }

    private List<Employee> tracked(List<Employee> employees, YearMonth month) {
        return employees.stream()
                .filter(employee -> workPolicyResolver.tracksAttendance(employee, month.atEndOfMonth()))
                .toList();
    }

    private Map<LocalDate, DailyAttendance> indexByDate(List<DailyAttendance> records) {
        Map<LocalDate, DailyAttendance> index = new HashMap<>();
        records.forEach(record -> index.put(record.getAttendanceDate(), record));
        return index;
    }

    /**
     * The actor must hold the permission - through their role or a custom role,
     * the same answer {@code @authz.can} gives at the controller. Asked by name
     * rather than by role so a custom role granting it works past the gate too.
     * Whose records they may touch is a separate, per-target check:
     * {@code EmployeeService#assertManages}.
     */
    private void assertActorCan(String actorId, PermissionCode permission, String action) {
        Employee actor = employeeService.getEntityByUserId(actorId);
        if (!authorizationService.employeeCan(actor, permission.name())) {
            throw new BusinessRuleException(action + " requires the " + permission + " permission");
        }
    }

    private BigDecimal sumHours(List<DailyAttendanceResponse> days,
                                Function<DailyAttendanceResponse, BigDecimal> extractor) {
        return days.stream()
                .map(extractor)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(HOUR_SCALE, RoundingMode.HALF_UP);
    }

    private BigDecimal zeroHours() {
        return BigDecimal.ZERO.setScale(HOUR_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * What one employee's generation run did.
     *
     * @param rosterDays        days of the period the roster actually knew about -
     *                          zero is what makes an employee appear in
     *                          {@code employeesWithoutRoster}, and it deliberately
     *                          stays a count of <em>rostered</em> days so filling
     *                          the gaps does not hide the fact that there was no
     *                          roster to begin with
     * @param generated         days written, rostered and unrostered together
     * @param unrosteredGenerated the subset of {@code generated} that had no shift
     */
    private record GenerationTally(int rosterDays, int generated, int unrosteredGenerated,
                                   int manualPreserved, int lockedSkipped,
                                   List<AttendanceGenerationResponse.DayChange> changes) {
    }

    /**
     * The attendance rule, holiday calendar and policy rule set for one company,
     * resolved once per {@link #generate}.
     */
    private record CompanyGenerationContext(AttendanceRule rule, Set<LocalDate> holidays,
                                            List<AttendancePolicyRule> policyRules) {
    }
}
