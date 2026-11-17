package com.accusharp.hrms;

import com.accusharp.hrms.dto.AttendanceGenerationRequest;
import com.accusharp.hrms.dto.AttendanceSummaryUploadRow;
import com.accusharp.hrms.dto.PayrollRequest;
import com.accusharp.hrms.entity.DeviceLog;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.Holiday;
import com.accusharp.hrms.entity.LeaveRequest;
import com.accusharp.hrms.entity.MonthlyAttendanceSummary;
import com.accusharp.hrms.entity.Payroll;
import com.accusharp.hrms.entity.Shift;
import com.accusharp.hrms.entity.ShiftSchedule;
import com.accusharp.hrms.enums.EmployeeStatus;
import com.accusharp.hrms.enums.LeaveDuration;
import com.accusharp.hrms.enums.LeaveOrigin;
import com.accusharp.hrms.enums.LeaveStatus;
import com.accusharp.hrms.enums.LeaveType;
import com.accusharp.hrms.enums.RecordStatus;
import com.accusharp.hrms.enums.Role;
import com.accusharp.hrms.repository.AttendancePolicyApplicationRepository;
import com.accusharp.hrms.repository.AttendanceSummaryUploadRepository;
import com.accusharp.hrms.repository.DailyAttendanceRepository;
import com.accusharp.hrms.repository.DeviceLogRepository;
import com.accusharp.hrms.repository.EmployeeRepository;
import com.accusharp.hrms.repository.HolidayRepository;
import com.accusharp.hrms.repository.LeaveBalanceRepository;
import com.accusharp.hrms.repository.LeaveCreditRepository;
import com.accusharp.hrms.repository.LeaveRequestRepository;
import com.accusharp.hrms.repository.MonthlyAttendanceSummaryRepository;
import com.accusharp.hrms.repository.PayrollRepository;
import com.accusharp.hrms.repository.ShiftRepository;
import com.accusharp.hrms.repository.ShiftScheduleRepository;
import com.accusharp.hrms.service.SalaryRuleService;
import com.accusharp.hrms.service.attendance.AttendanceService;
import com.accusharp.hrms.service.attendance.AttendanceSummaryUploadService;
import com.accusharp.hrms.service.calculation.SalaryCalculationService;
import com.accusharp.hrms.service.payroll.PayrollService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rule for an uploaded monthly summary: it must pay exactly what generated
 * attendance pays for the same month.
 *
 * <p>Two identical employees work the same October 2026 - Sundays off, Friday the 2nd a
 * mandatory holiday, three days of approved sick leave, two days absent, the rest worked. One has it
 * punched, rostered and generated; the other has the totals of those same days uploaded.
 * Every figure on the two payrolls must be the same.
 */
@SpringBootTest
class UploadedSummaryMatchesGeneratedTest {

    private static final YearMonth OCT = YearMonth.of(2026, 10);
    private static final String HR = "MATCH-HR";
    private static final Set<Integer> SICK_DAYS = Set.of(13, 14, 15);
    /** Rostered, not worked, no leave - plain absence. */
    private static final Set<Integer> ABSENT_DAYS = Set.of(20, 21);

    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private ShiftRepository shiftRepository;
    @Autowired private ShiftScheduleRepository shiftScheduleRepository;
    @Autowired private DeviceLogRepository deviceLogRepository;
    @Autowired private DailyAttendanceRepository dailyAttendanceRepository;
    @Autowired private AttendancePolicyApplicationRepository policyApplicationRepository;
    @Autowired private MonthlyAttendanceSummaryRepository summaryRepository;
    @Autowired private AttendanceSummaryUploadRepository uploadRepository;
    @Autowired private HolidayRepository holidayRepository;
    @Autowired private LeaveRequestRepository leaveRequestRepository;
    @Autowired private LeaveBalanceRepository leaveBalanceRepository;
    @Autowired private LeaveCreditRepository leaveCreditRepository;
    @Autowired private PayrollRepository payrollRepository;
    @Autowired private SalaryRuleService salaryRuleService;
    @Autowired private SalaryCalculationService salaryCalculationService;
    @Autowired private AttendanceService attendanceService;
    @Autowired private AttendanceSummaryUploadService uploadService;
    @Autowired private PayrollService payrollService;

    private long punchId = 50_000;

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
        deviceLogRepository.deleteAll();
        shiftScheduleRepository.deleteAll();
        holidayRepository.deleteAll();
        employeeRepository.deleteAll();
        shiftRepository.deleteAll();
        save(HR, Role.HR, EmployeeStatus.PERMANENT, "50000");
        holidayRepository.save(Holiday.builder().holidayName("Gandhi Jayanti")
                .holidayDate(OCT.atDay(2)).optionalHoliday(false).build());
    }

    @Test
    @DisplayName("day-wise: generated attendance and the uploaded totals of the same month give the same payroll")
    void dayWisePayrollIsTheSameEitherWay() {
        assertSamePayroll(EmployeeStatus.DAY_WISE, "65165");
    }

    @Test
    @DisplayName("permanent: generated attendance and the uploaded totals of the same month give the same payroll")
    void permanentPayrollIsTheSameEitherWay() {
        assertSamePayroll(EmployeeStatus.PERMANENT, "30000");
    }

    private void assertSamePayroll(EmployeeStatus status, String gross) {
        save("MATCH-GEN", Role.EMPLOYEE, status, gross);
        save("MATCH-UP", Role.EMPLOYEE, status, gross);

        // ---- the generated month ----
        Shift shift = shiftRepository.save(Shift.builder()
                .shiftCode("MATCH").shiftName("Day")
                .startTime(LocalTime.of(6, 0)).endTime(LocalTime.of(14, 0))
                .workingHours(8).breakMinutes(0).graceMinutes(15).overtimeWindowMinutes(480).build());
        int worked = 0;
        for (int day = 1; day <= OCT.lengthOfMonth(); day++) {
            LocalDate date = OCT.atDay(day);
            boolean sunday = date.getDayOfWeek() == DayOfWeek.SUNDAY;
            shiftScheduleRepository.save(ShiftSchedule.builder()
                    .userId("MATCH-GEN").shiftDate(date).shift(shift).weekOff(sunday).build());
            if (sunday || day == 2 || SICK_DAYS.contains(day) || ABSENT_DAYS.contains(day)) {
                continue;
            }
            worked++;
            // 06:00 to 16:15 is 10.25 hours; one longer day to 17:45.
            LocalTime out = worked == 1 ? LocalTime.of(17, 45) : LocalTime.of(16, 15);
            deviceLogRepository.saveAll(List.of(
                    DeviceLog.builder().deviceLogId(punchId++).deviceId(1L).userId("MATCH-GEN")
                            .logDate(date.atTime(6, 0)).build(),
                    DeviceLog.builder().deviceLogId(punchId++).deviceId(1L).userId("MATCH-GEN")
                            .logDate(date.atTime(out)).build()));
        }
        leaveRequestRepository.save(LeaveRequest.builder()
                .userId("MATCH-GEN").leaveType(LeaveType.SICK_LEAVE)
                .fromDate(OCT.atDay(13)).toDate(OCT.atDay(15)).duration(LeaveDuration.FULL_DAY)
                .totalDays(new BigDecimal("3.0")).status(LeaveStatus.APPROVED)
                .origin(LeaveOrigin.HR_DIRECT).approverId(HR)
                .appliedAt(Instant.now()).decidedAt(Instant.now()).build());
        AttendanceGenerationRequest generation = new AttendanceGenerationRequest();
        generation.setMonth(OCT);
        generation.setUserIds(List.of("MATCH-GEN"));
        generation.setGeneratedBy(HR);
        attendanceService.generate(generation);
        MonthlyAttendanceSummary generated = summaryRepository
                .findByUserIdAndMonth("MATCH-GEN", OCT.toString()).orElseThrow();
        Payroll fromGenerated = payrollService.generate(payrollRequest("MATCH-GEN"));

        // ---- the same month, uploaded as the totals HR would write down ----
        assertThat(worked).isEqualTo(21);
        AttendanceSummaryUploadRow row = new AttendanceSummaryUploadRow();
        row.setUserId("MATCH-UP");
        row.setMonth(OCT);
        row.setPresentDays(BigDecimal.valueOf(worked));
        row.setSickLeaveDays(new BigDecimal("3"));
        row.setTotalHours(generated.getTotalHours());
        // A monthly salary's overtime is measured day by day against the shift when
        // generated; the uploaded row has no days, so HR gives that same figure.
        // A day-wise worker's is derived from the total hours in both flows.
        if (status != EmployeeStatus.DAY_WISE) {
            row.setOvertimeHours(generated.getOvertimeHours());
        }
        row.setUploadedBy(HR);
        uploadService.upload(row);
        Payroll fromUploaded = payrollService.generate(payrollRequest("MATCH-UP"));

        assertThat(generated.getPresentDays()).as("the generated month is the month described")
                .isEqualByComparingTo("21");
        assertThat(generated.getAbsentDays()).isEqualByComparingTo("2");
        assertThat(figures(fromUploaded)).isEqualTo(figures(fromGenerated));
    }

    /** Every figure that decides what is paid, in one comparable line. */
    private static String figures(Payroll payroll) {
        return String.join("\n",
                "workingDays=" + payroll.getWorkingDays(),
                "presentDays=" + plain(payroll.getPresentDays()),
                "paidLeaveDays=" + plain(payroll.getPaidLeaveDays()),
                "lopDays=" + plain(payroll.getLopDays()),
                "payableDays=" + plain(payroll.getPayableDays()),
                "totalHours=" + plain(payroll.getTotalHours()),
                "overtimeHours=" + plain(payroll.getOvertimeHours()),
                "otAllowance=" + plain(payroll.getOtAllowance()),
                "earnBasicDA=" + plain(payroll.getEarnBasicDA()),
                "earnHra=" + plain(payroll.getEarnHra()),
                "earnConveyance=" + plain(payroll.getEarnConveyance()),
                "earnEducation=" + plain(payroll.getEarnEducation()),
                "earnMedical=" + plain(payroll.getEarnMedical()),
                "earnOther=" + plain(payroll.getEarnOther()),
                "pf=" + plain(payroll.getPf()),
                "esic=" + plain(payroll.getEsic()),
                "professionalTax=" + plain(payroll.getProfessionalTax()),
                "netSalary=" + plain(payroll.getNetSalary()));
    }

    private static String plain(BigDecimal value) {
        return value == null ? "null" : value.stripTrailingZeros().toPlainString();
    }

    private PayrollRequest payrollRequest(String userId) {
        PayrollRequest request = new PayrollRequest();
        request.setEmployeeId(userId);
        request.setMonth(OCT.getMonthValue());
        request.setYear(OCT.getYear());
        request.setGeneratedBy(HR);
        return request;
    }

    private void save(String userId, Role role, EmployeeStatus status, String gross) {
        Employee employee = Employee.builder()
                .userId(userId).employeeCode("CODE-" + userId).employeeName("Test " + userId)
                .status(status).recordStatus(RecordStatus.ACTIVE).role(role)
                .joiningDate(LocalDate.of(2022, 1, 1))
                .grossSalary(new BigDecimal(gross)).pfBasic(new BigDecimal("15000"))
                .medicalAllowance(new BigDecimal("1250")).otherAllowance(BigDecimal.ZERO)
                .overtimeEligible(true)
                .build();
        salaryCalculationService.applyCalculatedFields(employee, salaryRuleService.getActiveRule());
        employeeRepository.save(employee);
    }
}
