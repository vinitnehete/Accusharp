package com.accusharp.hrms;

import com.accusharp.hrms.entity.CompanyModulesConverter;
import com.accusharp.hrms.enums.CompanyModule;
import com.accusharp.hrms.exception.BusinessRuleException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The optional services a company can buy: which permissions each one carries, and how the choice is stored. */
class CompanyModuleTest {

    private final CompanyModulesConverter converter = new CompanyModulesConverter();

    @Test
    @DisplayName("a permission belongs to the service it is sold with, and to none when it is part of the base product")
    void permissionBelongsToItsService() {
        assertThat(CompanyModule.of("CONTRACTOR_MANAGE")).isEqualTo(CompanyModule.CONTRACTORS);
        assertThat(CompanyModule.of("ATTENDANCE_GENERATE")).isEqualTo(CompanyModule.ATTENDANCE_AUTOMATION);
        assertThat(CompanyModule.of("SHIFT_SCHEDULE_MANAGE")).isEqualTo(CompanyModule.ATTENDANCE_AUTOMATION);

        // Payroll, and the attendance kept by hand that it is paid from, are never switched off.
        assertThat(CompanyModule.of("PAYROLL_PROCESS")).isNull();
        assertThat(CompanyModule.of("ATTENDANCE_CORRECT")).isNull();
        assertThat(CompanyModule.of("COMPANY_CREATE")).isNull();
    }

    @Test
    @DisplayName("contractors need automated attendance; every other combination is allowed")
    void contractorsNeedAutomatedAttendance() {
        assertThatCode(() -> CompanyModule.validate(Set.of())).doesNotThrowAnyException();
        assertThatCode(() -> CompanyModule.validate(Set.of(CompanyModule.ATTENDANCE_AUTOMATION)))
                .doesNotThrowAnyException();
        assertThatCode(() -> CompanyModule.validate(EnumSet.allOf(CompanyModule.class))).doesNotThrowAnyException();

        assertThatThrownBy(() -> CompanyModule.validate(Set.of(CompanyModule.CONTRACTORS)))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("Automated attendance");
    }

    @Test
    @DisplayName("no choice and an empty choice are stored differently: nothing chosen is every service, empty is none")
    void nullAndEmptyAreStoredApart() {
        assertThat(converter.convertToDatabaseColumn(null)).isNull();
        assertThat(converter.convertToEntityAttribute(null)).isNull();

        assertThat(converter.convertToDatabaseColumn(Set.of())).isEmpty();
        assertThat(converter.convertToEntityAttribute("")).isEmpty();
    }

    @Test
    @DisplayName("a choice is stored as readable names and read back as the same set")
    void choiceRoundTrips() {
        Set<CompanyModule> both = EnumSet.allOf(CompanyModule.class);

        assertThat(converter.convertToDatabaseColumn(both)).isEqualTo("ATTENDANCE_AUTOMATION,CONTRACTORS");
        assertThat(converter.convertToEntityAttribute("ATTENDANCE_AUTOMATION,CONTRACTORS")).isEqualTo(both);
        assertThat(converter.convertToEntityAttribute("ATTENDANCE_AUTOMATION"))
                .containsExactly(CompanyModule.ATTENDANCE_AUTOMATION);
    }
}
