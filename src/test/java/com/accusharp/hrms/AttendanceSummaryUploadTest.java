package com.accusharp.hrms;

import com.accusharp.hrms.dto.AttendanceGenerationRequest;
import com.accusharp.hrms.dto.AttendanceGenerationResponse;
import com.accusharp.hrms.dto.AttendanceSummaryUploadResponse;
import com.accusharp.hrms.dto.AttendanceSummaryUploadRow;
import com.accusharp.hrms.dto.PayrollRequest;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.Holiday;
import com.accusharp.hrms.entity.LeaveBalance;
import com.accusharp.hrms.entity.Payroll;
import com.accusharp.hrms.enums.EmployeeStatus;
import com.accusharp.hrms.enums.LeaveType;
import com.accusharp.hrms.enums.RecordStatus;
import com.accusharp.hrms.enums.Role;
import com.accusharp.hrms.exception.BusinessRuleException;
import com.accusharp.hrms.exception.ConflictException;
import com.accusharp.hrms.repository.AttendancePolicyApplicationRepository;
import com.accusharp.hrms.repository.AttendanceSummaryUploadRepository;
import com.accusharp.hrms.repository.DailyAttendanceRepository;
import com.accusharp.hrms.repository.EmployeeRepository;
import com.accusharp.hrms.repository.HolidayRepository;
import com.accusharp.hrms.repository.LeaveBalanceRepository;
import com.accusharp.hrms.repository.LeaveCreditRepository;
import com.accusharp.hrms.repository.MonthlyAttendanceSummaryRepository;
import com.accusharp.hrms.repository.PayrollRepository;
import com.accusharp.hrms.service.SalaryRuleService;
import com.accusharp.hrms.service.attendance.AttendanceService;
import com.accusharp.hrms.service.attendance.AttendanceSummaryUploadService;
import com.accusharp.hrms.service.calculation.SalaryCalculationService;
import com.accusharp.hrms.service.payroll.PayrollService;
import com.accusharp.hrms.service.payroll.SalarySlipService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Attendance kept by hand and given to the system as one line per employee per
 * month - "present 24, absent 2, EL 1, SL 1", or for a day-wise worker "present 20,
 * 170 hours" - and payroll run from that line instead of from generated days.
 *
 * <p>September 2026 has 30 days. A day-wise worker on 20,800 gross earns 800 a day
 * (20,800 / 26) and 100 an hour (800 / 8).
 */
@SpringBootTest
class AttendanceSummaryUploadTest {

    private static final YearMonth SEP = YearMonth.of(2026, 9);
    private static final String HR = "SUM-HR";
    private static final String STAFF = "SUM-P1";
    private static final String WORKER = "SUM-D1";
    private static final String STAFF_ON_OVERTIME = "SUM-P2";

    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private AttendanceSummaryUploadRepository uploadRepository;
    @Autowired private DailyAttendanceRepository dailyAttendanceRepository;
    @Autowired private AttendancePolicyApplicationRepository policyApplicationRepository;
    @Autowired private MonthlyAttendanceSummaryRepository summaryRepository;
    @Autowired private LeaveBalanceRepository leaveBalanceRepository;
    @Autowired private LeaveCreditRepository leaveCreditRepository;
    @Autowired private PayrollRepository payrollRepository;
    @Autowired private HolidayRepository holidayRepository;
    @Autowired private SalaryRuleService salaryRuleService;
    @Autowired private SalaryCalculationService salaryCalculationService;
    @Autowired private AttendanceSummaryUploadService uploadService;
    @Autowired private AttendanceService attendanceService;
    @Autowired private PayrollService payrollService;
    @Autowired private SalarySlipService salarySlipService;

    @BeforeEach
    void setUp() {
        payrollRepository.deleteAll();
        uploadRepository.deleteAll();
        holidayRepository.deleteAll();
        policyApplicationRepository.deleteAll();
        dailyAttendanceRepository.deleteAll();
        summaryRepository.deleteAll();
        leaveCreditRepository.deleteAll();
        leaveBalanceRepository.deleteAll();
        employeeRepository.deleteAll();

        save(HR, Role.HR, EmployeeStatus.PERMANENT, "50000", false);
        save(STAFF, Role.EMPLOYEE, EmployeeStatus.PERMANENT, "30000", false);
        save(WORKER, Role.EMPLOYEE, EmployeeStatus.DAY_WISE, "20800", true);
        save(STAFF_ON_OVERTIME, Role.EMPLOYEE, EmployeeStatus.PERMANENT, "30000", true);
        // Earned leave has no opening quota; give the staff member 5 days to take.
        leaveBalanceRepository.save(LeaveBalance.builder()
                .userId(STAFF).leaveYear(2026).leaveType(LeaveType.EARNED_LEAVE)
                .quota(new BigDecimal("5.0")).used(BigDecimal.ZERO.setScale(1)).build());
    }

    // ---- permanent staff: days ---------------------------------------------------

    @Test
    @DisplayName("permanent: present 22, EL 1, SL 1 of 26 working days - 2 absent days worked out, paid 28 of 30 days, and the leave comes off the balance")
    void permanentStaffArePaidFromTheirDays() {
        AttendanceSummaryUploadResponse stored = uploadService.upload(staffRow("22", "0", "1", "1"));

        // September 2026 has 30 days and four Sundays: 26 working days.
        assertThat(stored.daysInMonth()).isEqualTo(30);
        assertThat(stored.workingDays()).isEqualTo(26);
        assertThat(stored.absentDays()).isEqualByComparingTo("2");
        // What pay is measured against: a monthly salary, the days of the month.
        assertThat(stored.payBaseDays()).isEqualTo(30);

        assertThat(stored.userId()).isEqualTo(STAFF);
        assertThat(stored.locked()).isFalse();
        assertThat(used(STAFF, LeaveType.EARNED_LEAVE)).isEqualByComparingTo("1");
        assertThat(used(STAFF, LeaveType.SICK_LEAVE)).isEqualByComparingTo("1");

        Payroll payroll = payrollService.generate(payrollRequest(STAFF));

        assertThat(payroll.getAttendanceSource()).isEqualTo("UPLOADED_SUMMARY");
        assertThat(payroll.getWorkingDays()).isEqualTo(26);
        assertThat(payroll.getPresentDays()).isEqualByComparingTo("22");
        assertThat(payroll.getPaidLeaveDays()).isEqualByComparingTo("2");
        assertThat(payroll.getLopDays()).isEqualByComparingTo("2");
        // 30 days in the month less 2 unpaid: weekly offs and holidays are paid
        // with the month, as for anyone on a monthly salary.
        assertThat(payroll.getPayableDays()).isEqualByComparingTo("28");
        // basicDA is half of 30,000 gross: 15,000 x 28 / 30 = 14,000.
        assertThat(payroll.getEarnBasicDA()).isEqualByComparingTo("14000.00");
    }

    @Test
    @DisplayName("permanent: present all month, nothing else - paid in full, no LOP")
    void aFullMonthIsPaidInFull() {
        uploadService.upload(staffRow("26", "0", "0", "0"));

        Payroll payroll = payrollService.generate(payrollRequest(STAFF));

        assertThat(payroll.getLopDays()).isEqualByComparingTo("0");
        assertThat(payroll.getPayableDays()).isEqualByComparingTo("30");
        assertThat(payroll.getEarnBasicDA()).isEqualByComparingTo("15000.00");
    }

    // ---- permanent staff who are paid overtime: days and overtime hours ------------

    @Test
    @DisplayName("permanent, overtime-eligible: present 26 with 10 overtime hours - paid in full plus 10 hours at their hourly rate")
    void permanentStaffArePaidTheUploadedOvertimeHours() {
        AttendanceSummaryUploadRow row = staffRow("26", "0", "0", "0");
        row.setUserId(STAFF_ON_OVERTIME);
        row.setOvertimeHours(new BigDecimal("10"));
        assertThat(uploadService.upload(row).overtimeHours()).isEqualByComparingTo("10.00");

        Payroll payroll = payrollService.generate(payrollRequest(STAFF_ON_OVERTIME));

        assertThat(payroll.getPayableDays()).isEqualByComparingTo("30");
        assertThat(payroll.getOvertimeHours()).isEqualByComparingTo("10.00");
        // Overtime allowance = hours x the employee's hourly rate x the rule's multiplier (1.00).
        assertThat(payroll.getPerHour()).isPositive();
        assertThat(payroll.getOtAllowance())
                .isEqualByComparingTo(payroll.getPerHour().multiply(BigDecimal.TEN).setScale(2, RoundingMode.HALF_UP));

        // Without the column the same month pays no overtime - as before this existed.
        attendanceService.unlockMonth(STAFF_ON_OVERTIME, SEP, HR);
        row.setOvertimeHours(null);
        uploadService.upload(row);
        Payroll without = payrollService.regenerate(payrollRequest(STAFF_ON_OVERTIME));
        assertThat(without.getOvertimeHours()).isEqualByComparingTo("0.00");
        assertThat(without.getOtAllowance()).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("refused: overtime hours for someone not overtime-eligible, and for a day-wise worker whose overtime comes from total hours")
    void overtimeHoursAreRefusedWhereTheyWouldNotBePaidAsGiven() {
        AttendanceSummaryUploadRow notEligible = staffRow("26", "0", "0", "0");
        notEligible.setOvertimeHours(new BigDecimal("10"));
        assertThatThrownBy(() -> uploadService.upload(notEligible))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("overtime-eligible");

        AttendanceSummaryUploadRow dayWise = workerRow("20", "170");
        dayWise.setOvertimeHours(new BigDecimal("10"));
        assertThatThrownBy(() -> uploadService.upload(dayWise))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("totalHours");

        AttendanceSummaryUploadRow negative = staffRow("26", "0", "0", "0");
        negative.setUserId(STAFF_ON_OVERTIME);
        negative.setOvertimeHours(new BigDecimal("-1"));
        assertThatThrownBy(() -> uploadService.upload(negative))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("negative");
        assertThat(uploadRepository.count()).isZero();
    }

    // ---- day-wise workers: days and hours ----------------------------------------

    @Test
    @DisplayName("day-wise: present 20 with 170 hours - paid 20 days and 10 hours of overtime")
    void dayWiseWorkersArePaidFromDaysAndHours() {
        // A day-wise worker is paid against the 26-day base.
        assertThat(uploadService.upload(workerRow("20", "170")).payBaseDays()).isEqualTo(26);

        Payroll payroll = payrollService.generate(payrollRequest(WORKER));

        assertThat(payroll.getPresentDays()).isEqualByComparingTo("20");
        assertThat(payroll.getPayableDays()).isEqualByComparingTo("20");
        assertThat(payroll.getTotalHours()).isEqualByComparingTo("170.00");
        // 20 days x 8 hours = 160 regular hours; 170 - 160 = 10 overtime.
        assertThat(payroll.getOvertimeHours()).isEqualByComparingTo("10.00");
        assertThat(payroll.getOtAllowance()).isEqualByComparingTo("1000.00");
        // basicDA 10,400 x 20 / 26 = 8,000.
        assertThat(payroll.getEarnBasicDA()).isEqualByComparingTo("8000.00");
        assertThat(payroll.getLopDays()).isEqualByComparingTo("0");
        // The slip reads "20 / 26", not "20 / 26 working days of the calendar".
        assertThat(salarySlipService.getSlip(WORKER, 9, 2026).attendance().payBaseDays()).isEqualTo(26);
    }

    @Test
    @DisplayName("day-wise: present 28 with 230 hours - paid the 26-day cap, overtime measured from 26 days")
    void dayWiseDaysAreCappedAtTheMonthlyBase() {
        uploadService.upload(workerRow("28", "230"));

        Payroll payroll = payrollService.generate(payrollRequest(WORKER));

        assertThat(payroll.getPayableDays()).isEqualByComparingTo("26");
        // 26 x 8 = 208 regular hours; 230 - 208 = 22 overtime.
        assertThat(payroll.getOvertimeHours()).isEqualByComparingTo("22.00");
    }

    @Test
    @DisplayName("day-wise: fewer hours than the days need - no overtime, never negative")
    void fewerHoursThanDaysGivesNoOvertime() {
        uploadService.upload(workerRow("20", "150"));

        Payroll payroll = payrollService.generate(payrollRequest(WORKER));

        assertThat(payroll.getOvertimeHours()).isEqualByComparingTo("0.00");
        assertThat(payroll.getPayableDays()).isEqualByComparingTo("20");
    }

    // ---- holidays from the calendar ------------------------------------------------

    @Test
    @DisplayName("day-wise, overtime-eligible: a mandatory holiday in the month is paid as 8 overtime hours, not as a payable day")
    void dayWiseWorkersArePaidTheCalendarHoliday() {
        // Thursday 10 September 2026.
        holidayRepository.save(Holiday.builder().holidayName("Festival")
                .holidayDate(SEP.atDay(10)).optionalHoliday(false).build());
        uploadService.upload(workerRow("20", "170"));

        Payroll payroll = payrollService.generate(payrollRequest(WORKER));

        // The salary structure is the 20 days attended: basicDA 10,400 x 20 / 26 = 8,000.
        assertThat(payroll.getPayableDays()).isEqualByComparingTo("20");
        assertThat(payroll.getEarnBasicDA()).isEqualByComparingTo("8000.00");
        // Overtime: 170 - 20 x 8 = 10 worked, + 8 for the holiday = 18 hours x 100.
        assertThat(payroll.getPresentDays()).isEqualByComparingTo("20");
        assertThat(payroll.getOvertimeHours()).isEqualByComparingTo("18.00");
        assertThat(payroll.getOtAllowance()).isEqualByComparingTo("1800.00");
    }

    @Test
    @DisplayName("day-wise: not paid for an optional holiday, or one on their own weekly off, or beyond the 26-day base")
    void holidaysThatDoNotAddADay() {
        // The worker's weekly off is set to Sunday; 6 September is a Sunday; the 17th is optional.
        Employee worker = employeeRepository.findByUserId(WORKER).orElseThrow();
        worker.setWeekOffDays(Set.of(DayOfWeek.SUNDAY));
        employeeRepository.save(worker);
        holidayRepository.save(Holiday.builder().holidayName("On a Sunday")
                .holidayDate(SEP.atDay(6)).optionalHoliday(false).build());
        holidayRepository.save(Holiday.builder().holidayName("Optional")
                .holidayDate(SEP.atDay(17)).optionalHoliday(true).build());
        uploadService.upload(workerRow("20", "170"));
        assertThat(payrollService.generate(payrollRequest(WORKER)).getPayableDays()).isEqualByComparingTo("20");

        // Present the full base already: a real holiday cannot push pay past 26 days.
        holidayRepository.save(Holiday.builder().holidayName("Festival")
                .holidayDate(SEP.atDay(10)).optionalHoliday(false).build());
        attendanceService.unlockMonth(WORKER, SEP, HR);
        uploadService.upload(workerRow("26", "208"));
        Payroll atTheBase = payrollService.regenerate(payrollRequest(WORKER));
        assertThat(atTheBase.getPayableDays()).isEqualByComparingTo("26");
        // 208 - 26 x 8 = 0 worked, + 8 for the holiday.
        assertThat(atTheBase.getOvertimeHours()).isEqualByComparingTo("8.00");
    }

    @Test
    @DisplayName("permanent: a holiday changes nothing - the monthly salary already pays it")
    void holidayDoesNotChangeMonthlySalary() {
        holidayRepository.save(Holiday.builder().holidayName("Festival")
                .holidayDate(SEP.atDay(10)).optionalHoliday(false).build());
        // The holiday takes one working day away: 25. Present 21 + 2 leave leaves 2 absent.
        uploadService.upload(staffRow("21", "0", "1", "1"));

        Payroll payroll = payrollService.generate(payrollRequest(STAFF));

        assertThat(payroll.getWorkingDays()).isEqualTo(25);
        assertThat(payroll.getLopDays()).isEqualByComparingTo("2");
        assertThat(payroll.getPayableDays()).isEqualByComparingTo("28");
        assertThat(payroll.getEarnBasicDA()).isEqualByComparingTo("14000.00");
    }

    @Test
    @DisplayName("a holiday added after the upload is counted when payroll runs - one absent day less")
    void aHolidayAddedLaterIsCountedAtPayroll() {
        assertThat(uploadService.upload(staffRow("24", "0", "0", "0")).absentDays()).isEqualByComparingTo("2");
        holidayRepository.save(Holiday.builder().holidayName("Declared late")
                .holidayDate(SEP.atDay(10)).optionalHoliday(false).build());

        Payroll payroll = payrollService.generate(payrollRequest(STAFF));

        assertThat(payroll.getLopDays()).isEqualByComparingTo("1");
        assertThat(payroll.getPayableDays()).isEqualByComparingTo("29");
        assertThat(uploadService.list(SEP)).singleElement()
                .satisfies(row -> assertThat(row.absentDays()).isEqualByComparingTo("1"));
    }

    @Test
    @DisplayName("someone who worked on a weekly off: no absent days, and their leave is still all paid")
    void workingMoreThanTheWorkingDaysIsNotAbsence() {
        // 26 working days; present 26 (one of them a Sunday) plus 1 sick leave.
        AttendanceSummaryUploadResponse stored = uploadService.upload(staffRow("26", "0", "1", "0"));
        assertThat(stored.workingDays()).isEqualTo(27);
        assertThat(stored.absentDays()).isEqualByComparingTo("0");

        Payroll payroll = payrollService.generate(payrollRequest(STAFF));

        assertThat(payroll.getLopDays()).isEqualByComparingTo("0");
        assertThat(payroll.getPaidLeaveDays()).isEqualByComparingTo("1");
        assertThat(payroll.getPayableDays()).isEqualByComparingTo("30");
    }

    // ---- what is refused ------------------------------------------------------------

    @Test
    @DisplayName("refused: more days than the month has, half-day steps only, hours missing for a day-wise worker")
    void badFiguresAreRefused() {
        assertThatThrownBy(() -> uploadService.upload(staffRow("30", "1", "0", "0")))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("31").hasMessageContaining("30");
        AttendanceSummaryUploadRow wrongMonth = staffRow("22", "0", "0", "0");
        wrongMonth.setDaysInMonth(31);
        assertThatThrownBy(() -> uploadService.upload(wrongMonth))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("daysInMonth is 31");
        assertThatThrownBy(() -> uploadService.upload(staffRow("24.3", "0", "0", "0")))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("half");
        assertThatThrownBy(() -> uploadService.upload(workerRow("20", null)))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("totalHours");
        assertThatThrownBy(() -> uploadService.upload(workerRow("20", "800")))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("24 hours");
        assertThat(uploadRepository.count()).isZero();
    }

    @Test
    @DisplayName("refused: more leave than the balance holds - nothing is stored and no balance moves")
    void leaveBeyondTheBalanceIsRefused() {
        assertThatThrownBy(() -> uploadService.upload(staffRow("20", "0", "0", "6")))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("EARNED_LEAVE");

        assertThat(uploadRepository.count()).isZero();
        assertThat(used(STAFF, LeaveType.EARNED_LEAVE)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("refused: the month already has generated day-by-day attendance - one source per employee per month")
    void aMonthWithGeneratedDaysIsRefused() {
        AttendanceGenerationRequest generation = new AttendanceGenerationRequest();
        generation.setMonth(SEP);
        generation.setUserIds(List.of(STAFF));
        generation.setGeneratedBy(HR);
        attendanceService.generate(generation);

        assertThatThrownBy(() -> uploadService.upload(staffRow("24", "0", "0", "0")))
                .isInstanceOf(ConflictException.class).hasMessageContaining("generated");
        assertThat(uploadRepository.count()).isZero();
    }

    // ---- the other direction, corrections, and the lock ------------------------------

    @Test
    @DisplayName("generation leaves an employee with an uploaded summary alone, and says so")
    void generationSkipsUploadedEmployees() {
        uploadService.upload(staffRow("24", "0", "0", "0"));

        AttendanceGenerationRequest generation = new AttendanceGenerationRequest();
        generation.setMonth(SEP);
        generation.setUserIds(List.of(STAFF, WORKER));
        generation.setGeneratedBy(HR);
        AttendanceGenerationResponse response = attendanceService.generate(generation);

        assertThat(response.employeesWithUploadedSummary()).containsExactly(STAFF);
        assertThat(response.employeesProcessed()).isEqualTo(1);
        assertThat(dailyAttendanceRepository.findAllByUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(
                STAFF, SEP.atDay(1), SEP.atEndOfMonth())).isEmpty();
    }

    @Test
    @DisplayName("uploading the month again corrects the leave balance by the difference, never twice")
    void reuploadCorrectsTheBalanceByTheDifference() {
        uploadService.upload(staffRow("24", "0", "0", "1"));
        assertThat(used(STAFF, LeaveType.EARNED_LEAVE)).isEqualByComparingTo("1");

        uploadService.upload(staffRow("23", "0", "0", "2"));
        assertThat(used(STAFF, LeaveType.EARNED_LEAVE)).isEqualByComparingTo("2");

        uploadService.upload(staffRow("25", "0", "0", "0"));
        assertThat(used(STAFF, LeaveType.EARNED_LEAVE)).isEqualByComparingTo("0");
        assertThat(uploadRepository.count()).isEqualTo(1);

        uploadService.upload(staffRow("24", "0", "0", "1"));
        uploadService.remove(STAFF, SEP);
        assertThat(used(STAFF, LeaveType.EARNED_LEAVE)).isEqualByComparingTo("0");
        assertThat(uploadRepository.count()).isZero();
    }

    @Test
    @DisplayName("payroll locks the summary: no change until it is unlocked, then regenerate gives a new revision")
    void payrollLocksTheSummary() {
        uploadService.upload(staffRow("24", "0", "0", "0"));
        payrollService.generate(payrollRequest(STAFF));

        assertThat(uploadService.list(SEP)).singleElement()
                .satisfies(row -> assertThat(row.locked()).isTrue());
        assertThatThrownBy(() -> uploadService.upload(staffRow("26", "0", "0", "0")))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("locked");
        assertThatThrownBy(() -> uploadService.remove(STAFF, SEP))
                .isInstanceOf(BusinessRuleException.class).hasMessageContaining("locked");

        attendanceService.unlockMonth(STAFF, SEP, HR);
        uploadService.upload(staffRow("26", "0", "0", "0"));
        Payroll revised = payrollService.regenerate(payrollRequest(STAFF));

        assertThat(revised.getRevision()).isEqualTo(2);
        assertThat(revised.getLopDays()).isEqualByComparingTo("0");
        assertThat(revised.getPayableDays()).isEqualByComparingTo("30");
    }

    @Test
    @DisplayName("the employee's month shows the uploaded figures")
    void theMonthViewShowsTheUploadedFigures() {
        uploadService.upload(staffRow("22", "0", "1", "1"));

        var month = attendanceService.getMonthlyAttendance(STAFF, SEP);

        assertThat(month.presentDays()).isEqualByComparingTo("22");
        assertThat(month.absentDays()).isEqualByComparingTo("2");
        assertThat(month.leaveDays()).isEqualByComparingTo("2");
        assertThat(month.lopDays()).isEqualByComparingTo("2");
    }

    // ---- fixtures -------------------------------------------------------------------

    private AttendanceSummaryUploadRow staffRow(String present, String casual, String sick, String earned) {
        AttendanceSummaryUploadRow row = new AttendanceSummaryUploadRow();
        row.setUserId(STAFF);
        row.setMonth(SEP);
        row.setPresentDays(new BigDecimal(present));
        row.setCasualLeaveDays(new BigDecimal(casual));
        row.setSickLeaveDays(new BigDecimal(sick));
        row.setEarnedLeaveDays(new BigDecimal(earned));
        row.setUploadedBy(HR);
        return row;
    }

    private AttendanceSummaryUploadRow workerRow(String present, String hours) {
        AttendanceSummaryUploadRow row = new AttendanceSummaryUploadRow();
        row.setUserId(WORKER);
        row.setMonth(SEP);
        row.setPresentDays(new BigDecimal(present));
        row.setTotalHours(hours == null ? null : new BigDecimal(hours));
        row.setUploadedBy(HR);
        return row;
    }

    private BigDecimal used(String userId, LeaveType leaveType) {
        return leaveBalanceRepository.findByUserIdAndLeaveYearAndLeaveType(userId, 2026, leaveType)
                .map(LeaveBalance::getUsed).orElse(BigDecimal.ZERO);
    }

    private PayrollRequest payrollRequest(String userId) {
        PayrollRequest request = new PayrollRequest();
        request.setEmployeeId(userId);
        request.setMonth(SEP.getMonthValue());
        request.setYear(SEP.getYear());
        request.setGeneratedBy(HR);
        return request;
    }

    private void save(String userId, Role role, EmployeeStatus status, String gross, boolean overtimeEligible) {
        Employee employee = Employee.builder()
                .userId(userId).employeeCode("CODE-" + userId).employeeName("Test " + userId)
                .status(status).recordStatus(RecordStatus.ACTIVE).role(role)
                .joiningDate(LocalDate.of(2022, 1, 1))
                .grossSalary(new BigDecimal(gross)).pfBasic(new BigDecimal("9000"))
                .medicalAllowance(new BigDecimal("1250")).otherAllowance(BigDecimal.ZERO)
                .overtimeEligible(overtimeEligible)
                .build();
        salaryCalculationService.applyCalculatedFields(employee, salaryRuleService.getActiveRule());
        employeeRepository.save(employee);
    }
}
