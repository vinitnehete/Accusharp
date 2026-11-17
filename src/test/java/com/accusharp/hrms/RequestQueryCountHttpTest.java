package com.accusharp.hrms;

import com.accusharp.hrms.entity.PlatformUser;
import com.accusharp.hrms.enums.PlatformRole;
import com.accusharp.hrms.repository.AttendanceRuleRepository;
import com.accusharp.hrms.repository.CompanyRepository;
import com.accusharp.hrms.repository.CustomRolePermissionRepository;
import com.accusharp.hrms.repository.CustomRoleRepository;
import com.accusharp.hrms.repository.EmployeeCustomRoleRepository;
import com.accusharp.hrms.repository.EmployeeRepository;
import com.accusharp.hrms.repository.HolidayRepository;
import com.accusharp.hrms.repository.LeaveBalanceRepository;
import com.accusharp.hrms.repository.LeaveCreditRepository;
import com.accusharp.hrms.repository.LeaveRequestRepository;
import com.accusharp.hrms.repository.PlatformUserRepository;
import com.accusharp.hrms.repository.SalaryRuleRepository;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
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
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What one ordinary request costs in SQL statements (TECHNICAL_AUDIT R-06, R-07).
 *
 * <p>The caller's custom-role permissions are the same for the whole of one request, so
 * they are read once in it - not once per check and once more per row. And a leave list
 * resolves the approval flow of every row from the company's work policies read once.
 * Every test also checks the answer, so a cheaper request that said something different
 * fails here too.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=WARN"
})
class RequestQueryCountHttpTest {

    private static final String PLATFORM_PASSWORD = "Platform-ReqCount-1";
    private static final String DAY = "2026-10-06";
    private static final int TEAM = 12;

    @Autowired private Environment environment;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private PlatformUserRepository platformUserRepository;
    @Autowired private CompanyRepository companyRepository;
    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private HolidayRepository holidayRepository;
    @Autowired private SalaryRuleRepository salaryRuleRepository;
    @Autowired private AttendanceRuleRepository attendanceRuleRepository;
    @Autowired private LeaveRequestRepository leaveRequestRepository;
    @Autowired private LeaveBalanceRepository leaveBalanceRepository;
    @Autowired private LeaveCreditRepository leaveCreditRepository;
    @Autowired private CustomRoleRepository customRoleRepository;
    @Autowired private CustomRolePermissionRepository customRolePermissionRepository;
    @Autowired private EmployeeCustomRoleRepository employeeCustomRoleRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    private final HttpClient http = HttpClient.newHttpClient();

    private String admin;
    private String supervisor;

    @BeforeEach
    void setUp() {
        clean();
        platformUserRepository.save(PlatformUser.builder()
                .username("reqcount_owner").passwordHash(passwordEncoder.encode(PLATFORM_PASSWORD))
                .email("owner@accusharp.example").role(PlatformRole.PLATFORM_OWNER)
                .enabled(true).accountLocked(false).failedLoginAttempts(0)
                .createdAt(Instant.now()).build());
        admin = onboard(login("reqcount_owner", PLATFORM_PASSWORD), "REQ");
        supervisor = login("REQ-SUP", create(admin, "REQ-SUP", "SUPERVISOR", null));
        for (int i = 0; i < TEAM; i++) {
            String userId = "REQ-E%02d".formatted(i);
            create(admin, userId, "EMPLOYEE", "REQ-SUP");
            approvedLeave(admin, userId);
        }
    }

    @AfterEach
    void tearDown() {
        clean();
    }

    @Test
    @DisplayName("a supervisor's leave list of 12 rows: permissions read once, work policies read once")
    void leaveListCostDoesNotGrowWithItsRows() {
        Statistics statistics = statistics();
        Resp approved = send("GET", "/api/leaves?status=APPROVED", null, supervisor);

        assertThat(approved.status()).as("approved: " + approved.body()).isEqualTo(200);
        assertThat(userIds(approved)).hasSize(TEAM).allMatch(userId -> userId.startsWith("REQ-E"));
        assertThat(approved.body().get(0).get("approvalFlow").asString()).isEqualTo("SUPERVISOR_THEN_HR");
        assertThat(executions(statistics, "EmployeeCustomRole")).as("custom-role permission reads").isEqualTo(1);
        assertThat(executions(statistics, "WorkPolicy")).as("work policy reads").isEqualTo(1);
        assertThat(statistics.getPrepareStatementCount()).as("statements for the whole request")
                .isLessThanOrEqualTo(8);
    }

    @Test
    @DisplayName("the employee list: the caller's permissions are read once for the request")
    void employeeListReadsPermissionsOnce() {
        Statistics statistics = statistics();
        Resp listed = send("GET", "/api/employees", null, supervisor);

        assertThat(listed.status()).isEqualTo(200);
        // The supervisor and their twelve reports; pay is hidden from a supervisor.
        assertThat(userIds(listed)).hasSize(TEAM + 1);
        assertThat(listed.body().get(1).get("grossSalary").isNull()).isTrue();
        assertThat(executions(statistics, "EmployeeCustomRole")).as("custom-role permission reads").isEqualTo(1);
    }

    @Test
    @DisplayName("a permission given through a custom role works on the very next request, and taking it away works too")
    void aChangedCustomRoleIsSeenOnTheNextRequest() {
        assertThat(send("GET", "/api/audit-logs", null, supervisor).status()).isEqualTo(403);

        long roleId = send("POST", "/api/roles", "{\"name\": \"Auditor\", \"description\": \"Reads the audit log\"}", admin)
                .body().get("id").asLong();
        assertThat(send("PUT", "/api/roles/" + roleId + "/permissions", "{\"permissionCodes\": [\"AUDIT_READ\"]}", admin).status())
                .isEqualTo(200);
        assertThat(send("POST", "/api/roles/" + roleId + "/employees/REQ-SUP", null, admin).status())
                .isBetween(200, 204);
        assertThat(send("GET", "/api/audit-logs", null, supervisor).status()).isEqualTo(200);

        assertThat(send("DELETE", "/api/roles/" + roleId + "/employees/REQ-SUP", null, admin).status())
                .isBetween(200, 204);
        assertThat(send("GET", "/api/audit-logs", null, supervisor).status()).isEqualTo(403);
        send("DELETE", "/api/roles/" + roleId, null, admin);
    }

    private Statistics statistics() {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        return statistics;
    }

    /** How many times a query naming this entity ran since the statistics were cleared. */
    private static long executions(Statistics statistics, String entityName) {
        return Arrays.stream(statistics.getQueries())
                .filter(query -> query.contains(entityName))
                .mapToLong(query -> statistics.getQueryStatistics(query).getExecutionCount())
                .sum();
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
        employeeCustomRoleRepository.deleteAll();
        customRolePermissionRepository.deleteAll();
        customRoleRepository.deleteAll();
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
