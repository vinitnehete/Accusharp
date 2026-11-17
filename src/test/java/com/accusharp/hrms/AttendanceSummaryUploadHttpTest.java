package com.accusharp.hrms;

import com.accusharp.hrms.entity.PlatformUser;
import com.accusharp.hrms.enums.PlatformRole;
import com.accusharp.hrms.repository.AttendanceRuleRepository;
import com.accusharp.hrms.repository.AttendanceSummaryUploadRepository;
import com.accusharp.hrms.repository.MonthlyAttendanceSummaryRepository;
import com.accusharp.hrms.repository.CompanyRepository;
import com.accusharp.hrms.repository.EmployeeRepository;
import com.accusharp.hrms.repository.HolidayRepository;
import com.accusharp.hrms.repository.LeaveBalanceRepository;
import com.accusharp.hrms.repository.LeaveCreditRepository;
import com.accusharp.hrms.repository.LeaveRequestRepository;
import com.accusharp.hrms.repository.PlatformUserRepository;
import com.accusharp.hrms.repository.SalaryRuleRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The monthly attendance summary upload over real HTTP: who may send it, whose month
 * they may send, and the CSV file.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AttendanceSummaryUploadHttpTest {

    private static final String PLATFORM_PASSWORD = "Platform-Summary-1";
    private static final String DAY = "2026-10-06";

    @Autowired private Environment environment;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PlatformUserRepository platformUserRepository;
    @Autowired private CompanyRepository companyRepository;
    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private HolidayRepository holidayRepository;
    @Autowired private SalaryRuleRepository salaryRuleRepository;
    @Autowired private AttendanceRuleRepository attendanceRuleRepository;
    @Autowired private AttendanceSummaryUploadRepository uploadRepository;
    @Autowired private MonthlyAttendanceSummaryRepository summaryRepository;
    @Autowired private LeaveRequestRepository leaveRequestRepository;
    @Autowired private LeaveBalanceRepository leaveBalanceRepository;
    @Autowired private LeaveCreditRepository leaveCreditRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    private final HttpClient http = HttpClient.newHttpClient();

    private String adminA;
    private String adminB;
    private String hrA;
    private String employeeA;

    @BeforeEach
    void setUp() {
        clean();
        platformUserRepository.save(PlatformUser.builder()
                .username("summary_owner").passwordHash(passwordEncoder.encode(PLATFORM_PASSWORD))
                .email("owner@accusharp.example").role(PlatformRole.PLATFORM_OWNER)
                .enabled(true).accountLocked(false).failedLoginAttempts(0)
                .createdAt(Instant.now()).build());
        String platform = login("summary_owner", PLATFORM_PASSWORD);
        adminA = onboard(platform, "SUMA");
        adminB = onboard(platform, "SUMB");
        hrA = login("SUMA-HR", create(adminA, "SUMA-HR", "HR", null));
        employeeA = login("SUMA-E1", create(adminA, "SUMA-E1", "EMPLOYEE", null));
        create(adminA, "SUMA-E2", "EMPLOYEE", null);
        create(adminB, "SUMB-E1", "EMPLOYEE", null);
    }

    @AfterEach
    void tearDown() {
        clean();
    }

    @Test
    @DisplayName("HR uploads a month for an employee of their company: 200, and it is listed")
    void hrUploadsAMonth() {
        Resp stored = send("POST", "/api/attendance/summary-upload", row("SUMA-E1", 24, 31, 1), hrA);

        assertThat(stored.status()).as("upload: " + stored.body()).isEqualTo(200);
        assertThat(stored.body().get("userId").asString()).isEqualTo("SUMA-E1");
        assertThat(stored.body().get("uploadedBy").asString()).isEqualTo("SUMA-HR");
        assertThat(stored.body().get("locked").asBoolean()).isFalse();
        // October 2026: 31 days, four Sundays - 27 working days; 24 present + 1 CL leaves 2 absent.
        assertThat(stored.body().get("workingDays").asInt()).isEqualTo(27);
        assertThat(stored.body().get("absentDays").asDouble()).isEqualTo(2.0);

        Resp listed = send("GET", "/api/attendance/summary-upload?month=2026-10", null, hrA);
        assertThat(listed.status()).isEqualTo(200);
        assertThat(userIds(listed)).containsExactly("SUMA-E1");
        assertThat(listed.body().get(0).get("casualLeaveDays").asDouble()).isEqualTo(1.0);
        // Another company sees none of it.
        assertThat(userIds(send("GET", "/api/attendance/summary-upload?month=2026-10", null, adminB))).isEmpty();
    }

    @Test
    @DisplayName("refused: an employee without the permission (403), another company's employee (404), your own month (404)")
    void whoMayNotUpload() {
        assertThat(send("POST", "/api/attendance/summary-upload", row("SUMA-E2", 24, 31, 0), employeeA).status())
                .isEqualTo(403);
        assertThat(send("POST", "/api/attendance/summary-upload", row("SUMB-E1", 24, 31, 0), hrA).status())
                .isEqualTo(404);
        assertThat(send("POST", "/api/attendance/summary-upload", row("SUMA-HR", 24, 31, 0), hrA).status())
                .isEqualTo(404);
        assertThat(send("DELETE", "/api/attendance/summary-upload/SUMB-E1?month=2026-10", null, hrA).status())
                .isEqualTo(404);
        assertThat(uploadRepository.count()).isZero();
    }

    @Test
    @DisplayName("the CSV file: good rows are stored, a bad row is reported by number and does not stop the rest")
    void csvStoresGoodRowsAndReportsBadOnes() {
        Resp result = uploadCsv("""
                userId,daysInMonth,presentDays,casualLeave,sickLeave,earnedLeave,totalHours,remarks
                SUMA-E1,31,24,1,0,0,,October muster
                SUMA-E2,31,40,0,0,0,,
                SUMB-E1,31,24,0,0,0,,
                SUMA-E2,31,twenty,0,0,0,,
                """, "2026-10", hrA);

        assertThat(result.status()).as("csv: " + result.body()).isEqualTo(200);
        assertThat(result.body().get("totalRows").asInt()).isEqualTo(4);
        assertThat(result.body().get("successCount").asInt()).isEqualTo(1);
        assertThat(result.body().get("failureCount").asInt()).isEqualTo(3);
        assertThat(result.body().get("succeeded").get(0).get("userId").asString()).isEqualTo("SUMA-E1");
        assertThat(result.body().get("errors").get(0).get("message").asString()).contains("31 days");
        assertThat(result.body().get("errors").get(1).get("identifier").asString()).isEqualTo("SUMB-E1");
        assertThat(result.body().get("errors").get(2).get("message").asString()).contains("presentDays must be a number");
        assertThat(uploadRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("removing a month: 204, the row is gone and its leave is back")
    void removingAMonthGivesTheLeaveBack() {
        send("POST", "/api/attendance/summary-upload", row("SUMA-E1", 24, 31, 2), hrA);
        assertThat(casualUsed("SUMA-E1")).isEqualTo(2.0);

        assertThat(send("DELETE", "/api/attendance/summary-upload/SUMA-E1?month=2026-10", null, hrA).status())
                .isEqualTo(204);

        assertThat(uploadRepository.count()).isZero();
        assertThat(casualUsed("SUMA-E1")).isEqualTo(0.0);
    }

    // ---- the leave in a summary, where people look for leave ----------------------

    @Test
    @DisplayName("an employee sees the leave HR entered in their monthly summary - and their dated leave list is unchanged")
    void anEmployeeSeesTheirSummaryLeave() {
        send("POST", "/api/attendance/summary-upload", row("SUMA-E1", 24, 31, 2), hrA);

        Resp own = send("GET", "/api/leaves/monthly-summary?userId=SUMA-E1", null, employeeA);

        assertThat(own.status()).as("own: " + own.body()).isEqualTo(200);
        assertThat(own.body()).hasSize(1);
        assertThat(own.body().get(0).get("month").asString()).isEqualTo("2026-10");
        assertThat(own.body().get(0).get("leaveType").asString()).isEqualTo("CASUAL_LEAVE");
        assertThat(own.body().get(0).get("days").asDouble()).isEqualTo(2.0);
        // The dated list - what the phone app reads - holds only real leave requests.
        assertThat(send("GET", "/api/leaves/employee/SUMA-E1", null, employeeA).body()).isEmpty();
    }

    @Test
    @DisplayName("the calendar's list: by date range, only people the caller may see, never another company")
    void theCalendarListIsScoped() {
        send("POST", "/api/attendance/summary-upload", row("SUMA-E1", 24, 31, 2), hrA);
        send("POST", "/api/attendance/summary-upload", row("SUMA-E2", 25, 31, 1), hrA);

        String october = "/api/leaves/monthly-summary?fromDate=2026-10-01&toDate=2026-10-31";
        Resp hr = send("GET", october, null, hrA);
        assertThat(hr.status()).isEqualTo(200);
        assertThat(userIds(hr)).containsExactly("SUMA-E1", "SUMA-E2");
        assertThat(hr.body().get(0).get("employeeName").asString()).isEqualTo("SUMA-E1 Name");

        assertThat(userIds(send("GET", "/api/leaves/monthly-summary?fromDate=2026-11-01&toDate=2026-11-30",
                null, hrA))).isEmpty();
        // A plain employee sees only their own; another company sees none of it.
        assertThat(userIds(send("GET", october, null, employeeA))).containsExactly("SUMA-E1");
        assertThat(userIds(send("GET", october, null, adminB))).isEmpty();
        // Naming someone the caller may not see.
        assertThat(send("GET", "/api/leaves/monthly-summary?userId=SUMA-E2", null, employeeA).status())
                .isEqualTo(404);
        assertThat(send("GET", "/api/leaves/monthly-summary?userId=SUMA-E1", null, adminB).status())
                .isEqualTo(404);
    }

    private static String row(String userId, int present, int daysInMonth, int casual) {
        return """
                {"userId": "%s", "month": "2026-10", "presentDays": %d, "daysInMonth": %d,
                 "casualLeaveDays": %d, "uploadedBy": "someone-else"}""".formatted(userId, present, daysInMonth, casual);
    }

    private double casualUsed(String userId) {
        Resp balances = send("GET", "/api/leave-balances/" + userId + "?year=2026", null, hrA);
        for (JsonNode balance : balances.body()) {
            if ("CASUAL_LEAVE".equals(balance.get("leaveType").asString())) {
                return balance.get("used").asDouble();
            }
        }
        throw new IllegalStateException("No casual leave balance in " + balances.body());
    }

    private Resp uploadCsv(String csv, String month, String bearerToken) {
        String boundary = "----AccusharpTestBoundary";
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"summary.csv\"\r\n"
                + "Content-Type: text/csv\r\n\r\n"
                + csv + "\r\n"
                + "--" + boundary + "--\r\n";
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + environment.getProperty("local.server.port")
                            + "/api/attendance/summary-upload/csv?month=" + month))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .header("Authorization", "Bearer " + bearerToken)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return new Resp(response.statusCode(), response.body() == null || response.body().isBlank()
                    ? null : objectMapper.readTree(response.body()));
        } catch (Exception ex) {
            throw new IllegalStateException("CSV upload failed", ex);
        }
    }

    // ---- helpers ----------------------------------------------------------------

    private String onboard(String platformToken, String code) {
        Resp onboarded = send("POST", "/api/companies/onboard", """
                {"companyCode": "%s", "companyName": "%s Co", "adminUserId": "%s-ADMIN",
                 "adminName": "Owner"}""".formatted(code, code, code), platformToken);
        return login(code + "-ADMIN", onboarded.body().get("temporaryPassword").asString());
    }

    /** Creates an employee and returns their temporary password. */
    private String create(String adminToken, String userId, String role, String supervisorUserId) {
        Resp created = send("POST", "/api/employees", """
                {"userId": "%s", "employeeName": "%s Name", "status": "PERMANENT", "role": "%s",
                 "supervisorUserId": %s, "joiningDate": "2024-01-01",
                 "grossSalary": 20000, "pfBasic": 8000, "medicalAllowance": 0, "otherAllowance": 0}"""
                .formatted(userId, userId, role, supervisorUserId == null ? "null" : "\"" + supervisorUserId + "\""),
                adminToken);
        assertThat(created.status()).as("create " + userId + ": " + created.body()).isEqualTo(201);
        return created.body().get("temporaryPassword").asString();
    }

    private static List<String> userIds(Resp response) {
        List<String> userIds = new ArrayList<>();
        response.body().forEach(row -> userIds.add(row.get("userId").asString()));
        return userIds;
    }

    private record Resp(int status, JsonNode body) {
    }

    private String login(String userId, String password) {
        Resp response = send("POST", "/api/auth/login",
                "{\"username\": \"" + userId + "\", \"password\": \"" + password + "\"}", null);
        if (response.status() != 200) {
            throw new IllegalStateException("Login failed for " + userId + ": " + response.body());
        }
        return response.body().get("accessToken").asString();
    }

    private Resp send(String method, String path, String json, String bearerToken) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + environment.getProperty("local.server.port") + path))
                    .header("Content-Type", "application/json")
                    .method(method, json == null
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(json));
            if (bearerToken != null) {
                builder.header("Authorization", "Bearer " + bearerToken);
            }
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode body = response.body() == null || response.body().isBlank()
                    ? null
                    : objectMapper.readTree(response.body());
            return new Resp(response.statusCode(), body);
        } catch (Exception ex) {
            throw new IllegalStateException(method + " " + path + " failed", ex);
        }
    }

    private void clean() {
        uploadRepository.deleteAll();
        summaryRepository.deleteAll();
        leaveRequestRepository.deleteAll();
        leaveCreditRepository.deleteAll();
        leaveBalanceRepository.deleteAll();
        employeeRepository.findAll().forEach(employee -> {
            employee.setSupervisor(null);
            employeeRepository.save(employee);
        });
        employeeRepository.deleteAll();
        holidayRepository.deleteAll();
        salaryRuleRepository.deleteAll();
        attendanceRuleRepository.deleteAll();
        companyRepository.deleteAll();
        platformUserRepository.deleteAll();
    }
}
