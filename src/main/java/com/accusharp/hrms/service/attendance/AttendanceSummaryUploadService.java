package com.accusharp.hrms.service.attendance;

import com.accusharp.hrms.dto.AttendanceSummaryUploadResponse;
import com.accusharp.hrms.dto.AttendanceSummaryUploadRow;
import com.accusharp.hrms.dto.SummaryLeaveResponse;
import com.accusharp.hrms.entity.AttendanceSummaryUpload;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.MonthlyAttendanceSummary;
import com.accusharp.hrms.enums.AuditOutcome;
import com.accusharp.hrms.enums.LeaveType;
import com.accusharp.hrms.exception.BusinessRuleException;
import com.accusharp.hrms.exception.ConflictException;
import com.accusharp.hrms.exception.NotFoundException;
import com.accusharp.hrms.repository.AttendanceSummaryUploadRepository;
import com.accusharp.hrms.repository.DailyAttendanceRepository;
import com.accusharp.hrms.repository.MonthlyAttendanceSummaryRepository;
import com.accusharp.hrms.service.AuditService;
import com.accusharp.hrms.service.EmployeeService;
import com.accusharp.hrms.service.HolidayService;
import com.accusharp.hrms.service.SalaryRuleService;
import com.accusharp.hrms.service.leave.LeaveBalanceService;
import com.accusharp.hrms.service.leave.LeaveYears;
import com.accusharp.hrms.service.payroll.PayBehaviour;
import com.accusharp.hrms.service.payroll.PayBehaviourResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Attendance given as monthly totals instead of generated from punches - see
 * {@link AttendanceSummaryUpload}.
 *
 * <h2>The rules</h2>
 * <ul>
 *   <li><b>One source per employee per month.</b> A month that already has
 *       generated days is refused here; a month that has a row here is skipped
 *       by {@code AttendanceService#generate}.</li>
 *   <li><b>Leave in the row is leave taken.</b> Casual, sick and earned leave
 *       days come off the balance, and a row asking for more than the balance
 *       holds is refused. Uploading the month again moves the balance by the
 *       difference only; removing the row gives the days back.</li>
 *   <li><b>Payroll locks the row</b>, as it locks generated days. The
 *       attendance unlock reopens it; then upload again and regenerate.</li>
 *   <li><b>Absent days are worked out, not given</b> - working days less
 *       present and leave days, as generated attendance does it (see
 *       {@link #toSummary}). For a monthly salary they are the loss of pay;
 *       weekly offs and holidays are not entered at all and are paid with the
 *       month. For a per-attended-day type only present days (and
 *       paid leave, where the type says so) are paid, and overtime is measured
 *       from {@code totalHours} by payroll's usual monthly formula.</li>
 *   <li><b>Overtime on a monthly salary is given, not derived.</b> An
 *       overtime-eligible employee's row may carry {@code overtimeHours}; they
 *       are paid at the employee's hourly rate times the rule's multiplier, as
 *       generated overtime is.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AttendanceSummaryUploadService {

    private static final int DAY_SCALE = 1;
    private static final int HOUR_SCALE = 2;
    private static final BigDecimal HOURS_IN_A_DAY = BigDecimal.valueOf(24);

    private final AttendanceSummaryUploadRepository uploadRepository;
    private final DailyAttendanceRepository dailyAttendanceRepository;
    private final MonthlyAttendanceSummaryRepository monthlyAttendanceSummaryRepository;
    private final EmployeeService employeeService;
    private final LeaveBalanceService leaveBalanceService;
    private final SalaryRuleService salaryRuleService;
    private final PayBehaviourResolver payBehaviourResolver;
    private final AuditService auditService;
    private final HolidayService holidayService;

    /** Stores - or replaces - one employee's month. */
    @Transactional
    public AttendanceSummaryUploadResponse upload(AttendanceSummaryUploadRow row) {
        Employee employee = employeeService.getEntityByUserId(row.getUserId());
        String userId = employee.getUserId();
        // Somebody the caller manages: never their own month, never the admin login.
        employeeService.assertManages(userId);
        if (employee.isContractorWorker()) {
            throw new BusinessRuleException(userId + " is a contractor's worker - they are not paid here, "
                    + "so there is no monthly summary to keep for them");
        }
        YearMonth month = row.getMonth();
        String monthKey = month.toString();

        if (row.getDaysInMonth() != null && row.getDaysInMonth() != month.lengthOfMonth()) {
            throw new BusinessRuleException("daysInMonth is " + row.getDaysInMonth() + ", but " + month
                    + " has " + month.lengthOfMonth() + " days - is this sheet for another month?");
        }
        BigDecimal present = days(row.getPresentDays(), "presentDays");
        Map<LeaveType, BigDecimal> leave = new EnumMap<>(LeaveType.class);
        leave.put(LeaveType.CASUAL_LEAVE, days(row.getCasualLeaveDays(), "casualLeaveDays"));
        leave.put(LeaveType.SICK_LEAVE, days(row.getSickLeaveDays(), "sickLeaveDays"));
        leave.put(LeaveType.EARNED_LEAVE, days(row.getEarnedLeaveDays(), "earnedLeaveDays"));

        BigDecimal accounted = present.add(leave.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add));
        if (accounted.compareTo(BigDecimal.valueOf(month.lengthOfMonth())) > 0) {
            throw new BusinessRuleException("Present and leave days add up to "
                    + accounted.stripTrailingZeros().toPlainString() + ", but " + month + " has only "
                    + month.lengthOfMonth() + " days");
        }
        boolean paidPerDay = payBehaviourResolver
                .resolve(employee, salaryRuleService.getActiveRuleForCompany(employee.getCompany()))
                .isPaidPerAttendedDay();
        BigDecimal totalHours = hours(row.getTotalHours(), present, employee, paidPerDay);
        BigDecimal overtimeHours = overtimeHours(row.getOvertimeHours(), present, employee, paidPerDay);

        if (!dailyAttendanceRepository.findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(
                userId, month.atDay(1), month.atEndOfMonth()).isEmpty()) {
            throw new ConflictException("Attendance for " + userId + " for " + month + " is already generated "
                    + "day by day - a month has one source. Correct the days instead of uploading a summary");
        }

        Optional<AttendanceSummaryUpload> existing = uploadRepository.findByUserIdAndMonth(userId, monthKey);
        existing.ifPresent(this::assertNotLocked);

        // Leave moves by the difference from what this month already took, so a
        // corrected upload never charges the same day twice.
        int leaveYear = LeaveYears.leaveYearOf(month.atDay(1), LeaveYears.startMonthOf(employee));
        leave.forEach((leaveType, now) -> settle(userId, leaveYear, leaveType,
                existing.map(stored -> taken(stored, leaveType)).orElse(BigDecimal.ZERO), now));

        AttendanceSummaryUpload upload = existing.orElseGet(() -> AttendanceSummaryUpload.builder()
                .companyId(employee.getCompany() == null ? null : employee.getCompany().getId())
                .employeeId(employee.getId())
                .userId(userId)
                .month(monthKey)
                .build());
        upload.setPresentDays(present);
        upload.setCasualLeaveDays(leave.get(LeaveType.CASUAL_LEAVE));
        upload.setSickLeaveDays(leave.get(LeaveType.SICK_LEAVE));
        upload.setEarnedLeaveDays(leave.get(LeaveType.EARNED_LEAVE));
        upload.setTotalHours(totalHours);
        upload.setOvertimeHours(overtimeHours);
        upload.setRemarks(row.getRemarks());
        upload.setUploadedBy(row.getUploadedBy());
        upload.setUploadedAt(Instant.now());
        Set<LocalDate> holidays = holidaysOf(employee, month);
        upload.setAbsentDays(absentDays(upload, employee, holidays));
        upload = uploadRepository.save(upload);

        storeSummary(upload, employee, holidays);
        log.info("attendance.summary-upload userId={} month={} by={} replaced={}",
                userId, month, row.getUploadedBy(), existing.isPresent());
        auditService.record("ATTENDANCE_SUMMARY_UPLOAD", "AttendanceSummaryUpload", userId + " " + month,
                AuditOutcome.SUCCESS, "present=" + present + " absent=" + upload.getAbsentDays()
                        + " leave=" + upload.paidLeaveDays() + " hours=" + totalHours
                        + " overtimeHours=" + overtimeHours);
        return toResponse(upload, employee, holidays);
    }

    /** Takes a month's summary away and gives its leave back - so the month can be generated from punches instead. */
    @Transactional
    public void remove(String userId, YearMonth month) {
        Employee employee = employeeService.getEntityByUserId(userId);
        employeeService.assertManages(employee.getUserId());
        AttendanceSummaryUpload upload = uploadRepository.findByUserIdAndMonth(employee.getUserId(), month.toString())
                .orElseThrow(() -> NotFoundException.of("Attendance summary", employee.getUserId() + " " + month));
        assertNotLocked(upload);

        int leaveYear = LeaveYears.leaveYearOf(month.atDay(1), LeaveYears.startMonthOf(employee));
        for (LeaveType leaveType : List.of(LeaveType.CASUAL_LEAVE, LeaveType.SICK_LEAVE, LeaveType.EARNED_LEAVE)) {
            settle(upload.getUserId(), leaveYear, leaveType, taken(upload, leaveType), BigDecimal.ZERO);
        }
        monthlyAttendanceSummaryRepository.findByUserIdAndMonth(upload.getUserId(), upload.getMonth())
                .ifPresent(monthlyAttendanceSummaryRepository::delete);
        uploadRepository.delete(upload);
        auditService.record("ATTENDANCE_SUMMARY_REMOVE", "AttendanceSummaryUpload",
                upload.getUserId() + " " + month, AuditOutcome.SUCCESS, null);
    }

    /** The month's summaries of the people the caller may see. */
    @Transactional(readOnly = true)
    public List<AttendanceSummaryUploadResponse> list(YearMonth month) {
        Map<String, Employee> visible = employeeService.getReachableByUserId();
        if (visible.isEmpty()) {
            return List.of();
        }
        // The holiday calendar once per company, not once per row.
        Map<Long, Set<LocalDate>> holidaysByCompany = new HashMap<>();
        return uploadRepository.findAllByUserIdInAndMonth(visible.keySet(), month.toString()).stream()
                .sorted(Comparator.comparing(AttendanceSummaryUpload::getUserId))
                .map(upload -> {
                    Employee employee = visible.get(upload.getUserId());
                    Set<LocalDate> holidays = holidaysByCompany.computeIfAbsent(companyIdOf(employee),
                            id -> holidaysOf(employee, month));
                    return toResponse(upload, employee, holidays);
                })
                .toList();
    }

    /**
     * The paid leave in uploaded summaries, for the leave screens - one entry per
     * employee, month and leave type with days in it, newest month first.
     *
     * <p>With {@code userId}: that employee's, if the caller may see them (404
     * otherwise, as every leave read). Without: everyone the caller may see. The
     * months are those touching {@code fromDate..toDate}; a missing end is open.
     */
    @Transactional(readOnly = true)
    public List<SummaryLeaveResponse> leave(String userId, LocalDate fromDate, LocalDate toDate) {
        Map<String, Employee> people;
        if (userId != null) {
            Employee employee = employeeService.getEntityByUserId(userId);
            employeeService.assertSelfOrManages(employee.getUserId());
            people = Map.of(employee.getUserId(), employee);
        } else {
            people = employeeService.getReachableByUserId();
        }
        if (people.isEmpty()) {
            return List.of();
        }
        String from = fromDate == null ? "0000-01" : YearMonth.from(fromDate).toString();
        String to = toDate == null ? "9999-12" : YearMonth.from(toDate).toString();

        List<SummaryLeaveResponse> leave = new ArrayList<>();
        uploadRepository.findAllByUserIdInAndMonthBetween(people.keySet(), from, to).stream()
                .sorted(Comparator.comparing(AttendanceSummaryUpload::getMonth).reversed()
                        .thenComparing(AttendanceSummaryUpload::getUserId))
                .forEach(upload -> {
                    Employee employee = people.get(upload.getUserId());
                    for (LeaveType leaveType : List.of(LeaveType.CASUAL_LEAVE, LeaveType.SICK_LEAVE,
                            LeaveType.EARNED_LEAVE)) {
                        BigDecimal days = taken(upload, leaveType);
                        if (days.signum() > 0) {
                            leave.add(new SummaryLeaveResponse(upload.getUserId(), employee.getEmployeeName(),
                                    YearMonth.parse(upload.getMonth()), leaveType, days, upload.isLocked()));
                        }
                    }
                });
        return leave;
    }

    /** The uploaded month of one employee, if they have one - for payroll and the month view, which own the access check. */
    @Transactional(readOnly = true)
    public Optional<AttendanceSummaryUpload> find(String userId, YearMonth month) {
        return uploadRepository.findByUserIdAndMonth(userId, month.toString());
    }

    /** Which of these employees have an uploaded summary for the month. */
    @Transactional(readOnly = true)
    public List<String> userIdsWithSummary(List<String> userIds, YearMonth month) {
        if (userIds.isEmpty()) {
            return List.of();
        }
        return uploadRepository.findAllByUserIdInAndMonth(userIds, month.toString()).stream()
                .map(AttendanceSummaryUpload::getUserId)
                .sorted()
                .toList();
    }

    /**
     * Payroll was generated from this row: it may not change until it is unlocked.
     * The absent days it was paid on are stored with it, and the cached summary
     * the reports read is brought in step - the holiday calendar may have changed
     * since the upload.
     */
    @Transactional
    public void lock(AttendanceSummaryUpload upload, Employee employee) {
        Set<LocalDate> holidays = holidaysOf(employee, YearMonth.parse(upload.getMonth()));
        upload.setAbsentDays(absentDays(upload, employee, holidays));
        upload.setLocked(true);
        uploadRepository.save(upload);
        storeSummary(upload, employee, holidays);
    }

    /** Reopens the month's row, if there is one. Returns 1 when a locked row was reopened. */
    @Transactional
    public int unlock(String userId, YearMonth month) {
        return uploadRepository.findByUserIdAndMonth(userId, month.toString())
                .filter(AttendanceSummaryUpload::isLocked)
                .map(upload -> {
                    upload.setLocked(false);
                    uploadRepository.save(upload);
                    return 1;
                })
                .orElse(0);
    }

    /**
     * The row in the shape payroll and the reports read, worked out the way
     * generated attendance works a month out:
     * <ul>
     *   <li>working days = the days of the month the employee was on the books,
     *       less their weekly offs and the mandatory holidays - or the days the
     *       row accounts for, if somebody worked more than that;</li>
     *   <li>absent days = working days - present days - leave days;</li>
     *   <li>loss of pay = the absent days.</li>
     * </ul>
     * Nothing here was measured, so late marks and the like are zero. Worked out
     * each time rather than read from the row, because the holiday calendar and
     * the employee's weekly off can change after the upload.
     */
    @Transactional(readOnly = true)
    public MonthlyAttendanceSummary toSummary(AttendanceSummaryUpload upload, Employee employee) {
        return toSummary(upload, employee, holidaysOf(employee, YearMonth.parse(upload.getMonth())));
    }

    private MonthlyAttendanceSummary toSummary(AttendanceSummaryUpload upload, Employee employee,
                                               Set<LocalDate> holidays) {
        BigDecimal leave = upload.paidLeaveDays();
        BigDecimal zeroDays = BigDecimal.ZERO.setScale(DAY_SCALE, RoundingMode.HALF_UP);
        long workingDays = workingDays(upload, employee, holidays);
        BigDecimal absent = absentDays(upload, employee, holidays);
        return MonthlyAttendanceSummary.builder()
                .userId(upload.getUserId())
                .month(upload.getMonth())
                .workingDays(workingDays)
                .presentDays(upload.getPresentDays())
                .absentDays(absent)
                .halfDays(0)
                .leaveDays(leave)
                .holidayDays(0)
                .weekOffDays(0)
                .lateCount(0)
                .earlyExitCount(0)
                .invalidPunches(0)
                .totalHours(upload.getTotalHours() == null
                        ? BigDecimal.ZERO.setScale(HOUR_SCALE, RoundingMode.HALF_UP) : upload.getTotalHours())
                .overtimeHours(upload.getOvertimeHours() == null
                        ? BigDecimal.ZERO.setScale(HOUR_SCALE, RoundingMode.HALF_UP) : upload.getOvertimeHours())
                .lopDays(absent)
                .policyLopDays(zeroDays)
                .sandwichHolidayDays(zeroDays)
                .compOffCreditDays(zeroDays)
                .paidDayOffDays(zeroDays)
                .build();
    }

    // ---- helpers -----------------------------------------------------------

    /** Keeps the cached monthly summary - what the attendance reports list - in step with the row. */
    private void storeSummary(AttendanceSummaryUpload upload, Employee employee, Set<LocalDate> holidays) {
        MonthlyAttendanceSummary fresh = toSummary(upload, employee, holidays);
        monthlyAttendanceSummaryRepository.findByUserIdAndMonth(upload.getUserId(), upload.getMonth())
                .ifPresent(stored -> fresh.setId(stored.getId()));
        monthlyAttendanceSummaryRepository.save(fresh);
    }

    /** The company's mandatory holidays of the month. */
    private Set<LocalDate> holidaysOf(Employee employee, YearMonth month) {
        return holidayService.mandatoryHolidayDates(companyIdOf(employee), month);
    }

    private static Long companyIdOf(Employee employee) {
        return employee == null || employee.getCompany() == null ? null : employee.getCompany().getId();
    }

    /**
     * Days the employee was expected to work in the month: each day they were on
     * the books (from joining to relieving) that is neither their weekly off nor
     * a mandatory holiday - what a roster with those weekly offs would hold. Never
     * less than the days the row itself accounts for: someone who worked a weekly
     * off has that many working days.
     */
    private long workingDays(AttendanceSummaryUpload upload, Employee employee, Set<LocalDate> holidays) {
        YearMonth month = YearMonth.parse(upload.getMonth());
        LocalDate from = month.atDay(1);
        LocalDate to = month.atEndOfMonth();
        if (employee != null && employee.getJoiningDate() != null && employee.getJoiningDate().isAfter(from)) {
            from = employee.getJoiningDate();
        }
        if (employee != null && employee.getRelievingDate() != null && employee.getRelievingDate().isBefore(to)) {
            to = employee.getRelievingDate();
        }
        long expected = from.isAfter(to) ? 0 : from.datesUntil(to.plusDays(1))
                .filter(date -> employee == null || !employee.isWeekOffOn(date))
                .filter(date -> !holidays.contains(date))
                .count();
        long accounted = upload.getPresentDays().add(upload.paidLeaveDays())
                .setScale(0, RoundingMode.CEILING).longValue();
        return Math.max(expected, accounted);
    }

    private BigDecimal absentDays(AttendanceSummaryUpload upload, Employee employee, Set<LocalDate> holidays) {
        return BigDecimal.valueOf(workingDays(upload, employee, holidays))
                .subtract(upload.getPresentDays())
                .subtract(upload.paidLeaveDays())
                .max(BigDecimal.ZERO)
                .setScale(DAY_SCALE, RoundingMode.HALF_UP);
    }

    private void settle(String userId, int leaveYear, LeaveType leaveType, BigDecimal before, BigDecimal now) {
        int change = now.compareTo(before);
        if (change > 0) {
            leaveBalanceService.consume(userId, leaveYear, leaveType, now.subtract(before));
        } else if (change < 0) {
            leaveBalanceService.restore(userId, leaveYear, leaveType, before.subtract(now));
        }
    }

    private static BigDecimal taken(AttendanceSummaryUpload upload, LeaveType leaveType) {
        return switch (leaveType) {
            case CASUAL_LEAVE -> upload.getCasualLeaveDays();
            case SICK_LEAVE -> upload.getSickLeaveDays();
            case EARNED_LEAVE -> upload.getEarnedLeaveDays();
            case LEAVE_WITHOUT_PAY -> BigDecimal.ZERO;
        };
    }

    private void assertNotLocked(AttendanceSummaryUpload upload) {
        if (upload.isLocked()) {
            throw new BusinessRuleException("The attendance summary of " + upload.getUserId() + " for "
                    + upload.getMonth() + " is locked by payroll - unlock the month, change it, then regenerate payroll");
        }
    }

    /** A day count: zero when left out, never negative, in half-day steps. */
    private static BigDecimal days(BigDecimal value, String field) {
        if (value == null) {
            return BigDecimal.ZERO.setScale(DAY_SCALE, RoundingMode.HALF_UP);
        }
        if (value.signum() < 0) {
            throw new BusinessRuleException(field + " cannot be negative");
        }
        if (value.multiply(BigDecimal.valueOf(2)).stripTrailingZeros().scale() > 0) {
            throw new BusinessRuleException(field + " must be in half-day steps (for example 24 or 24.5), got "
                    + value.toPlainString());
        }
        return value.setScale(DAY_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * Hours are what a per-attended-day worker's overtime is measured from, so
     * such a row must carry them. For everyone else they are kept if given.
     */
    private BigDecimal hours(BigDecimal value, BigDecimal presentDays, Employee employee, boolean paidPerDay) {
        if (value == null) {
            if (paidPerDay) {
                throw new BusinessRuleException("totalHours is required for " + employee.getUserId()
                        + " - a day-wise employee's overtime is worked out from the hours");
            }
            return null;
        }
        if (value.signum() < 0) {
            throw new BusinessRuleException("totalHours cannot be negative");
        }
        if (value.compareTo(presentDays.multiply(HOURS_IN_A_DAY)) > 0) {
            throw new BusinessRuleException("totalHours " + value.toPlainString() + " is more than 24 hours a day for "
                    + presentDays.stripTrailingZeros().toPlainString() + " present day(s)");
        }
        return value.setScale(HOUR_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * Overtime given outright, for a monthly salary. Accepted only where payroll
     * will pay exactly these hours: the employee is overtime-eligible, and is not
     * a per-attended-day type (whose overtime payroll derives from totalHours and
     * would ignore this figure). Refused rather than stored and silently unpaid.
     */
    private BigDecimal overtimeHours(BigDecimal value, BigDecimal presentDays, Employee employee,
                                     boolean paidPerDay) {
        if (value == null || value.signum() == 0) {
            return null;
        }
        if (value.signum() < 0) {
            throw new BusinessRuleException("overtimeHours cannot be negative");
        }
        if (paidPerDay) {
            throw new BusinessRuleException("overtimeHours is not used for " + employee.getUserId()
                    + " - a day-wise employee's overtime is worked out from totalHours. Leave the column empty");
        }
        if (!employee.isOvertimeEligible()) {
            throw new BusinessRuleException(employee.getUserId() + " is not overtime-eligible, so "
                    + value.toPlainString() + " overtime hours would not be paid. Mark the employee "
                    + "overtime-eligible first, or leave the column empty");
        }
        if (value.compareTo(presentDays.multiply(HOURS_IN_A_DAY)) > 0) {
            throw new BusinessRuleException("overtimeHours " + value.toPlainString()
                    + " is more than 24 hours a day for "
                    + presentDays.stripTrailingZeros().toPlainString() + " present day(s)");
        }
        return value.setScale(HOUR_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * What this employee's pay is measured against, for display: the type's
     * per-attended-day base, or the days of the month. A fixed-monthly work
     * policy is not looked at here - such a population keeps no attendance to
     * upload.
     */
    private int payBaseDays(Employee employee, YearMonth month) {
        if (employee == null) {
            return month.lengthOfMonth();
        }
        PayBehaviour behaviour = payBehaviourResolver.resolve(employee,
                salaryRuleService.getActiveRuleForCompany(employee.getCompany()));
        return behaviour.isPaidPerAttendedDay() && behaviour.payableDaysCap() != null
                ? behaviour.payableDaysCap() : month.lengthOfMonth();
    }

    private AttendanceSummaryUploadResponse toResponse(AttendanceSummaryUpload upload, Employee employee,
                                                       Set<LocalDate> holidays) {
        YearMonth month = YearMonth.parse(upload.getMonth());
        return new AttendanceSummaryUploadResponse(upload.getUserId(),
                employee == null ? null : employee.getEmployeeName(), month,
                month.lengthOfMonth(), payBaseDays(employee, month), workingDays(upload, employee, holidays),
                upload.getPresentDays(), absentDays(upload, employee, holidays), upload.getCasualLeaveDays(),
                upload.getSickLeaveDays(), upload.getEarnedLeaveDays(), upload.getTotalHours(),
                upload.getOvertimeHours(),
                upload.getRemarks(), upload.isLocked(), upload.getUploadedBy(), upload.getUploadedAt());
    }
}
