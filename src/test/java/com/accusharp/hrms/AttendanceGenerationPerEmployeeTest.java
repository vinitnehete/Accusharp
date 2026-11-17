package com.accusharp.hrms;

import com.accusharp.hrms.dto.AttendanceGenerationRequest;
import com.accusharp.hrms.dto.AttendanceGenerationResponse;
import com.accusharp.hrms.entity.DeviceLog;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.Shift;
import com.accusharp.hrms.entity.ShiftSchedule;
import com.accusharp.hrms.enums.EmployeeStatus;
import com.accusharp.hrms.enums.RecordStatus;
import com.accusharp.hrms.enums.Role;
import com.accusharp.hrms.exception.BusinessRuleException;
import com.accusharp.hrms.repository.AttendancePolicyApplicationRepository;
import com.accusharp.hrms.repository.DailyAttendanceRepository;
import com.accusharp.hrms.repository.DeviceLogRepository;
import com.accusharp.hrms.repository.EmployeeRepository;
import com.accusharp.hrms.repository.MonthlyAttendanceSummaryRepository;
import com.accusharp.hrms.repository.PayrollRepository;
import com.accusharp.hrms.repository.ShiftRepository;
import com.accusharp.hrms.repository.ShiftScheduleRepository;
import com.accusharp.hrms.service.SalaryRuleService;
import com.accusharp.hrms.service.attendance.AttendanceService;
import com.accusharp.hrms.service.calculation.SalaryCalculationService;
import com.accusharp.hrms.service.policy.MonthPolicyEvaluator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/**
 * One employee whose attendance cannot be generated must not cost everybody else theirs
 * (TECHNICAL_AUDIT R-03).
 *
 * <p>Each employee is generated and saved on their own. The one that fails is reported
 * by name in {@code failures}, with nothing of theirs half-written, and the run carries
 * on. The failure here is forced at the last step - the monthly roll-up, after that
 * employee's days were already written - which is the worst place for it.
 */
@SpringBootTest
class AttendanceGenerationPerEmployeeTest {

    private static final YearMonth MONTH = YearMonth.of(2026, 9);
    private static final String HR = "GEN-HR";

    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private ShiftRepository shiftRepository;
    @Autowired private ShiftScheduleRepository shiftScheduleRepository;
    @Autowired private DeviceLogRepository deviceLogRepository;
    @Autowired private DailyAttendanceRepository dailyAttendanceRepository;
    @Autowired private AttendancePolicyApplicationRepository policyApplicationRepository;
    @Autowired private MonthlyAttendanceSummaryRepository summaryRepository;
    @Autowired private PayrollRepository payrollRepository;
    @Autowired private SalaryRuleService salaryRuleService;
    @Autowired private SalaryCalculationService salaryCalculationService;
    @Autowired private AttendanceService attendanceService;
    @MockitoSpyBean private MonthPolicyEvaluator monthPolicyEvaluator;

    private long punchId = 60_000;

    @BeforeEach
    void setUp() {
        payrollRepository.deleteAll();
        policyApplicationRepository.deleteAll();
        dailyAttendanceRepository.deleteAll();
        summaryRepository.deleteAll();
        deviceLogRepository.deleteAll();
        shiftScheduleRepository.deleteAll();
        employeeRepository.deleteAll();
        shiftRepository.deleteAll();

        Shift general = shiftRepository.save(Shift.builder()
                .shiftCode("GEN-GEN").shiftName("General")
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0))
                .workingHours(8).breakMinutes(60).graceMinutes(15)
                .overtimeWindowMinutes(240).build());
        save(HR, Role.HR);
        for (String userId : List.of("GEN-E1", "GEN-E2", "GEN-E3")) {
            save(userId, Role.EMPLOYEE);
            // Rostered and present on the first three days of the month.
            for (int day = 1; day <= 3; day++) {
                LocalDate date = MONTH.atDay(day);
                shiftScheduleRepository.save(ShiftSchedule.builder()
                        .userId(userId).shiftDate(date).shift(general).weekOff(false).build());
                deviceLogRepository.saveAll(List.of(
                        DeviceLog.builder().deviceLogId(punchId++).deviceId(1L).userId(userId)
                                .logDate(date.atTime(9, 0)).build(),
                        DeviceLog.builder().deviceLogId(punchId++).deviceId(1L).userId(userId)
                                .logDate(date.atTime(18, 0)).build()));
            }
        }
    }

    @Test
    @DisplayName("the employee that fails is listed with nothing saved; the ones before and after are generated and saved")
    void oneFailureDoesNotStopTheRun() {
        failMonthlyRollUpOf("GEN-E2", new IllegalStateException("column xyz is null"));

        AttendanceGenerationResponse response = attendanceService.generate(request(false));

        assertThat(response.employeesProcessed()).isEqualTo(2);
        assertThat(response.failures()).hasSize(1);
        assertThat(response.failures().get(0).userId()).isEqualTo("GEN-E2");
        assertThat(response.failures().get(0).employeeName()).isEqualTo("Test GEN-E2");
        // An unexpected error is not shown to the user word for word.
        assertThat(response.failures().get(0).reason())
                .doesNotContain("xyz")
                .contains("Nothing was saved for this employee");

        for (String saved : List.of("GEN-E1", "GEN-E3")) {
            assertThat(daysOf(saved)).as(saved + " days").isEqualTo(30);
            assertThat(summaryRepository.findByUserIdAndMonth(saved, MONTH.toString()))
                    .as(saved + " summary").isPresent()
                    .get().satisfies(summary -> assertThat(summary.getPresentDays()).isEqualByComparingTo("3.0"));
        }
        // Its days were written before the failure - and taken back with it.
        assertThat(daysOf("GEN-E2")).as("GEN-E2 days").isZero();
        assertThat(summaryRepository.findByUserIdAndMonth("GEN-E2", MONTH.toString())).isEmpty();
        assertThat(response.daysGenerated()).isEqualTo(60);
    }

    @Test
    @DisplayName("a business rule's own message is passed on as the reason")
    void aBusinessRuleMessageIsShown() {
        failMonthlyRollUpOf("GEN-E3", new BusinessRuleException("Shift GEN-GEN has no working hours"));

        AttendanceGenerationResponse response = attendanceService.generate(request(false));

        assertThat(response.failures()).hasSize(1);
        assertThat(response.failures().get(0).userId()).isEqualTo("GEN-E3");
        assertThat(response.failures().get(0).reason()).isEqualTo("Shift GEN-GEN has no working hours");
        assertThat(response.employeesProcessed()).isEqualTo(2);
    }

    @Test
    @DisplayName("with no failure the answer is what it always was, with an empty failures list")
    void noFailureNoChange() {
        AttendanceGenerationResponse response = attendanceService.generate(request(false));

        assertThat(response.failures()).isEmpty();
        assertThat(response.employeesProcessed()).isEqualTo(3);
        assertThat(response.daysGenerated()).isEqualTo(90);
        assertThat(dailyAttendanceRepository.count()).isEqualTo(90);
    }

    @Test
    @DisplayName("a caller without the permission is still refused outright - that is not a per-employee failure")
    void noPermissionIsStillRefused() {
        AttendanceGenerationRequest request = request(false);
        request.setGeneratedBy("GEN-E1");

        assertThatThrownBy(() -> attendanceService.generate(request))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("ATTENDANCE_GENERATE");
        assertThat(dailyAttendanceRepository.count()).isZero();
    }

    private void failMonthlyRollUpOf(String userId, RuntimeException failure) {
        doThrow(failure).when(monthPolicyEvaluator)
                .apply(eq(userId), any(), any(), any(), any(), any(), any());
    }

    private AttendanceGenerationRequest request(boolean dryRun) {
        AttendanceGenerationRequest request = new AttendanceGenerationRequest();
        request.setMonth(MONTH);
        request.setUserIds(List.of("GEN-E1", "GEN-E2", "GEN-E3"));
        request.setGeneratedBy(HR);
        request.setDryRun(dryRun);
        return request;
    }

    private long daysOf(String userId) {
        return dailyAttendanceRepository
                .findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(
                        userId, MONTH.atDay(1), MONTH.atEndOfMonth()).size();
    }

    private void save(String userId, Role role) {
        Employee employee = Employee.builder()
                .userId(userId).employeeCode("CODE-" + userId).employeeName("Test " + userId)
                .status(EmployeeStatus.PERMANENT).recordStatus(RecordStatus.ACTIVE).role(role)
                .joiningDate(LocalDate.of(2022, 1, 1))
                .grossSalary(new BigDecimal("26000")).pfBasic(new BigDecimal("9000"))
                .medicalAllowance(new BigDecimal("1250")).otherAllowance(BigDecimal.ZERO)
                .overtimeEligible(false).build();
        salaryCalculationService.applyCalculatedFields(employee, salaryRuleService.getActiveRule());
        employeeRepository.save(employee);
    }
}
