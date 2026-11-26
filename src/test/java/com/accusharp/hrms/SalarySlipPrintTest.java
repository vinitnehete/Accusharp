package com.accusharp.hrms;

import com.accusharp.hrms.dto.AttendanceSummaryUploadRow;
import com.accusharp.hrms.dto.PayrollRequest;
import com.accusharp.hrms.entity.Company;
import com.accusharp.hrms.entity.CompanyLogo;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.Payroll;
import com.accusharp.hrms.enums.EmployeeStatus;
import com.accusharp.hrms.enums.RecordStatus;
import com.accusharp.hrms.enums.Role;
import com.accusharp.hrms.repository.AttendanceSummaryUploadRepository;
import com.accusharp.hrms.repository.CompanyLogoRepository;
import com.accusharp.hrms.repository.CompanyRepository;
import com.accusharp.hrms.repository.EmployeeRepository;
import com.accusharp.hrms.repository.LeaveBalanceRepository;
import com.accusharp.hrms.repository.LeaveCreditRepository;
import com.accusharp.hrms.repository.MonthlyAttendanceSummaryRepository;
import com.accusharp.hrms.repository.PayrollRepository;
import com.accusharp.hrms.repository.SalaryRuleRepository;
import com.accusharp.hrms.service.SalaryRuleService;
import com.accusharp.hrms.service.attendance.AttendanceSummaryUploadService;
import com.accusharp.hrms.service.calculation.SalaryCalculationService;
import com.accusharp.hrms.service.payroll.PayrollService;
import com.accusharp.hrms.service.payroll.SalarySlipService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The printed salary slip: built from a Thymeleaf template, with the company's logo at
 * the top when it has one, and every value escaped.
 */
@SpringBootTest
class SalarySlipPrintTest {

    private static final YearMonth SEP = YearMonth.of(2026, 9);
    private static final byte[] LOGO = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};

    @Autowired private CompanyRepository companyRepository;
    @Autowired private CompanyLogoRepository companyLogoRepository;
    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private AttendanceSummaryUploadRepository uploadRepository;
    @Autowired private MonthlyAttendanceSummaryRepository summaryRepository;
    @Autowired private LeaveBalanceRepository leaveBalanceRepository;
    @Autowired private LeaveCreditRepository leaveCreditRepository;
    @Autowired private PayrollRepository payrollRepository;
    @Autowired private SalaryRuleRepository salaryRuleRepository;
    @Autowired private SalaryRuleService salaryRuleService;
    @Autowired private SalaryCalculationService salaryCalculationService;
    @Autowired private AttendanceSummaryUploadService uploadService;
    @Autowired private PayrollService payrollService;
    @Autowired private SalarySlipService salarySlipService;

    private Company company;

    @BeforeEach
    void setUp() {
        clean();
        company = companyRepository.save(Company.builder()
                .companyCode("SLIP-CO").companyName("Slip & Sons <Pvt> Ltd").status(RecordStatus.ACTIVE).build());
        save("SLIP-HR", "HR Head", Role.HR);
        save("SLIP-E1", "Asha <b>Patil</b>", Role.EMPLOYEE);

        AttendanceSummaryUploadRow row = new AttendanceSummaryUploadRow();
        row.setUserId("SLIP-E1");
        row.setMonth(SEP);
        row.setPresentDays(new BigDecimal("24"));
        row.setUploadedBy("SLIP-HR");
        uploadService.upload(row);
        PayrollRequest request = new PayrollRequest();
        request.setEmployeeId("SLIP-E1");
        request.setMonth(9);
        request.setYear(2026);
        request.setGeneratedBy("SLIP-HR");
        payroll = payrollService.generate(request);
    }

    private Payroll payroll;

    @AfterEach
    void tearDown() {
        clean();
    }

    @Test
    @DisplayName("with a logo: the slip carries it as an image at the top, beside the company name")
    void theSlipCarriesTheCompanyLogo() {
        companyLogoRepository.save(new CompanyLogo(company.getId(), "image/png", LOGO));

        String html = salarySlipService.renderHtml("SLIP-E1", 9, 2026);

        assertThat(html).contains("<img")
                .contains("src=\"data:image/png;base64," + Base64.getEncoder().encodeToString(LOGO) + "\"")
                .contains("alt=\"Slip &amp; Sons &lt;Pvt&gt; Ltd logo\"");
        assertThat(html.indexOf("<img")).as("the logo comes before the employee details")
                .isLessThan(html.indexOf("Employee ID"));
    }

    @Test
    @DisplayName("the slip names the days pay was measured against: the month's 30 for a monthly salary")
    void theSlipShowsThePayBase() {
        var slip = salarySlipService.getSlip("SLIP-E1", 9, 2026);

        assertThat(slip.attendance().payBaseDays()).isEqualTo(30);
        assertThat(slip.attendance().workingDays()).isEqualTo(26);
        assertThat(salarySlipService.renderHtml("SLIP-E1", 9, 2026)).contains("Pay Base Days");
    }

    @Test
    @DisplayName("without a logo: no image, and the slip is otherwise the same")
    void noLogoNoImage() {
        String html = salarySlipService.renderHtml("SLIP-E1", 9, 2026);

        assertThat(html).doesNotContain("<img");
        assertThat(html).contains("Salary Slip for September 2026");
    }

    @Test
    @DisplayName("the slip shows what payroll recorded, and nothing in it is read as HTML")
    void theSlipShowsThePayrollFigures() {
        String html = salarySlipService.renderHtml("SLIP-E1", 9, 2026);

        assertThat(html).startsWith("<!DOCTYPE html>");
        // Names with markup in them are text, not tags.
        assertThat(html).contains("Slip &amp; Sons &lt;Pvt&gt; Ltd").doesNotContain("<Pvt>");
        assertThat(html).contains("Asha &lt;b&gt;Patil&lt;/b&gt;").doesNotContain("<b>Patil</b>");
        assertThat(html).contains("SLIP-E1").contains("Days in Month").contains("Payable Days")
                .contains("Basic + DA").contains("Total Earnings").contains("Total Deductions");
        assertThat(html).contains("Net Salary: " + payroll.getNetSalary().toPlainString());
        assertThat(html).contains(payroll.getEarnBasicDA().toPlainString());
        assertThat(html).contains("Only").contains("This is a system generated salary slip.");
        // Nothing of the template itself is left in what is sent.
        assertThat(html).doesNotContain("th:text").doesNotContain("th:each").doesNotContain("th:if")
                .doesNotContain("${").doesNotContain("xmlns:th");
    }

    private void save(String userId, String name, Role role) {
        Employee employee = Employee.builder()
                .userId(userId).employeeCode("CODE-" + userId).employeeName(name).company(company)
                .status(EmployeeStatus.PERMANENT).recordStatus(RecordStatus.ACTIVE).role(role)
                .joiningDate(LocalDate.of(2022, 1, 1))
                .grossSalary(new BigDecimal("30000")).pfBasic(new BigDecimal("9000"))
                .medicalAllowance(new BigDecimal("1250")).otherAllowance(BigDecimal.ZERO)
                .overtimeEligible(false)
                .accountEnabled(true).accountLocked(false).failedLoginAttempts(0)
                .build();
        salaryCalculationService.applyCalculatedFields(employee, salaryRuleService.getActiveRule());
        employeeRepository.save(employee);
    }

    private void clean() {
        payrollRepository.deleteAll();
        uploadRepository.deleteAll();
        summaryRepository.deleteAll();
        leaveCreditRepository.deleteAll();
        leaveBalanceRepository.deleteAll();
        employeeRepository.deleteAll();
        companyLogoRepository.deleteAll();
        salaryRuleRepository.deleteAll();
        companyRepository.deleteAll();
    }
}
