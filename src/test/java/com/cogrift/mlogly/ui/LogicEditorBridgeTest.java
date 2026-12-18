package com.cogrift.mlogly.ui;

import mindustry.Vars;
import mindustry.logic.GlobalVars;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LogicEditorBridgeTest {
    private GlobalVars previousLogicVars;

    @BeforeEach
    void initializeAssemblerGlobals() {
        previousLogicVars = Vars.logicVars;
        Vars.logicVars = new GlobalVars();
    }

    @AfterEach
    void restoreAssemblerGlobals() {
        Vars.logicVars = previousLogicVars;
    }

    @Test
    void validatesProgramUsingMindustryNativeAssembler() {
        LogicEditorBridge.Validation result = LogicEditorBridge.validate("set mlogly_value 1", false);

        assertTrue(result.valid(), result.summary());
        assertEquals(1, result.statementCount());
        assertEquals(0, result.invalidStatementCount());
        assertTrue(result.instructionCount() > 0);
    }

    @Test
    void rejectsUnknownStatementInsteadOfCallingItValid() {
        LogicEditorBridge.Validation result = LogicEditorBridge.validate("mlogly_command_that_does_not_exist", false);

        assertFalse(result.valid());
        assertEquals(1, result.invalidStatementCount());
        assertTrue(result.summary().contains("INVALID"));
    }

    @Test
    void enforcesEditorSourceSizeLimitBeforeParsing() {
        LogicEditorBridge.Validation result = LogicEditorBridge.validate("x".repeat(100_001), false);

        assertFalse(result.valid());
        assertEquals(0, result.statementCount());
        assertTrue(result.diagnostic().contains("100000"));
    }
}
