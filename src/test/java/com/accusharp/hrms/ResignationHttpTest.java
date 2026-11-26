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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Resigning over HTTP: who may record it, on whom, and that the person cannot sign in
 * once it has taken effect.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ResignationHttpTest {

    private static final String PLATFORM_PASSWORD = "Platform-Resign-1";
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
    private String hrA;
    private String employeeA;
    private String employeePassword;

    @BeforeEach
    void setUp() {
        clean();
        platformUserRepository.save(PlatformUser.builder()
                .username("resign_owner").passwordHash(passwordEncoder.encode(PLATFORM_PASSWORD))
                .email("owner@accusharp.example").role(PlatformRole.PLATFORM_OWNER)
                .enabled(true).accountLocked(false).failedLoginAttempts(0)
                .createdAt(Instant.now()).build());
        String platform = login("resign_owner", PLATFORM_PASSWORD);
        adminA = onboard(platform, "RSA");
        adminB = onboard(platform, "RSB");
        hrA = login("RSA-HR", create(adminA, "RSA-HR", "HR", null));
        employeePassword = create(adminA, "RSA-E1", "EMPLOYEE", null);
        employeeA = login("RSA-E1", employeePassword);
        create(adminA, "RSA-E2", "EMPLOYEE", null);
        create(adminB, "RSB-E1", "EMPLOYEE", null);
    }

    @AfterEach
    void tearDown() {
        clean();
    }

    @Test
    @DisplayName("HR records a resignation that is already past: 200, shown as resigned, and the person can no longer sign in")
    void hrResignsSomeone() {
        String yesterday = LocalDate.now().minusDays(1).toString();

        Resp resigned = send("POST", "/api/employees/" + idOf("RSA-E1") + "/resign",
                "{\"lastWorkingDay\": \"" + yesterday + "\", \"reason\": \"Personal reasons\"}", hrA);

        assertThat(resigned.status()).as("resign: " + resigned.body()).isEqualTo(200);
        assertThat(resigned.body().get("separationType").asString()).isEqualTo("RESIGNED");
        assertThat(resigned.body().get("relievingDate").asString()).isEqualTo(yesterday);
        assertThat(resigned.body().get("recordStatus").asString()).isEqualTo("INACTIVE");
        Resp signIn = send("POST", "/api/auth/login",
                "{\"username\": \"RSA-E1\", \"password\": \"" + employeePassword + "\"}", null);
        assertThat(signIn.status()).isEqualTo(401);
        // The record stays: HR still finds them.
        assertThat(send("GET", "/api/employees/" + idOf("RSA-E1"), null, hrA).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("refused: a plain employee (403), your own record (403), another company's employee (404)")
    void whoMayNotResignSomeone() {
        String body = "{\"lastWorkingDay\": \"" + LocalDate.now().plusDays(30) + "\"}";

        assertThat(send("POST", "/api/employees/" + idOf("RSA-E2") + "/resign", body, employeeA).status())
                .isEqualTo(403);
        assertThat(send("POST", "/api/employees/" + idOf("RSA-HR") + "/resign", body, hrA).status())
                .isEqualTo(403);
        assertThat(send("POST", "/api/employees/" + idOf("RSB-E1") + "/resign", body, hrA).status())
                .isEqualTo(404);
        assertThat(send("POST", "/api/employees/" + idOf("RSA-E2") + "/resign", "{}", hrA).status())
                .isEqualTo(400);
        assertThat(employeeRepository.findByUserId("RSA-E2").orElseThrow().getSeparationType()).isNull();
    }

    @Test
    @DisplayName("a resignation on notice can be withdrawn: 200, active again with no last working day")
    void withdrawOverHttp() {
        send("POST", "/api/employees/" + idOf("RSA-E2") + "/resign",
                "{\"lastWorkingDay\": \"" + LocalDate.now().plusDays(30) + "\"}", hrA);

        Resp withdrawn = send("DELETE", "/api/employees/" + idOf("RSA-E2") + "/resignation", null, hrA);

        assertThat(withdrawn.status()).as("withdraw: " + withdrawn.body()).isEqualTo(200);
        assertThat(withdrawn.body().get("separationType").isNull()).isTrue();
        assertThat(withdrawn.body().get("relievingDate").isNull()).isTrue();
        assertThat(send("DELETE", "/api/employees/" + idOf("RSB-E1") + "/resignation", null, hrA).status())
                .isEqualTo(404);
    }

    private long idOf(String userId) {
        return employeeRepository.findByUserId(userId).orElseThrow().getId();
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
