package com.accusharp.hrms;

import com.accusharp.hrms.entity.AuditLog;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.PlatformUser;
import com.accusharp.hrms.entity.Shift;
import com.accusharp.hrms.enums.PlatformRole;
import com.accusharp.hrms.repository.AttendanceRuleRepository;
import com.accusharp.hrms.repository.AuditLogRepository;
import com.accusharp.hrms.repository.CompanyLogoRepository;
import com.accusharp.hrms.repository.CompanyRepository;
import com.accusharp.hrms.repository.CustomRolePermissionRepository;
import com.accusharp.hrms.repository.CustomRoleRepository;
import com.accusharp.hrms.repository.DailyAttendanceRepository;
import com.accusharp.hrms.repository.EmployeeCustomRoleRepository;
import com.accusharp.hrms.repository.EmployeeRepository;
import com.accusharp.hrms.repository.HolidayRepository;
import com.accusharp.hrms.repository.LeaveBalanceRepository;
import com.accusharp.hrms.repository.LeaveCreditRepository;
import com.accusharp.hrms.repository.MonthlyAttendanceSummaryRepository;
import com.accusharp.hrms.repository.PayrollRepository;
import com.accusharp.hrms.repository.PlatformUserRepository;
import com.accusharp.hrms.repository.SalaryRuleRepository;
import com.accusharp.hrms.repository.ShiftRepository;
import com.accusharp.hrms.security.AuthorizationService;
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
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a company subscribes to, chosen by the platform owner when the company is
 * created: the dates it may use the product between, the optional services it
 * bought, and its own logo.
 *
 * <p>A company onboarded with none of the three behaves exactly as every company
 * did before they existed - no end date, every service, no logo.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CompanySubscriptionHttpTest {

    private static final String PLATFORM_PASSWORD = "Platform-Test-1";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    /** A real 1x1 PNG. */
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==");
    private static final byte[] SVG = """
            <?xml version="1.0" encoding="UTF-8"?>
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10"><rect width="10" height="10"/></svg>
            """.getBytes(StandardCharsets.UTF_8);

    private static final List<String> ATTENDANCE_AUTOMATION_CODES = List.of(
            "SHIFT_MANAGE", "SHIFT_SCHEDULE_MANAGE", "ATTENDANCE_GENERATE",
            "ATTENDANCE_RULE_READ", "ATTENDANCE_RULE_MANAGE",
            "ATTENDANCE_POLICY_READ", "ATTENDANCE_POLICY_MANAGE");
    private static final List<String> CONTRACTOR_CODES = List.of("CONTRACTOR_READ", "CONTRACTOR_MANAGE");

    @Autowired private Environment environment;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PlatformUserRepository platformUserRepository;
    @Autowired private CompanyRepository companyRepository;
    @Autowired private CompanyLogoRepository companyLogoRepository;
    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private HolidayRepository holidayRepository;
    @Autowired private SalaryRuleRepository salaryRuleRepository;
    @Autowired private AttendanceRuleRepository attendanceRuleRepository;
    @Autowired private EmployeeCustomRoleRepository employeeCustomRoleRepository;
    @Autowired private CustomRolePermissionRepository customRolePermissionRepository;
    @Autowired private CustomRoleRepository customRoleRepository;
    @Autowired private PayrollRepository payrollRepository;
    @Autowired private DailyAttendanceRepository dailyAttendanceRepository;
    @Autowired private MonthlyAttendanceSummaryRepository monthlyAttendanceSummaryRepository;
    @Autowired private LeaveCreditRepository leaveCreditRepository;
    @Autowired private LeaveBalanceRepository leaveBalanceRepository;
    @Autowired private ShiftRepository shiftRepository;
    @Autowired private AuditLogRepository auditLogRepository;
    @Autowired private AuthorizationService authorizationService;
    @Autowired private PasswordEncoder passwordEncoder;

    private final HttpClient http = HttpClient.newHttpClient();
    private final LocalDate today = LocalDate.now();
    private String platformToken;
    private Shift seededShift;

    @BeforeEach
    void setUp() {
        clean();
        platformUserRepository.save(PlatformUser.builder()
                .username("owner1").passwordHash(passwordEncoder.encode(PLATFORM_PASSWORD))
                .email("owner1@accusharp.example").role(PlatformRole.PLATFORM_OWNER)
                .enabled(true).accountLocked(false).failedLoginAttempts(0)
                .createdAt(Instant.now()).build());
        platformToken = token("owner1", PLATFORM_PASSWORD);
    }

    @AfterEach
    void tearDown() {
        clean();
    }

    // ---- access dates ------------------------------------------------------

    @Test
    @DisplayName("onboarding stores the dates the company may use the product between")
    void onboardingStoresTheAccessDates() {
        Resp onboarded = onboard("DATESCO", """
                "subscriptionStart": "2031-04-01", "subscriptionEnd": "2032-03-31\"""");

        assertThat(onboarded.status()).isEqualTo(201);
        JsonNode company = send("GET", "/api/companies/" + companyId(onboarded), null, platformToken).body();
        assertThat(company.get("subscriptionStart").asString()).isEqualTo("2031-04-01");
        assertThat(company.get("subscriptionEnd").asString()).isEqualTo("2032-03-31");
    }

    @Test
    @DisplayName("an end date before the start date is refused and no company is created")
    void endBeforeStartIsRefused() {
        Resp onboarded = onboard("BADDATES", """
                "subscriptionStart": "2031-04-01", "subscriptionEnd": "2031-03-31\"""");

        assertThat(onboarded.status()).isEqualTo(400);
        assertThat(onboarded.body().get("message").asString()).contains("end date");
        assertThat(companyRepository.findByCompanyCode("BADDATES")).isEmpty();
    }

    @Test
    @DisplayName("nobody of the company can sign in after its end date, and the message says when it ended")
    void noSignInAfterTheEndDate() {
        Resp onboarded = onboard("EXPIRED", window(today.minusDays(30), today.minusDays(1)));

        Resp login = login("EXPIRED-ADMIN", temporaryPassword(onboarded));

        assertThat(login.status()).isEqualTo(403);
        assertThat(login.body().get("message").asString())
                .contains("subscription ended on " + DAY.format(today.minusDays(1)));
    }

    @Test
    @DisplayName("nobody of the company can sign in before its start date")
    void noSignInBeforeTheStartDate() {
        Resp onboarded = onboard("NOTYET", window(today.plusDays(1), today.plusDays(365)));

        Resp login = login("NOTYET-ADMIN", temporaryPassword(onboarded));

        assertThat(login.status()).isEqualTo(403);
        assertThat(login.body().get("message").asString())
                .contains("subscription starts on " + DAY.format(today.plusDays(1)));
    }

    @Test
    @DisplayName("the start date and the end date themselves are inside the subscription")
    void firstAndLastDayAreInside() {
        Resp onboarded = onboard("ONEDAY", window(today, today));

        assertThat(login("ONEDAY-ADMIN", temporaryPassword(onboarded)).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("a company with no dates is never cut off - what every existing company is")
    void noDatesMeansNoCutOff() {
        Resp onboarded = onboard("OPENENDED", null);

        assertThat(onboarded.body().get("company").get("subscriptionStart").isNull()).isTrue();
        assertThat(onboarded.body().get("company").get("subscriptionEnd").isNull()).isTrue();
        assertThat(login("OPENENDED-ADMIN", temporaryPassword(onboarded)).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("extending the end date gives the company its access back, with the same password")
    void renewalRestoresAccess() {
        Resp onboarded = onboard("RENEWCO", window(today.minusDays(30), today.minusDays(1)));
        String password = temporaryPassword(onboarded);
        assertThat(login("RENEWCO-ADMIN", password).status()).isEqualTo(403);

        Resp renewed = send("PUT", "/api/companies/" + companyId(onboarded), """
                {"companyCode": "RENEWCO", "companyName": "RENEWCO Industries", "status": "ACTIVE",
                 "subscriptionStart": "%s", "subscriptionEnd": "%s"}"""
                .formatted(today.minusDays(30), today.plusDays(30)), platformToken);

        assertThat(renewed.status()).isEqualTo(200);
        assertThat(login("RENEWCO-ADMIN", password).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("a session that is already running ends at its next refresh once the subscription is over")
    void expiryEndsARunningSession() {
        Resp onboarded = onboard("RUNNING", window(today.minusDays(30), today.plusDays(30)));
        Resp login = login("RUNNING-ADMIN", temporaryPassword(onboarded));
        assertThat(login.status()).isEqualTo(200);

        send("PUT", "/api/companies/" + companyId(onboarded), """
                {"companyCode": "RUNNING", "companyName": "RUNNING Industries", "status": "ACTIVE",
                 "subscriptionStart": "%s", "subscriptionEnd": "%s"}"""
                .formatted(today.minusDays(30), today.minusDays(1)), platformToken);

        Resp refreshed = send("POST", "/api/auth/refresh", null, null, login.refreshCookie());
        assertThat(refreshed.status()).isEqualTo(403);
        assertThat(refreshed.body().get("message").asString()).contains("subscription ended");
    }

    @Test
    @DisplayName("a wrong password stays an ordinary failed sign-in - it does not reveal that the subscription is over")
    void wrongPasswordDoesNotRevealTheSubscription() {
        onboard("QUIETCO", window(today.minusDays(30), today.minusDays(1)));

        Resp login = login("QUIETCO-ADMIN", "not-the-password");

        assertThat(login.status()).isEqualTo(401);
        assertThat(login.body().get("message").asString()).isEqualTo("Invalid username or password");
    }

    @Test
    @DisplayName("the platform owner is not tied to any company's subscription")
    void platformOwnerIsNeverCutOff() {
        onboard("EXPIRED2", window(today.minusDays(30), today.minusDays(1)));

        assertThat(login("owner1", PLATFORM_PASSWORD).status()).isEqualTo(200);
    }

    // ---- services ----------------------------------------------------------

    @Test
    @DisplayName("a company onboarded without choosing services gets every service - what every existing company has")
    void noChoiceMeansEveryService() {
        Resp onboarded = onboard("FULLCO", null);
        Resp login = login("FULLCO-ADMIN", temporaryPassword(onboarded));

        assertThat(texts(login.body().get("modules")))
                .containsExactly("ATTENDANCE_AUTOMATION", "CONTRACTORS");
        assertThat(texts(login.body().get("permissions")))
                .containsAll(ATTENDANCE_AUTOMATION_CODES).containsAll(CONTRACTOR_CODES);
        assertThat(send("GET", "/api/contractors", null, accessToken(login)).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("a payroll-only company is not given the permissions of the services it did not buy")
    void payrollOnlyCompanyHoldsNoOptionalPermissions() {
        Resp onboarded = onboard("BASECO", "\"modules\": []");
        Resp login = login("BASECO-ADMIN", temporaryPassword(onboarded));

        assertThat(texts(onboarded.body().get("company").get("modules"))).isEmpty();
        assertThat(texts(login.body().get("modules"))).isEmpty();
        assertThat(texts(login.body().get("permissions")))
                .doesNotContainAnyElementsOf(ATTENDANCE_AUTOMATION_CODES)
                .doesNotContainAnyElementsOf(CONTRACTOR_CODES)
                // The base product is untouched: employees, payroll, leave and hand-kept attendance.
                .contains("EMPLOYEE_CREATE", "PAYROLL_PROCESS", "SALARY_RULE_MANAGE", "LEAVE_APPROVE",
                        "ATTENDANCE_READ", "ATTENDANCE_CORRECT", "ATTENDANCE_UNLOCK", "HOLIDAY_MANAGE",
                        "REPORT_READ", "ROLE_MANAGE");
    }

    @Test
    @DisplayName("the API refuses a payroll-only company the screens of the services it did not buy")
    void payrollOnlyCompanyIsRefusedTheOptionalServices() {
        Resp onboarded = onboard("BASECO2", "\"modules\": []");
        String admin = token("BASECO2-ADMIN", temporaryPassword(onboarded));

        assertThat(send("GET", "/api/contractors", null, admin).status()).isEqualTo(403);
        assertThat(send("GET", "/api/attendance-rules", null, admin).status()).isEqualTo(403);
        assertThat(send("GET", "/api/attendance-policy/rules", null, admin).status()).isEqualTo(403);
        assertThat(send("POST", "/api/attendance/generate",
                "{\"month\": \"2031-03\", \"generatedBy\": \"x\"}", admin).status()).isEqualTo(403);
        assertThat(send("POST", "/api/shifts", """
                {"shiftCode": "X1", "shiftName": "X", "startTime": "09:00", "endTime": "18:00",
                 "workingHours": 8, "breakMinutes": 60, "graceMinutes": 15}""", admin).status()).isEqualTo(403);

        assertThat(send("GET", "/api/employees", null, admin).status()).isEqualTo(200);
        assertThat(send("GET", "/api/salary-rules", null, admin).status()).isEqualTo(200);
        assertThat(send("GET", "/api/shifts", null, admin).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("automated attendance can be bought without contractors")
    void attendanceWithoutContractors() {
        Resp onboarded = onboard("ATTCO", "\"modules\": [\"ATTENDANCE_AUTOMATION\"]");
        String admin = token("ATTCO-ADMIN", temporaryPassword(onboarded));

        assertThat(send("GET", "/api/attendance-rules", null, admin).status()).isEqualTo(200);
        assertThat(send("GET", "/api/contractors", null, admin).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("contractors cannot be bought without automated attendance - their roster and attendance depend on it")
    void contractorsNeedAutomatedAttendance() {
        Resp onboarded = onboard("CONCO", "\"modules\": [\"CONTRACTORS\"]");

        assertThat(onboarded.status()).isEqualTo(400);
        assertThat(onboarded.body().get("message").asString()).contains("Automated attendance");
        assertThat(companyRepository.findByCompanyCode("CONCO")).isEmpty();
    }

    @Test
    @DisplayName("the platform owner can add a service later, and it is there at the company's next sign-in")
    void platformOwnerAddsAServiceLater() {
        Resp onboarded = onboard("GROWCO", "\"modules\": []");
        String password = temporaryPassword(onboarded);
        assertThat(send("GET", "/api/contractors", null, token("GROWCO-ADMIN", password)).status()).isEqualTo(403);

        Resp updated = send("PUT", "/api/companies/" + companyId(onboarded), """
                {"companyCode": "GROWCO", "companyName": "GROWCO Industries", "status": "ACTIVE",
                 "modules": ["ATTENDANCE_AUTOMATION", "CONTRACTORS"]}""", platformToken);

        assertThat(updated.status()).isEqualTo(200);
        assertThat(send("GET", "/api/contractors", null, token("GROWCO-ADMIN", password)).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("a custom role cannot bring back a service the company did not buy")
    void customRoleCannotBringBackAService() {
        Resp onboarded = onboard("ROLECO", "\"modules\": []");
        String admin = token("ROLECO-ADMIN", temporaryPassword(onboarded));
        Resp hired = createEmployee("ROLECO-EMP1", admin);
        long roleId = send("POST", "/api/roles", "{\"name\": \"Site coordinator\"}", admin).body().get("id").asLong();
        send("PUT", "/api/roles/" + roleId + "/permissions",
                "{\"permissionCodes\": [\"CONTRACTOR_READ\", \"REPORT_READ\"]}", admin);
        send("POST", "/api/roles/" + roleId + "/employees/ROLECO-EMP1", null, admin);

        Resp login = login("ROLECO-EMP1", hired.body().get("temporaryPassword").asString());

        // The grant that belongs to the base product works; the contractor one stays switched off.
        assertThat(texts(login.body().get("permissions"))).contains("REPORT_READ").doesNotContain("CONTRACTOR_READ");
        assertThat(send("GET", "/api/contractors", null, accessToken(login)).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("a payroll-only company runs payroll from attendance uploaded by hand, with nothing generated from punches")
    void payrollOnlyCompanyPaysFromUploadedAttendance() {
        seededShift = shiftRepository.save(Shift.builder()
                .shiftCode("GENERAL").shiftName("General")
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0))
                .workingHours(8).breakMinutes(60).graceMinutes(15).overtimeWindowMinutes(240).build());
        Resp onboarded = onboard("PAYCO", "\"modules\": []");
        String admin = token("PAYCO-ADMIN", temporaryPassword(onboarded));
        createEmployee("PAYCO-EMP1", admin);

        Resp uploaded = send("POST", "/api/attendance/bulk-upload", """
                {"userId": "PAYCO-EMP1", "fromDate": "2031-03-01", "toDate": "2031-03-31",
                 "status": "PRESENT", "remarks": "Attendance summary from the client"}""", admin);
        assertThat(uploaded.status()).isEqualTo(200);
        assertThat(uploaded.body().get("daysApplied").asInt()).isEqualTo(26); // March 2031: 31 days, 5 Sundays

        Resp payroll = send("POST", "/api/payroll/generate",
                "{\"employeeId\": \"PAYCO-EMP1\", \"month\": 3, \"year\": 2031}", admin);
        assertThat(payroll.status()).isEqualTo(201);
        assertThat(payroll.body().get("lopDays").asDouble()).isZero();
        assertThat(payroll.body().get("netSalary").asDouble()).isPositive();
    }

    @Test
    @DisplayName("a company created on its own, without an admin, takes the same choices and obeys the same rules")
    void aBareCompanyTakesTheSameChoicesAndRules() {
        Resp created = send("POST", "/api/companies", """
                {"companyCode": "BARECO", "companyName": "Bare Co", "status": "ACTIVE",
                 "modules": ["ATTENDANCE_AUTOMATION"],
                 "subscriptionStart": "2031-04-01", "subscriptionEnd": "2032-03-31"}""", platformToken);

        assertThat(created.status()).isEqualTo(201);
        assertThat(texts(created.body().get("modules"))).containsExactly("ATTENDANCE_AUTOMATION");
        assertThat(created.body().get("subscriptionEnd").asString()).isEqualTo("2032-03-31");

        assertThat(send("POST", "/api/companies", """
                {"companyCode": "BACKCO", "companyName": "Back Co", "status": "ACTIVE",
                 "subscriptionStart": "2031-04-01", "subscriptionEnd": "2031-03-31"}""", platformToken).status())
                .isEqualTo(400);

        long id = created.body().get("id").asLong();
        assertThat(send("PUT", "/api/companies/" + id, """
                {"companyCode": "BARECO", "companyName": "Bare Co", "status": "ACTIVE",
                 "modules": ["CONTRACTORS"]}""", platformToken).status()).isEqualTo(400);
        // The refused update changed nothing.
        assertThat(texts(send("GET", "/api/companies/" + id, null, platformToken).body().get("modules")))
                .containsExactly("ATTENDANCE_AUTOMATION");
    }

    @Test
    @DisplayName("moving a company's end date is audited; saving it again unchanged, or editing something else, is not")
    void subscriptionChangesAreAudited() {
        Resp onboarded = onboard("AUDSUB", window(today.minusDays(30), today.plusDays(30)));
        String path = "/api/companies/" + companyId(onboarded);
        String sameSubscription = window(today.minusDays(30), today.plusDays(30));
        int before = subscriptionChanges().size();

        // A new phone number, and the services written out as the Companies screen always does: no change.
        send("PUT", path, """
                {"companyCode": "AUDSUB", "companyName": "AUDSUB Industries", "status": "ACTIVE", "phone": "9999999999",
                 "modules": ["ATTENDANCE_AUTOMATION", "CONTRACTORS"], %s}""".formatted(sameSubscription), platformToken);
        assertThat(subscriptionChanges()).hasSize(before);

        send("PUT", path, """
                {"companyCode": "AUDSUB", "companyName": "AUDSUB Industries", "status": "ACTIVE",
                 "modules": ["ATTENDANCE_AUTOMATION", "CONTRACTORS"], %s}"""
                .formatted(window(today.minusDays(30), today.plusDays(400))), platformToken);

        assertThat(subscriptionChanges()).hasSize(before + 1)
                .anyMatch(detail -> detail.contains("until=" + today.plusDays(400)));
    }

    @Test
    @DisplayName("the permission check made inside the services agrees with the one at the door")
    void serviceLevelChecksAgreeWithTheDoor() {
        onboard("NOMODS", "\"modules\": []");
        onboard("ALLMODS", null);
        // The company comes with the employee, as it does at sign-in; outside a transaction it would not load.
        Employee payrollOnly = employeeRepository.findWithCompanyByUserId("NOMODS-ADMIN").orElseThrow();
        Employee everything = employeeRepository.findWithCompanyByUserId("ALLMODS-ADMIN").orElseThrow();

        assertThat(authorizationService.employeeCan(payrollOnly, "CONTRACTOR_MANAGE")).isFalse();
        assertThat(authorizationService.employeeCan(payrollOnly, "ATTENDANCE_GENERATE")).isFalse();
        assertThat(authorizationService.employeeCan(payrollOnly, "PAYROLL_PROCESS")).isTrue();
        assertThat(authorizationService.employeeCan(payrollOnly, "ATTENDANCE_CORRECT")).isTrue();
        assertThat(authorizationService.employeeCan(everything, "CONTRACTOR_MANAGE")).isTrue();
        assertThat(authorizationService.employeeCan(everything, "ATTENDANCE_GENERATE")).isTrue();
    }

    // ---- logo --------------------------------------------------------------

    @Test
    @DisplayName("a logo uploaded while onboarding is what the company's own people get back")
    void onboardingStoresTheLogo() {
        Resp onboarded = onboard("LOGOCO", "\"logo\": \"" + base64(PNG) + "\"");
        assertThat(onboarded.status()).isEqualTo(201);

        Resp logo = send("GET", "/api/companies/" + companyId(onboarded) + "/logo", null,
                token("LOGOCO-ADMIN", temporaryPassword(onboarded)));

        assertThat(logo.status()).isEqualTo(200);
        assertThat(logo.body().get("contentType").asString()).isEqualTo("image/png");
        assertThat(logo.body().get("data").asString()).isEqualTo(base64(PNG));
    }

    @Test
    @DisplayName("an SVG logo is accepted as well as a picture")
    void svgLogoIsAccepted() {
        Resp onboarded = onboard("SVGCO", "\"logo\": \"" + base64(SVG) + "\"");

        Resp logo = send("GET", "/api/companies/" + companyId(onboarded) + "/logo", null, platformToken);

        assertThat(logo.body().get("contentType").asString()).isEqualTo("image/svg+xml");
        assertThat(logo.body().get("data").asString()).isEqualTo(base64(SVG));
    }

    @Test
    @DisplayName("a file that is not an image is refused, and the company is not created without it")
    void notAnImageIsRefused() {
        Resp onboarded = onboard("NOTIMG",
                "\"logo\": \"" + base64("%PDF-1.7 not a logo".getBytes(StandardCharsets.UTF_8)) + "\"");

        assertThat(onboarded.status()).isEqualTo(400);
        assertThat(onboarded.body().get("message").asString()).contains("PNG, JPEG, WebP or SVG");
        assertThat(companyRepository.findByCompanyCode("NOTIMG")).isEmpty();
        assertThat(employeeRepository.findByUserId("NOTIMG-ADMIN")).isEmpty();
    }

    @Test
    @DisplayName("a logo over 512 KB is refused")
    void oversizedLogoIsRefused() {
        byte[] tooBig = new byte[512 * 1024 + 1];
        System.arraycopy(PNG, 0, tooBig, 0, PNG.length);

        Resp onboarded = onboard("BIGLOGO", "\"logo\": \"" + base64(tooBig) + "\"");

        assertThat(onboarded.status()).isEqualTo(400);
        assertThat(onboarded.body().get("message").asString()).contains("512 KB");
    }

    @Test
    @DisplayName("a company with no logo answers with nothing rather than an error")
    void noLogoIsNotAnError() {
        Resp onboarded = onboard("PLAINCO", null);

        Resp logo = send("GET", "/api/companies/" + companyId(onboarded) + "/logo", null,
                token("PLAINCO-ADMIN", temporaryPassword(onboarded)));

        assertThat(logo.status()).isEqualTo(204);
    }

    @Test
    @DisplayName("one company cannot read another company's logo")
    void logoIsPrivateToItsCompany() {
        Resp owner = onboard("OWNERCO", "\"logo\": \"" + base64(PNG) + "\"");
        Resp other = onboard("OTHERCO", null);

        Resp logo = send("GET", "/api/companies/" + companyId(owner) + "/logo", null,
                token("OTHERCO-ADMIN", temporaryPassword(other)));

        assertThat(logo.status()).isEqualTo(404);
    }

    @Test
    @DisplayName("the platform owner can replace and remove a logo; the company itself cannot change it")
    void onlyThePlatformOwnerChangesALogo() {
        Resp onboarded = onboard("REBRAND", "\"logo\": \"" + base64(PNG) + "\"");
        String logoPath = "/api/companies/" + companyId(onboarded) + "/logo";
        String admin = token("REBRAND-ADMIN", temporaryPassword(onboarded));
        String replacement = "{\"logo\": \"" + base64(SVG) + "\"}";

        assertThat(send("PUT", logoPath, replacement, admin).status()).isEqualTo(403);
        assertThat(send("DELETE", logoPath, null, admin).status()).isEqualTo(403);

        assertThat(send("PUT", logoPath, replacement, platformToken).status()).isEqualTo(204);
        assertThat(send("GET", logoPath, null, admin).body().get("contentType").asString())
                .isEqualTo("image/svg+xml");

        assertThat(send("DELETE", logoPath, null, platformToken).status()).isEqualTo(204);
        assertThat(send("GET", logoPath, null, admin).status()).isEqualTo(204);
    }

    @Test
    @DisplayName("deleting a company deletes its logo with it")
    void deletingACompanyDeletesItsLogo() {
        long id = send("POST", "/api/companies", """
                {"companyCode": "GONECO", "companyName": "Gone Co", "status": "ACTIVE"}""", platformToken)
                .body().get("id").asLong();
        send("PUT", "/api/companies/" + id + "/logo", "{\"logo\": \"" + base64(PNG) + "\"}", platformToken);
        assertThat(companyLogoRepository.count()).isEqualTo(1);

        assertThat(send("DELETE", "/api/companies/" + id, null, platformToken).status()).isEqualTo(204);

        assertThat(companyLogoRepository.count()).isZero();
    }

    // ---- helpers -----------------------------------------------------------

    /** What each subscription change wrote to the audit trail; the trail is never emptied between tests. */
    private List<String> subscriptionChanges() {
        return auditLogRepository.findAll().stream()
                .filter(entry -> "COMPANY_SUBSCRIPTION_CHANGE".equals(entry.getAction()))
                .map(AuditLog::getDetail)
                .toList();
    }

    private record Resp(int status, JsonNode body, String refreshCookie) {
    }

    /** Onboards {@code code} with an admin named {@code code-ADMIN}; {@code extraFields} is raw JSON members, or null. */
    private Resp onboard(String code, String extraFields) {
        return send("POST", "/api/companies/onboard", """
                {"companyCode": "%s", "companyName": "%s Industries", "adminUserId": "%s-ADMIN",
                 "adminName": "First Admin"%s}"""
                .formatted(code, code, code, extraFields == null ? "" : ", " + extraFields), platformToken);
    }

    private String window(LocalDate start, LocalDate end) {
        return "\"subscriptionStart\": \"" + start + "\", \"subscriptionEnd\": \"" + end + "\"";
    }

    private Resp createEmployee(String userId, String adminToken) {
        Resp created = send("POST", "/api/employees", """
                {"userId": "%s", "employeeCode": "%s", "employeeName": "First Hire",
                 "status": "PERMANENT", "role": "EMPLOYEE",
                 "grossSalary": 20000, "pfBasic": 8000, "medicalAllowance": 1000, "otherAllowance": 0}"""
                .formatted(userId, userId), adminToken);
        assertThat(created.status()).isEqualTo(201);
        return created;
    }

    private static long companyId(Resp onboarded) {
        return onboarded.body().get("company").get("id").asLong();
    }

    private static String temporaryPassword(Resp onboarded) {
        return onboarded.body().get("temporaryPassword").asString();
    }

    private static String accessToken(Resp login) {
        return login.body().get("accessToken").asString();
    }

    private static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static List<String> texts(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asString()));
        return values;
    }

    private Resp login(String username, String password) {
        return send("POST", "/api/auth/login",
                "{\"username\": \"" + username + "\", \"password\": \"" + password + "\"}", null);
    }

    private String token(String username, String password) {
        Resp response = login(username, password);
        if (response.status() != 200) {
            throw new IllegalStateException("Login failed for " + username + ": " + response.body());
        }
        return accessToken(response);
    }

    private Resp send(String method, String path, String json, String bearerToken) {
        return send(method, path, json, bearerToken, null);
    }

    private Resp send(String method, String path, String json, String bearerToken, String refreshCookie) {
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
            if (refreshCookie != null) {
                builder.header("Cookie", refreshCookie);
            }
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode body = response.body() == null || response.body().isBlank()
                    ? null
                    : objectMapper.readTree(response.body());
            // "refreshToken=<value>; Path=..." - only the name=value pair is replayed.
            String cookie = response.headers().firstValue("Set-Cookie")
                    .map(header -> header.substring(0, header.indexOf(';')))
                    .orElse(null);
            return new Resp(response.statusCode(), body, cookie);
        } catch (Exception ex) {
            throw new IllegalStateException(method + " " + path + " failed", ex);
        }
    }

    /**
     * Children before parents, and both before and after each test: the Spring
     * context - and its one H2 database - is shared with every other test class.
     */
    private void clean() {
        employeeCustomRoleRepository.deleteAll();
        customRolePermissionRepository.deleteAll();
        customRoleRepository.deleteAll();
        payrollRepository.deleteAll();
        dailyAttendanceRepository.deleteAll();
        monthlyAttendanceSummaryRepository.deleteAll();
        leaveCreditRepository.deleteAll();
        leaveBalanceRepository.deleteAll();
        holidayRepository.deleteAll();
        salaryRuleRepository.deleteAll();
        attendanceRuleRepository.deleteAll();
        companyLogoRepository.deleteAll();
        employeeRepository.deleteAll();
        companyRepository.deleteAll();
        platformUserRepository.deleteAll();
        if (seededShift != null) {
            shiftRepository.delete(seededShift);
            seededShift = null;
        }
    }
}
