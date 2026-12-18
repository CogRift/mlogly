package com.cogrift.mlogly.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ProgramPatchEngineTest {
    @Test
    void insertsAndReplacesLinesWithoutChangingCrLfOrFinalNewline() {
        var result = ProgramPatchEngine.apply("set a 1\r\nset b 2\r\n",
            List.of(
                new ProgramPatchEngine.Edit(0, 1, "set a 3"),
                new ProgramPatchEngine.Edit(2, 0, "print a")
            ));

        assertEquals("set a 3\r\nset b 2\r\nprint a\r\n", result.source());
        assertEquals(2, result.originalLineCount());
        assertEquals(3, result.resultingLineCount());
        assertEquals(2, result.insertedLineCount());
        assertEquals(1, result.deletedLineCount());
        assertTrue(result.changed());
    }

    @Test
    void appliesEditsFromBottomToTop() {
        var result = ProgramPatchEngine.apply("a\nb\nc\nd",
            List.of(
                new ProgramPatchEngine.Edit(0, 1, "A"),
                new ProgramPatchEngine.Edit(3, 1, "D")
            ));
        assertEquals("A\nb\nc\nD", result.source());
    }

    @Test
    void supportsAppendingToEmptySource() {
        var result = ProgramPatchEngine.apply("", List.of(new ProgramPatchEngine.Edit(0, 0, "set x 1")));
        assertEquals("set x 1", result.source());
    }

    @Test
    void supportsDeletingAllLines() {
        var result = ProgramPatchEngine.apply("a\nb\n", List.of(new ProgramPatchEngine.Edit(0, 2, "")));
        assertEquals("", result.source());
        assertEquals(2, result.deletedLineCount());
    }

    @Test
    void rejectsOverlappingOrAmbiguousEdits() {
        assertThrows(IllegalArgumentException.class, () -> ProgramPatchEngine.apply("a\nb\nc",
            List.of(
                new ProgramPatchEngine.Edit(0, 2, "x"),
                new ProgramPatchEngine.Edit(1, 1, "y")
            )));
        assertThrows(IllegalArgumentException.class, () -> ProgramPatchEngine.apply("a\nb",
            List.of(
                new ProgramPatchEngine.Edit(1, 0, "x"),
                new ProgramPatchEngine.Edit(1, 0, "y")
            )));
    }

    @Test
    void rejectsOutOfRangeEditsAndNoOps() {
        assertThrows(IllegalArgumentException.class,
            () -> ProgramPatchEngine.apply("a", List.of(new ProgramPatchEngine.Edit(2, 0, "b"))));
        assertThrows(IllegalArgumentException.class,
            () -> ProgramPatchEngine.apply("a", List.of(new ProgramPatchEngine.Edit(0, 0, ""))));
    }

    @Test
    void rejectsSourceWithTooManyLinesEvenWhenNoLinesAreInserted() {
        String source = ("x\n").repeat(ProgramPatchEngine.MAX_LINES + 1);
        assertThrows(IllegalArgumentException.class, () -> ProgramPatchEngine.apply(source,
            List.of(new ProgramPatchEngine.Edit(0, 1, "y"))));
    }

    @Test
    void rejectsOversizedPatchSetsAndResultingPrograms() {
        var tooMany = java.util.Collections.nCopies(ProgramPatchEngine.MAX_EDITS + 1,
            new ProgramPatchEngine.Edit(0, 0, "x"));
        assertThrows(IllegalArgumentException.class, () -> ProgramPatchEngine.apply("", tooMany));
        assertThrows(IllegalArgumentException.class, () -> ProgramPatchEngine.apply("a",
            List.of(new ProgramPatchEngine.Edit(0, 1, "x".repeat(ProgramPatchEngine.MAX_SOURCE_CHARS + 1)))));
    }
}
