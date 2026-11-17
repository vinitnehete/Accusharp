package com.accusharp.hrms;

import com.accusharp.hrms.entity.PlatformUser;
import com.accusharp.hrms.enums.PlatformRole;
import com.accusharp.hrms.repository.AttendanceRuleRepository;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lists that are not asked for by employee - leave by status, the leave calendar, the
 * dashboard - when more than one company has rows (Fable-Finding S-02, TECHNICAL_AUDIT
 * R-02).
 *
 * <p>They used to read every company's rows and drop the others one at a time, which
 * ended in a 500 as soon as a second company had leave. Each must answer with the
 * caller's own company only, and inside it only with the people the caller may see.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TwoCompanyListsHttpTest {

    private static final String PLATFORM_PASSWORD = "Platform-TwoCo-1";
    private static final String DAY = "2026-10-06";

    @Autowired private Environment environment;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PlatformUserRepository platformUserRepository;
    @Autowired private CompanyRepository companyRepository;
    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private HolidayRepository holidayRepository;
    @Autowired private SalaryRuleRepository salaryRuleRepository;
    @Autowired private AttendanceRuleRepository attendanceRuleRepository;
    @Autowired private LeaveRequestRepository leaveRequestRepository;
    @Autowired private LeaveBalanceRepository leaveBalanceRepository;
    @Autowired private LeaveCreditRepository leaveCreditRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    private final HttpClient http = HttpClient.newHttpClient();

    private String adminA;
    private String adminB;
    private String supervisorA;

    @BeforeEach
    void setUp() {
        clean();
        platformUserRepository.save(PlatformUser.builder()
                .username("twoco_owner").passwordHash(passwordEncoder.encode(PLATFORM_PASSWORD))
                .email("owner@accusharp.example").role(PlatformRole.PLATFORM_OWNER)
                .enabled(true).accountLocked(false).failedLoginAttempts(0)
                .createdAt(Instant.now()).build());
        String platform = login("twoco_owner", PLATFORM_PASSWORD);
        adminA = onboard(platform, "TWOA");
        adminB = onboard(platform, "TWOB");

        // Company A: a supervisor with one report (A-E1), and A-E2 outside that team.
        String supervisorPassword = create(adminA, "TWOA-SUP", "SUPERVISOR", null);
        String reportPassword = create(adminA, "TWOA-E1", "EMPLOYEE", "TWOA-SUP");
        create(adminA, "TWOA-E2", "EMPLOYEE", null);
        create(adminB, "TWOB-E1", "EMPLOYEE", null);
        supervisorA = login("TWOA-SUP", supervisorPassword);

        // One approved day of leave each, on the same day, in both companies...
        approvedLeave(adminA, "TWOA-E1");
        approvedLeave(adminA, "TWOA-E2");
        approvedLeave(adminB, "TWOB-E1");
        // ...and one request still waiting, from the supervisor's report.
        Resp applied = send("POST", "/api/leaves", """
                {"userId": "TWOA-E1", "leaveType": "CASUAL_LEAVE", "fromDate": "2026-10-20",
                 "toDate": "2026-10-20", "duration": "FULL_DAY", "reason": "Personal"}""",
                login("TWOA-E1", reportPassword));
        assertThat(applied.status()).as("apply: " + applied.body()).isEqualTo(201);
    }

    @AfterEach
    void tearDown() {
        clean();
    }

    @Test
    @DisplayName("approved leave: each admin gets 200 and only their own company's rows")
    void leaveByStatusIsTheCallersCompanyOnly() {
        Resp a = send("GET", "/api/leaves?status=APPROVED", null, adminA);
        Resp b = send("GET", "/api/leaves?status=APPROVED", null, adminB);

        assertThat(a.status()).as("company A: " + a.body()).isEqualTo(200);
        assertThat(userIds(a)).containsExactlyInAnyOrder("TWOA-E1", "TWOA-E2");
        assertThat(b.status()).as("company B: " + b.body()).isEqualTo(200);
        assertThat(userIds(b)).containsExactly("TWOB-E1");
    }

    @Test
    @DisplayName("leave calendar: each admin gets 200 and only their own company's rows")
    void leaveCalendarIsTheCallersCompanyOnly() {
        String path = "/api/leaves/calendar?fromDate=2026-10-01&toDate=2026-10-31";
        Resp a = send("GET", path, null, adminA);
        Resp b = send("GET", path, null, adminB);

        assertThat(a.status()).as("company A: " + a.body()).isEqualTo(200);
        assertThat(userIds(a)).containsExactlyInAnyOrder("TWOA-E1", "TWOA-E2");
        assertThat(a.body().get(0).get("employeeName").asString()).startsWith("TWOA-E");
        assertThat(b.status()).as("company B: " + b.body()).isEqualTo(200);
        assertThat(userIds(b)).containsExactly("TWOB-E1");
    }

    @Test
    @DisplayName("a supervisor's lists hold their own team only - not the rest of the company, not the other company")
    void supervisorSeesOnlyTheirTeam() {
        Resp approved = send("GET", "/api/leaves?status=APPROVED", null, supervisorA);
        Resp calendar = send("GET", "/api/leaves/calendar?fromDate=2026-10-01&toDate=2026-10-31", null, supervisorA);
        Resp pending = send("GET", "/api/leaves/pending/TWOA-SUP", null, supervisorA);
        Resp someoneElses = send("GET", "/api/leaves/pending/TWOB-E1", null, supervisorA);

        assertThat(approved.status()).as("approved: " + approved.body()).isEqualTo(200);
        assertThat(userIds(approved)).containsExactly("TWOA-E1");
        assertThat(calendar.status()).isEqualTo(200);
        assertThat(userIds(calendar)).containsExactly("TWOA-E1");
        assertThat(pending.status()).isEqualTo(200);
        assertThat(userIds(pending)).containsExactly("TWOA-E1");
        assertThat(pending.body().get(0).get("status").asString()).isEqualTo("PENDING");
        // Naming somebody else as the supervisor gives nothing away.
        assertThat(someoneElses.status()).isEqualTo(200);
        assertThat(userIds(someoneElses)).isEmpty();
    }

    @Test
    @DisplayName("the dashboard counts the caller's own company's leave")
    void dashboardCountsOwnCompanyOnly() {
        Resp a = send("GET", "/api/dashboard?asOf=" + DAY, null, adminA);
        Resp b = send("GET", "/api/dashboard?asOf=" + DAY, null, adminB);

        assertThat(a.status()).as("company A: " + a.body()).isEqualTo(200);
        assertThat(a.body().get("cards").get("totalEmployees").asLong()).isEqualTo(3);
        assertThat(a.body().get("cards").get("employeesOnLeave").asLong()).isEqualTo(2);
        assertThat(a.body().get("cards").get("pendingLeaveRequests").asLong()).isEqualTo(1);
        assertThat(b.status()).as("company B: " + b.body()).isEqualTo(200);
        assertThat(b.body().get("cards").get("totalEmployees").asLong()).isEqualTo(1);
        assertThat(b.body().get("cards").get("employeesOnLeave").asLong()).isEqualTo(1);
        assertThat(b.body().get("cards").get("pendingLeaveRequests").asLong()).isZero();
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

    private void approvedLeave(String adminToken, String userId) {
        Resp created = send("POST", "/api/leaves/hr-create", """
                {"userId": "%s", "leaveType": "CASUAL_LEAVE", "fromDate": "%s", "toDate": "%s",
                 "duration": "FULL_DAY", "reason": "Entered by HR"}""".formatted(userId, DAY, DAY), adminToken);
        assertThat(created.status()).as("leave for " + userId + ": " + created.body()).isEqualTo(201);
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
