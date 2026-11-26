package com.accusharp.hrms.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.LocalDate;

/** Recording a resignation: the last day the employee works, and why they are leaving. */
@Data
public class ResignationRequest {

    /** May be in the past, today, or ahead (a notice period). */
    @NotNull
    private LocalDate lastWorkingDay;

    @Size(max = 500)
    private String reason;
}
