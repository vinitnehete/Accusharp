package com.accusharp.hrms;

import com.accusharp.hrms.dto.AttendanceGenerationRequest;
import com.accusharp.hrms.dto.EmployeeResponse;
import com.accusharp.hrms.entity.Department;
import com.accusharp.hrms.entity.Designation;
import com.accusharp.hrms.entity.DeviceLog;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.LeaveRequest;
import com.accusharp.hrms.entity.MonthlyAttendanceSummary;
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
import com.accusharp.hrms.repository.DailyAttendanceRepository;
import com.accusharp.hrms.repository.DepartmentRepository;
import com.accusharp.hrms.repository.DesignationRepository;
import com.accusharp.hrms.repository.DeviceLogRepository;
import com.accusharp.hrms.repository.EmployeeRepository;
import com.accusharp.hrms.repository.LeaveRequestRepository;
import com.accusharp.hrms.repository.MonthlyAttendanceSummaryRepository;
import com.accusharp.hrms.repository.PayrollRepository;
import com.accusharp.hrms.repository.ShiftRepository;
import com.accusharp.hrms.repository.ShiftScheduleRepository;
import com.accusharp.hrms.service.EmployeeService;
import com.accusharp.hrms.service.SalaryRuleService;
import com.accusharp.hrms.service.attendance.AttendanceService;
import com.accusharp.hrms.service.calculation.SalaryCalculationService;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How many SQL statements the busiest reads cost. TECHNICAL_AUDIT.md R-08 and R-09: the
 * number must not grow with the number of departments, designations or supervisors in a
 * list, and rebuilding a month's summary must not read the same rows twice.
 *
 * <p>Each test also checks the answer itself, so a cheaper query that returned something
 * different would fail here too.
 */
@SpringBootTest(properties = {
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=WARN"
})
class QueryCountPerformanceTest {

    private static final YearMonth MONTH = YearMonth.of(2026, 9);
    private static final int PEOPLE = 20;

    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private DepartmentRepository departmentRepository;
    @Autowired private DesignationRepository designationRepository;
    @Autowired private ShiftRepository shiftRepository;
    @Autowired private ShiftScheduleRepository shiftScheduleRepository;
    @Autowired private DeviceLogRepository deviceLogRepository;
    @Autowired private DailyAttendanceRepository dailyAttendanceRepository;
    @Autowired private AttendancePolicyApplicationRepository policyApplicationRepository;
    @Autowired private MonthlyAttendanceSummaryRepository monthlyAttendanceSummaryRepository;
    @Autowired private PayrollRepository payrollRepository;
    @Autowired private LeaveRequestRepository leaveRequestRepository;
    @Autowired private SalaryRuleService salaryRuleService;
    @Autowired private SalaryCalculationService salaryCalculationService;
    @Autowired private EmployeeService employeeService;
    @Autowired private AttendanceService attendanceService;

    @BeforeEach
    void setUp() {
        payrollRepository.deleteAll();
        policyApplicationRepository.deleteAll();
        dailyAttendanceRepository.deleteAll();
        monthlyAttendanceSummaryRepository.deleteAll();
        leaveRequestRepository.deleteAll();
        deviceLogRepository.deleteAll();
        shiftScheduleRepository.deleteAll();
        employeeRepository.findAll().forEach(employee -> {
            employee.setSupervisor(null);
            employeeRepository.save(employee);
        });
        employeeRepository.deleteAll();
        departmentRepository.deleteAll();
        designationRepository.deleteAll();
        shiftRepository.deleteAll();
    }

    @Test
    @DisplayName("the employee list costs the same few statements however many departments, designations and supervisors it spans")
    void employeeListDoesNotLoadMastersOneByOne() {
        // Every employee in a department and designation of their own, each
        // reporting to the one before - the worst case for row-by-row loading.
        Employee previous = null;
        for (int i = 0; i < PEOPLE; i++) {
            Department department = departmentRepository.save(Department.builder()
                    .departmentCode("QC-D" + i).departmentName("Department " + i).build());
            Designation designation = designationRepository.save(Designation.builder()
                    .designationCode("QC-G" + i).designationName("Designation " + i).build());
            Employee employee = newEmployee("QC-E" + String.format("%02d", i));
            employee.setDepartment(department);
            employee.setDesignation(designation);
            employee.setSupervisor(previous);
            previous = employeeRepository.save(employee);
        }

        Statistics statistics = statistics();
        List<EmployeeResponse> listed = employeeService.getVisible();
        long statements = statistics.getPrepareStatementCount();

        assertThat(listed).hasSize(PEOPLE);
        EmployeeResponse last = listed.stream()
                .filter(row -> row.userId().equals("QC-E19")).findFirst().orElseThrow();
        assertThat(last.departmentName()).isEqualTo("Department 19");
        assertThat(last.designationName()).isEqualTo("Designation 19");
        assertThat(last.supervisorUserId()).isEqualTo("QC-E18");
        assertThat(last.supervisorName()).isEqualTo("Test QC-E18");

        // One for the employees, one each for departments and designations, and
        // the supervisors are the same rows already loaded.
        assertThat(statements).as("statements for a %d-row employee list", PEOPLE).isLessThanOrEqualTo(5);
    }

    @Test
    @DisplayName("rebuilding the month's summaries costs the same few statements for 20 employees as for 2, and gives the same summary")
    void summaryRebuildDoesNotRepeatItsReads() {
        Shift general = shiftRepository.save(Shift.builder()
                .shiftCode("QC-GEN").shiftName("General")
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0))
                .workingHours(8).breakMinutes(60).graceMinutes(15)
                .overtimeWindowMinutes(240).build());
        List<String> userIds = new ArrayList<>();
        long punchId = 70_000;
        for (int i = 0; i < PEOPLE; i++) {
            String userId = "QC-A" + String.format("%02d", i);
            userIds.add(userId);
            employeeRepository.save(newEmployee(userId));
            // Rostered the first five days, present on the first three.
            for (int day = 1; day <= 5; day++) {
                LocalDate date = MONTH.atDay(day);
                shiftScheduleRepository.save(ShiftSchedule.builder()
                        .userId(userId).shiftDate(date).shift(general).weekOff(false).build());
                if (day <= 3) {
                    deviceLogRepository.saveAll(List.of(
                            DeviceLog.builder().deviceLogId(punchId++).deviceId(1L).userId(userId)
                                    .logDate(date.atTime(9, 0)).build(),
                            DeviceLog.builder().deviceLogId(punchId++).deviceId(1L).userId(userId)
                                    .logDate(date.atTime(18, 0)).build()));
                }
            }
        }
        AttendanceGenerationRequest request = new AttendanceGenerationRequest();
        request.setMonth(MONTH);
        request.setUserIds(userIds);
        Employee hr = newEmployee("QC-HR");
        hr.setRole(Role.HR);
        employeeRepository.save(hr);
        request.setGeneratedBy("QC-HR");
        attendanceService.generate(request);

        Map<String, String> figuresAtGeneration = new HashMap<>();
        monthlyAttendanceSummaryRepository.findAll()
                .forEach(summary -> figuresAtGeneration.put(summary.getUserId(), figures(summary)));

        List<Employee> employees = employeeRepository.findAll().stream()
                .filter(employee -> employee.getRole() == Role.EMPLOYEE).toList();
        Statistics statistics = statistics();
        List<MonthlyAttendanceSummary> summaries = attendanceService.syncSummaries(MONTH, employees);
        long statements = statistics.getPrepareStatementCount();

        // The summaries generation stored a moment ago are the ground truth: a
        // rebuild over unchanged days must give the same figures.
        assertThat(summaries).hasSize(PEOPLE);
        for (MonthlyAttendanceSummary summary : summaries) {
            String generated = figuresAtGeneration.get(summary.getUserId());
            assertThat(figures(summary)).as(summary.getUserId()).isEqualTo(generated);
            assertThat(summary.getPresentDays()).as(summary.getUserId() + " present days")
                    .isEqualByComparingTo("3.0");
        }

        // One read each for the days, the leave, the policy rows, the stored
        // summaries, the stored outcomes and the company's rules - whatever the
        // head count. Nothing changed, so nothing is written.
        assertThat(statements).as("statements to rebuild %d summaries", PEOPLE).isLessThanOrEqualTo(8);
    }

    @Test
    @DisplayName("a leave approved after generation shows in the next resync, exactly as one employee's own rebuild computes it")
    void resyncPicksUpLeaveApprovedAfterGeneration() {
        Shift general = shiftRepository.save(Shift.builder()
                .shiftCode("QC-GEN2").shiftName("General")
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0))
                .workingHours(8).breakMinutes(60).graceMinutes(15)
                .overtimeWindowMinutes(240).build());
        Employee hr = newEmployee("QC-HR");
        hr.setRole(Role.HR);
        employeeRepository.save(hr);
        long punchId = 80_000;
        for (String userId : List.of("QC-L01", "QC-L02")) {
            employeeRepository.save(newEmployee(userId));
            for (int day = 1; day <= 5; day++) {
                LocalDate date = MONTH.atDay(day);
                shiftScheduleRepository.save(ShiftSchedule.builder()
                        .userId(userId).shiftDate(date).shift(general).weekOff(false).build());
                if (day <= 3) {
                    deviceLogRepository.saveAll(List.of(
                            DeviceLog.builder().deviceLogId(punchId++).deviceId(1L).userId(userId)
                                    .logDate(date.atTime(9, 0)).build(),
                            DeviceLog.builder().deviceLogId(punchId++).deviceId(1L).userId(userId)
                                    .logDate(date.atTime(18, 0)).build()));
                }
            }
        }
        AttendanceGenerationRequest request = new AttendanceGenerationRequest();
        request.setMonth(MONTH);
        request.setUserIds(List.of("QC-L01", "QC-L02"));
        request.setGeneratedBy("QC-HR");
        attendanceService.generate(request);

        // After generation: QC-L01 gets paid leave for the 4th, and an unrelated
        // leave next month that must not leak into September.
        leaveRequestRepository.save(approvedLeave("QC-L01", MONTH.atDay(4), MONTH.atDay(4)));
        leaveRequestRepository.save(approvedLeave("QC-L01", MONTH.plusMonths(1).atDay(2), MONTH.plusMonths(1).atDay(3)));

        List<Employee> employees = employeeRepository.findAll().stream()
                .filter(employee -> employee.getRole() == Role.EMPLOYEE).toList();
        attendanceService.syncSummaries(MONTH, employees);

        MonthlyAttendanceSummary withLeave = monthlyAttendanceSummaryRepository
                .findByUserIdAndMonth("QC-L01", MONTH.toString()).orElseThrow();
        MonthlyAttendanceSummary without = monthlyAttendanceSummaryRepository
                .findByUserIdAndMonth("QC-L02", MONTH.toString()).orElseThrow();
        // Both worked the same three days. The leave turns one of QC-L01's
        // absences into paid leave: one absence less, one day of LOP less.
        assertThat(without.getLeaveDays()).isEqualByComparingTo("0.0");
        assertThat(withLeave.getLeaveDays()).isEqualByComparingTo("1.0");
        assertThat(withLeave.getAbsentDays())
                .isEqualByComparingTo(without.getAbsentDays().subtract(BigDecimal.ONE));
        assertThat(withLeave.getLopDays())
                .isEqualByComparingTo(without.getLopDays().subtract(BigDecimal.ONE));
        assertThat(withLeave.getPresentDays()).isEqualByComparingTo(without.getPresentDays());

        // ...and it is what the single-employee path computes from the same rows.
        for (MonthlyAttendanceSummary summary : List.of(withLeave, without)) {
            var single = attendanceService.getMonthlyAttendance(summary.getUserId(), MONTH);
            assertThat(summary.getLopDays()).isEqualByComparingTo(single.lopDays());
            assertThat(summary.getLeaveDays()).isEqualByComparingTo(single.leaveDays());
            assertThat(summary.getAbsentDays()).isEqualByComparingTo(single.absentDays());
            assertThat(summary.getPresentDays()).isEqualByComparingTo(single.presentDays());
        }
    }

    private static LeaveRequest approvedLeave(String userId, LocalDate from, LocalDate to) {
        return LeaveRequest.builder()
                .userId(userId).leaveType(LeaveType.CASUAL_LEAVE)
                .fromDate(from).toDate(to).duration(LeaveDuration.FULL_DAY)
                .totalDays(BigDecimal.valueOf(from.datesUntil(to.plusDays(1)).count()))
                .status(LeaveStatus.APPROVED).origin(LeaveOrigin.HR_DIRECT).approverId("QC-HR")
                .appliedAt(Instant.now()).decidedAt(Instant.now()).build();
    }

    private static String figures(MonthlyAttendanceSummary summary) {
        return "working=" + summary.getWorkingDays() + " present=" + summary.getPresentDays()
                + " absent=" + summary.getAbsentDays() + " leave=" + summary.getLeaveDays()
                + " lop=" + summary.getLopDays() + " late=" + summary.getLateCount()
                + " hours=" + summary.getTotalHours() + " overtime=" + summary.getOvertimeHours();
    }

    private Statistics statistics() {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        return statistics;
    }

    private Employee newEmployee(String userId) {
        Employee employee = Employee.builder()
                .userId(userId).employeeCode("CODE-" + userId).employeeName("Test " + userId)
                .status(EmployeeStatus.PERMANENT).recordStatus(RecordStatus.ACTIVE).role(Role.EMPLOYEE)
                .joiningDate(LocalDate.of(2022, 1, 1))
                .grossSalary(new BigDecimal("26000")).pfBasic(new BigDecimal("9000"))
                .medicalAllowance(new BigDecimal("1250")).otherAllowance(BigDecimal.ZERO)
                .overtimeEligible(false).build();
        salaryCalculationService.applyCalculatedFields(employee, salaryRuleService.getActiveRule());
        return employee;
    }
}
