package dev.voxam.exam;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ExamRulesTest {
    @Test void passingBeforeCheckpointDoesNotEndInitialWindow() {
        assertEquals("IN_PROGRESS", ExamRules.next("IN_PROGRESS", 419000, 80, 50, 420, 720));
    }
    @Test void appliesBothDeadlinesAndExtensionThreshold() {
        assertEquals("EVALUATED", ExamRules.next("IN_PROGRESS", 420000, 50, 50, 420, 720));
        assertEquals("EXTENDED", ExamRules.next("IN_PROGRESS", 420000, 42, 50, 420, 720));
        assertEquals("EVALUATED", ExamRules.next("EXTENDED", 450000, 50, 50, 420, 720));
        assertEquals("EVALUATED", ExamRules.next("EXTENDED", 720000, 42, 50, 420, 720));
    }
}
