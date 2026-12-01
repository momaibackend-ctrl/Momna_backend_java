package com.momna.modules.medicalsafety.application;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * MOMNA-1361 (Product decision 01.12.2026): the calendar shows the «After sex» toggle only in the periods whose
 * bleeding entry has it, and only when the birth year makes 18 certain; the server accepts POSTCOITAL_BLEED on
 * the same rule.
 */
class MedicalSafetyAfterSexToggleTest {
    private static final int YEAR = 2026;

    @Test
    void theToggleNeedsItsPeriodAndEighteenCertainByBirthYear() {
        for (var period : List.of("MENARCHE", "CYCLE", "PLANNING", "PERIMENOPAUSE")) {
            assertTrue(MedicalSafetyApplicationService.afterSexToggle(period, 2007, YEAR), period);
            assertTrue(MedicalSafetyApplicationService.afterSexToggle(period, 1980, YEAR), period);
            assertFalse(MedicalSafetyApplicationService.afterSexToggle(period, 2008, YEAR), period + ": 17 or 18");
            assertFalse(MedicalSafetyApplicationService.afterSexToggle(period, null, YEAR), period + ": no year");
        }
        for (var period : List.of("PREGNANCY", "POSTPARTUM", "MENOPAUSE")) {
            assertFalse(MedicalSafetyApplicationService.afterSexToggle(period, 1980, YEAR), period + " has no toggle");
        }
        assertFalse(MedicalSafetyApplicationService.afterSexToggle(null, 1980, YEAR), "no period");
    }
}
