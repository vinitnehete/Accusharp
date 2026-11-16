package com.accusharp.hrms.entity;

import com.accusharp.hrms.enums.CompanyModule;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A company's chosen services as one text column,
 * {@code "ATTENDANCE_AUTOMATION,CONTRACTORS"} - the same shape, and for the same
 * reason, as {@link WeekOffDaysConverter}: it comes back with the company row
 * that was being read anyway, and nothing queries by service.
 *
 * <p>Null and empty are different. Null is a company nobody has made a choice
 * for - every company that existed before services did - and reads as every
 * service (see {@link Company#getModules()}). An empty string is a choice: the
 * base product and nothing more.
 */
@Converter
public class CompanyModulesConverter implements AttributeConverter<Set<CompanyModule>, String> {

    private static final String SEPARATOR = ",";

    @Override
    public String convertToDatabaseColumn(Set<CompanyModule> modules) {
        // Sorted by name, so one choice is always stored as one value.
        return modules == null ? null
                : modules.stream().map(Enum::name).sorted().collect(Collectors.joining(SEPARATOR));
    }

    @Override
    public Set<CompanyModule> convertToEntityAttribute(String stored) {
        if (stored == null) {
            return null;
        }
        return Arrays.stream(stored.split(SEPARATOR))
                .map(String::trim)
                .filter(name -> !name.isEmpty())
                .map(CompanyModule::valueOf)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(CompanyModule.class)));
    }
}
