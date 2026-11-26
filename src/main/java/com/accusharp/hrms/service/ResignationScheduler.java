package com.accusharp.hrms.service;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/**
 * Makes resignations take effect the day after the last working day: shortly after
 * midnight, and once at start-up so a day the server was down is not missed. The day is
 * the server's - see Fable-Finding D-09 on the server clock.
 */
@Component
@RequiredArgsConstructor
public class ResignationScheduler {

    private final ResignationService resignationService;

    @Scheduled(cron = "0 15 0 * * *")
    public void nightly() {
        resignationService.finalizeDueResignations(LocalDate.now());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void atStartUp() {
        resignationService.finalizeDueResignations(LocalDate.now());
    }
}
