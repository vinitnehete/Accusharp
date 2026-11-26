package com.accusharp.hrms;

import com.accusharp.hrms.dto.AttendanceGenerationRequest;
import com.accusharp.hrms.dto.EmployeeResponse;
import com.accusharp.hrms.dto.ResignationRequest;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.LeaveBalance;
import com.accusharp.hrms.entity.LeaveRequest;
import com.accusharp.hrms.entity.Shift;
import com.accusharp.hrms.entity.ShiftSchedule;
import com.accusharp.hrms.enums.EmployeeStatus;
import com.accusharp.hrms.enums.LeaveDuration;
import com.accusharp.hrms.enums.LeaveOrigin;
import com.accusharp.hrms.enums.LeaveStatus;
import com.accusharp.hrms.enums.LeaveType;
import com.accusharp.hrms.enums.RecordStatus;
import com.accusharp.hrms.enums.Role;
import com.accusharp.hrms.enums.SeparationType;
import com.accusharp.hrms.exception.BusinessRuleException;
import com.accusharp.hrms.repository.AttendancePolicyApplicationRepository;
import com.accusharp.hrms.repository.AttendanceSummaryUploadRepository;
import com.accusharp.hrms.repository.DailyAttendanceRepository;
import com.accusharp.hrms.repository.EmployeeRepository;
import com.accusharp.hrms.repository.LeaveBalanceRepository;
import com.accusharp.hrms.repository.LeaveCreditRepository;
import com.accusharp.hrms.repository.LeaveRequestRepository;
import com.accusharp.hrms.repository.MonthlyAttendanceSummaryRepository;
import com.accusharp.hrms.repository.PayrollRepository;
import com.accusharp.hrms.repository.ShiftRepository;
import com.accusharp.hrms.repository.ShiftScheduleRepository;
import com.accusharp.hrms.service.ResignationService;
import com.accusharp.hrms.service.SalaryRuleService;
import com.accusharp.hrms.service.attendance.AttendanceService;
import com.accusharp.hrms.service.calculation.SalaryCalculationService;
import com.accusharp.hrms.service.payroll.PayrollService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Recording a resignation, and what happens when it takes effect - the day after the
 * last working day. The person keeps every record they have, takes no part in anything
 * from the month after they leave, and is still paid for their final month.
 *
 * <p>The org chart: MATE-M manages MATE-S, who manages MATE-R1 and MATE-R2.
 */
@SpringBootTest
class ResignationTest {

    private static final String HR = "MATE-HR";
    private static final LocalDate TODAY = LocalDate.now();

    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private ShiftRepository shiftRepository;
    @Autowired private ShiftScheduleRepository shiftScheduleRepository;
    @Autowired private DailyAttendanceRepository dailyAttendanceRepository;
    @Autowired private AttendancePolicyApplicationRepository policyApplicationRepository;
    @Autowired private MonthlyAttendanceSummaryRepository summaryRepository;
    @Autowired private AttendanceSummaryUploadRepository uploadRepository;
    @Autowired private LeaveRequestRepository leaveRequestRepository;
    @Autowired private LeaveBalanceRepository leaveBalanceRepository;
    @Autowired private LeaveCreditRepository leaveCreditRepository;
    @Autowired private PayrollRepository payrollRepository;
    @Autowired private SalaryRuleService salaryRuleService;
    @Autowired private SalaryCalculationService salaryCalculationService;
    @Autowired private ResignationService resignationService;
    @Autowired private AttendanceService attendanceService;
    @Autowired private PayrollService payrollService;

    private Shift shift;

    @BeforeEach
    void setUp() {
        payrollRepository.deleteAll();
        uploadRepository.deleteAll();
        policyApplicationRepository.deleteAll();
        dailyAttendanceRepository.deleteAll();
        summaryRepository.deleteAll();
        leaveRequestRepository.deleteAll();
        leaveCreditRepository.deleteAll();
        leaveBalanceRepository.deleteAll();
        shiftScheduleRepository.deleteAll();
        employeeRepository.findAll().forEach(employee -> {
            employee.setSupervisor(null);
            employeeRepository.save(employee);
        });
        employeeRepository.deleteAll();
        shiftRepository.deleteAll();

        shift = shiftRepository.save(Shift.builder().shiftCode("MATE").shiftName("Day")
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0))
                .workingHours(8).breakMinutes(60).graceMinutes(15).overtimeWindowMinutes(240).build());
        save(HR, Role.HR, null);
        Employee manager = save("MATE-M", Role.SUPERVISOR, null);
        Employee supervisor = save("MATE-S", Role.SUPERVISOR, manager);
        save("MATE-R1", Role.EMPLOYEE, supervisor);
        save("MATE-R2", Role.EMPLOYEE, supervisor);
    }

    @Test
    @DisplayName("a last working day already past: resigned at once - no login, team and their waiting leave moved to the manager, later leave cancelled, later roster removed")
    void aPastLastWorkingDayTakesEffectAtOnce() {
        LocalDate lastDay = TODAY.minusDays(10);
        // MATE-R1 asked for leave and is waiting for MATE-S to endorse it.
        LeaveRequest waiting = leaveRequestRepository.save(leave("MATE-R1", TODAY.plusDays(3), LeaveStatus.PENDING, "MATE-S"));
        // MATE-S's own leave after their last day, already taken off the balance.
        leaveBalanceRepository.save(LeaveBalance.builder().userId("MATE-S").leaveYear(TODAY.plusDays(5).getYear())
                .leaveType(LeaveType.CASUAL_LEAVE).quota(new BigDecimal("12.0")).used(new BigDecimal("1.0")).build());
        LeaveRequest ownLater = leaveRequestRepository.save(leave("MATE-S", TODAY.plusDays(5), LeaveStatus.APPROVED, "MATE-M"));
        // Rostered before and after the last day.
        roster("MATE-S", lastDay);
        roster("MATE-S", lastDay.plusDays(1));
        roster("MATE-S", lastDay.plusDays(2));

        EmployeeResponse resigned = resignationService.resign(id("MATE-S"), request(lastDay, "Moving to another city"));

        assertThat(resigned.separationType()).isEqualTo(SeparationType.RESIGNED);
        assertThat(resigned.relievingDate()).isEqualTo(lastDay);
        assertThat(resigned.separationReason()).isEqualTo("Moving to another city");
        assertThat(resigned.recordStatus()).isEqualTo(RecordStatus.INACTIVE);
        Employee stored = employee("MATE-S");
        assertThat(stored.isAccountEnabled()).isFalse();

        assertThat(supervisorIdOf("MATE-R1")).isEqualTo(id("MATE-M"));
        assertThat(supervisorIdOf("MATE-R2")).isEqualTo(id("MATE-M"));
        assertThat(leaveRequestRepository.findById(waiting.getId()).orElseThrow().getSupervisorId()).isEqualTo("MATE-M");

        assertThat(leaveRequestRepository.findById(ownLater.getId()).orElseThrow().getStatus())
                .isEqualTo(LeaveStatus.CANCELLED);
        assertThat(leaveBalanceRepository.findByUserIdAndLeaveYearAndLeaveType(
                "MATE-S", TODAY.plusDays(5).getYear(), LeaveType.CASUAL_LEAVE).orElseThrow().getUsed())
                .isEqualByComparingTo("0");

        assertThat(shiftScheduleRepository.findAllByUserIdOrderByShiftDateAsc("MATE-S"))
                .extracting(ShiftSchedule::getShiftDate).containsExactly(lastDay);
    }

    @Test
    @DisplayName("a manager with no manager of their own: their team is left with no supervisor - their leave goes to HR")
    void aTopManagersTeamHasNoSupervisor() {
        resignationService.resign(id("MATE-M"), request(TODAY.minusDays(1), null));

        assertThat(employee("MATE-S").getSupervisor()).isNull();
    }

    @Test
    @DisplayName("a last working day ahead: still active and working until then, resigned automatically the day after")
    void aFutureLastWorkingDayWaitsUntilTheDayAfter() {
        LocalDate lastDay = TODAY.plusDays(20);

        EmployeeResponse noticed = resignationService.resign(id("MATE-S"), request(lastDay, "Better offer"));

        assertThat(noticed.recordStatus()).isEqualTo(RecordStatus.ACTIVE);
        assertThat(noticed.relievingDate()).isEqualTo(lastDay);
        assertThat(noticed.separationType()).isEqualTo(SeparationType.RESIGNED);
        assertThat(employee("MATE-S").isAccountEnabled()).isTrue();
        assertThat(supervisorIdOf("MATE-R1")).isEqualTo(id("MATE-S"));

        // On the last working day itself nothing changes...
        assertThat(resignationService.finalizeDueResignations(lastDay)).isZero();
        assertThat(employee("MATE-S").getRecordStatus()).isEqualTo(RecordStatus.ACTIVE);
        // ...the day after, it takes effect - once.
        assertThat(resignationService.finalizeDueResignations(lastDay.plusDays(1))).isEqualTo(1);
        assertThat(resignationService.finalizeDueResignations(lastDay.plusDays(2))).isZero();
        assertThat(employee("MATE-S").getRecordStatus()).isEqualTo(RecordStatus.INACTIVE);
        assertThat(employee("MATE-S").isAccountEnabled()).isFalse();
        assertThat(supervisorIdOf("MATE-R1")).isEqualTo(id("MATE-M"));
    }

    @Test
    @DisplayName("a resignation that has not taken effect yet can be withdrawn; one that has, cannot")
    void withdrawingBeforeItTakesEffect() {
        resignationService.resign(id("MATE-S"), request(TODAY.plusDays(20), "Better offer"));

        EmployeeResponse withdrawn = resignationService.withdrawResignation(id("MATE-S"));

        assertThat(withdrawn.separationType()).isNull();
        assertThat(withdrawn.relievingDate()).isNull();
        assertThat(withdrawn.separationReason()).isNull();
        assertThat(withdrawn.recordStatus()).isEqualTo(RecordStatus.ACTIVE);

        resignationService.resign(id("MATE-R1"), request(TODAY.minusDays(1), null));
        assertThatThrownBy(() -> resignationService.withdrawResignation(id("MATE-R1")))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("already left");
    }

    @Test
    @DisplayName("refused: resigning twice, a last working day before joining, the company admin account")
    void whatIsRefused() {
        resignationService.resign(id("MATE-R1"), request(TODAY.plusDays(5), null));
        assertThatThrownBy(() -> resignationService.resign(id("MATE-R1"), request(TODAY.plusDays(9), null)))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("already");
        assertThatThrownBy(() -> resignationService.resign(id("MATE-R2"), request(LocalDate.of(2021, 12, 31), null)))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("joining");

        Employee admin = save("MATE-ADMIN", Role.ADMIN, null);
        assertThatThrownBy(() -> resignationService.resign(admin.getId(), request(TODAY, null)))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("admin");
    }

    @Test
    @DisplayName("the month they leave they are in 'generate for everyone' - attendance and payroll; the month after, they are in nothing")
    void theFinalMonthIsStillGenerated() {
        // Left on the 10th of last month.
        YearMonth leavingMonth = YearMonth.from(TODAY).minusMonths(1);
        resignationService.resign(id("MATE-R2"), request(leavingMonth.atDay(10), null));

        assertThat(payrollService.pendingGenerationEmployeeIds(leavingMonth.getMonthValue(), leavingMonth.getYear()))
                .contains("MATE-R2");
        YearMonth after = leavingMonth.plusMonths(1);
        assertThat(payrollService.pendingGenerationEmployeeIds(after.getMonthValue(), after.getYear()))
                .doesNotContain("MATE-R2").contains("MATE-R1");

        AttendanceGenerationRequest everyone = new AttendanceGenerationRequest();
        everyone.setMonth(leavingMonth);
        everyone.setGeneratedBy(HR);
        attendanceService.generate(everyone);
        assertThat(dailyAttendanceRepository.findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(
                "MATE-R2", leavingMonth.atDay(1), leavingMonth.atEndOfMonth())).isNotEmpty();

        everyone.setMonth(after);
        attendanceService.generate(everyone);
        assertThat(dailyAttendanceRepository.findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(
                "MATE-R2", after.atDay(1), after.atEndOfMonth())).isEmpty();
    }

    // ---- fixtures ------------------------------------------------------------------

    private static ResignationRequest request(LocalDate lastWorkingDay, String reason) {
        ResignationRequest request = new ResignationRequest();
        request.setLastWorkingDay(lastWorkingDay);
        request.setReason(reason);
        return request;
    }

    private static LeaveRequest leave(String userId, LocalDate date, LeaveStatus status, String supervisorId) {
        return LeaveRequest.builder().userId(userId).leaveType(LeaveType.CASUAL_LEAVE)
                .fromDate(date).toDate(date).duration(LeaveDuration.FULL_DAY).totalDays(new BigDecimal("1.0"))
                .status(status).origin(LeaveOrigin.SELF_SERVICE).supervisorId(supervisorId)
                .appliedAt(Instant.now()).build();
    }

    private void roster(String userId, LocalDate date) {
        shiftScheduleRepository.save(ShiftSchedule.builder()
                .userId(userId).shiftDate(date).shift(shift).weekOff(false).build());
    }

    /** The supervisor's id, read without loading the supervisor's record. */
    private Long supervisorIdOf(String userId) {
        Employee supervisor = employee(userId).getSupervisor();
        return supervisor == null ? null : supervisor.getId();
    }

    private Long id(String userId) {
        return employee(userId).getId();
    }

    private Employee employee(String userId) {
        return employeeRepository.findByUserId(userId).orElseThrow();
    }

    private Employee save(String userId, Role role, Employee supervisor) {
        Employee employee = Employee.builder()
                .userId(userId).employeeCode("CODE-" + userId).employeeName("Test " + userId)
                .status(EmployeeStatus.PERMANENT).recordStatus(RecordStatus.ACTIVE).role(role)
                .supervisor(supervisor).joiningDate(LocalDate.of(2022, 1, 1))
                .grossSalary(new BigDecimal("30000")).pfBasic(new BigDecimal("9000"))
                .medicalAllowance(new BigDecimal("1250")).otherAllowance(BigDecimal.ZERO)
                .overtimeEligible(false).accountEnabled(true).accountLocked(false).failedLoginAttempts(0)
                .build();
        salaryCalculationService.applyCalculatedFields(employee, salaryRuleService.getActiveRule());
        return employeeRepository.save(employee);
    }
}
