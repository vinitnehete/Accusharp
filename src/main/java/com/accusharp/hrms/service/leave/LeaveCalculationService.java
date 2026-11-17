package com.accusharp.hrms.service.leave;

import com.accusharp.hrms.entity.LeaveRequest;
import com.accusharp.hrms.enums.LeaveDuration;
import com.accusharp.hrms.enums.LeaveStatus;
import com.accusharp.hrms.enums.LeaveType;
import com.accusharp.hrms.repository.LeaveRequestRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Converts leave requests into the day counts payroll and attendance need.
 * A half day is worth 0.5 and is only ever valid on a single-day request, so
 * multi-day ranges always count whole days.
 */
@Service
@RequiredArgsConstructor
public class LeaveCalculationService {

    private static final int SCALE = 1;
    private static final BigDecimal HALF = new BigDecimal("0.5");

    private final LeaveRequestRepository leaveRequestRepository;

    /** Days a request is worth, half days included. */
    public BigDecimal countDays(LocalDate fromDate, LocalDate toDate, LeaveDuration duration) {
        long days = fromDate.datesUntil(toDate.plusDays(1)).count();
        if (duration != LeaveDuration.FULL_DAY) {
            return HALF.setScale(SCALE, RoundingMode.HALF_UP);
        }
        return BigDecimal.valueOf(days).setScale(SCALE, RoundingMode.HALF_UP);
    }

    /**
     * Each date in the month that falls inside an approved leave, mapped to how
     * much of that day is leave (1.0 or 0.5) and the type taken.
     */
    @Transactional(readOnly = true)
    public Map<LocalDate, LeaveDay> approvedLeaveDaysInMonth(String userId, YearMonth month) {
        return approvedLeaveDaysBetween(userId, month.atDay(1), month.atEndOfMonth());
    }

    /**
     * The same mapping over an arbitrary window. A range that crosses a month
     * boundary must not lose the leave on the far side of it.
     */
    @Transactional(readOnly = true)
    public Map<LocalDate, LeaveDay> approvedLeaveDaysBetween(String userId, LocalDate first, LocalDate last) {
        return leaveDaysOf(leaveRequestRepository
                .findAllByUserIdAndStatusInAndFromDateLessThanEqualAndToDateGreaterThanEqual(
                        userId, List.of(LeaveStatus.APPROVED), last, first), first, last);
    }

    /**
     * Every approved leave of these employees touching the window, by employee -
     * one read for a whole population. Turn one employee's list into days with
     * {@link #leaveDaysOf}.
     */
    @Transactional(readOnly = true)
    public Map<String, List<LeaveRequest>> approvedLeaveByUser(List<String> userIds,
                                                               LocalDate first, LocalDate last) {
        return leaveRequestRepository
                .findAllByUserIdInAndStatusInAndFromDateLessThanEqualAndToDateGreaterThanEqual(
                        userIds, List.of(LeaveStatus.APPROVED), last, first)
                .stream().collect(Collectors.groupingBy(LeaveRequest::getUserId));
    }

    /**
     * One employee's approved leave as days inside {@code first..last}. Requests
     * wholly outside the window are ignored, so a list read for a wider window
     * can be narrowed here.
     */
    public static Map<LocalDate, LeaveDay> leaveDaysOf(List<LeaveRequest> approved,
                                                       LocalDate first, LocalDate last) {
        Map<LocalDate, LeaveDay> byDate = new HashMap<>();
        for (LeaveRequest request : approved) {
            if (request.getFromDate().isAfter(last) || request.getToDate().isBefore(first)) {
                continue;
            }
            LocalDate start = request.getFromDate().isBefore(first) ? first : request.getFromDate();
            LocalDate end = request.getToDate().isAfter(last) ? last : request.getToDate();
            BigDecimal fraction = request.getDuration().getDayFraction();

            start.datesUntil(end.plusDays(1)).forEach(date ->
                    byDate.put(date, new LeaveDay(request.getLeaveType(), fraction,
                            request.getLeaveType().isPaid())));
        }
        return byDate;
    }

    /**
     * Batched form of {@link #approvedLeaveDaysBetween} for a single day
     * across many employees at once, keyed by userId instead of date - used
     * by {@code AttendanceService.statusesOn} (DashboardService's "who was
     * present" aggregates), which previously called the single-employee form
     * once per employee.
     */
    @Transactional(readOnly = true)
    public Map<String, LeaveDay> approvedLeaveDayOn(List<String> userIds, LocalDate date) {
        List<LeaveRequest> approved = leaveRequestRepository
                .findAllByUserIdInAndStatusInAndFromDateLessThanEqualAndToDateGreaterThanEqual(
                        userIds, List.of(LeaveStatus.APPROVED), date, date);

        Map<String, LeaveDay> byUser = new HashMap<>();
        for (LeaveRequest request : approved) {
            byUser.put(request.getUserId(), new LeaveDay(request.getLeaveType(),
                    request.getDuration().getDayFraction(), request.getLeaveType().isPaid()));
        }
        return byUser;
    }

    /**
     * Paid leave days in the month, restricted to the days the employee was
     * actually expected to work - leave on a weekly off or holiday is not
     * consumed and must never offset LOP.
     */
    public BigDecimal paidLeaveDays(Map<LocalDate, LeaveDay> leaveDays, java.util.Set<LocalDate> workingDates) {
        return leaveDays.entrySet().stream()
                .filter(entry -> entry.getValue().paid())
                .filter(entry -> workingDates.contains(entry.getKey()))
                .map(entry -> entry.getValue().fraction())
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(SCALE, RoundingMode.HALF_UP);
    }

    /** All leave days in the month, paid or not, on expected working days. */
    public BigDecimal totalLeaveDays(Map<LocalDate, LeaveDay> leaveDays, java.util.Set<LocalDate> workingDates) {
        return leaveDays.entrySet().stream()
                .filter(entry -> workingDates.contains(entry.getKey()))
                .map(entry -> entry.getValue().fraction())
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(SCALE, RoundingMode.HALF_UP);
    }

    public record LeaveDay(LeaveType leaveType, BigDecimal fraction, boolean paid) {
    }
}
