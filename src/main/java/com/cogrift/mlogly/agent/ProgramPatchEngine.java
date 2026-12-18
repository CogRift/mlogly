package com.cogrift.mlogly.agent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Deterministic bounded line patcher. It preserves the source's newline convention and
 * final-newline bit, and rejects ambiguous/overlapping edits rather than guessing.
 */
public final class ProgramPatchEngine {
    public static final int MAX_EDITS = 256;
    public static final int MAX_LINES = 10_000;
    public static final int MAX_SOURCE_CHARS = 100_000;

    private ProgramPatchEngine() {}

    public record Edit(int startLine, int deleteLineCount, String insertText) {
        public Edit {
            if (startLine < 0) throw new IllegalArgumentException("startLine must be non-negative");
            if (deleteLineCount < 0) throw new IllegalArgumentException("deleteLineCount must be non-negative");
            if (insertText == null) throw new IllegalArgumentException("insertText must be a string");
        }
    }

    public record Result(String source, int originalLineCount, int resultingLineCount,
                         int insertedLineCount, int deletedLineCount, boolean changed) {}

    public static Result apply(String source, List<Edit> edits) {
        if (source == null) throw new IllegalArgumentException("source must be a string");
        if (source.length() > MAX_SOURCE_CHARS) {
            throw new IllegalArgumentException("source exceeds maxCodeChars");
        }
        if (edits == null || edits.isEmpty()) throw new IllegalArgumentException("edits must not be empty");
        if (edits.size() > MAX_EDITS) throw new IllegalArgumentException("too many patch edits");

        String separator = detectSeparator(source);
        boolean finalNewline = endsWithSeparator(source);
        List<String> lines = splitLines(source, finalNewline);
        int originalLineCount = lines.size();
        if (originalLineCount > MAX_LINES) {
            throw new IllegalArgumentException("source exceeds maxProgramLines");
        }

        List<Edit> ordered = new ArrayList<>(edits);
        ordered.sort(Comparator.comparingInt(Edit::startLine));

        int previousEnd = -1;
        int previousStart = -1;
        int inserted = 0;
        int deleted = 0;
        for (Edit edit : ordered) {
            if (edit.startLine() > originalLineCount) {
                throw new IllegalArgumentException("startLine exceeds source line count");
            }
            if (edit.deleteLineCount() > originalLineCount - edit.startLine()) {
                throw new IllegalArgumentException("deleteLineCount extends beyond source line count");
            }
            if (edit.startLine() < previousEnd || edit.startLine() == previousStart) {
                throw new IllegalArgumentException("patch edits overlap or share an ambiguous insertion point");
            }
            previousStart = edit.startLine();
            previousEnd = edit.startLine() + edit.deleteLineCount();
            int insertCount = splitInsertedLines(edit.insertText()).size();
            if (edit.deleteLineCount() == 0 && insertCount == 0) {
                throw new IllegalArgumentException("patch edit must insert or delete at least one line");
            }
            inserted += insertCount;
            deleted += edit.deleteLineCount();
        }

        // Apply in descending order so earlier line coordinates remain stable.
        for (int i = ordered.size() - 1; i >= 0; i--) {
            Edit edit = ordered.get(i);
            List<String> replacement = splitInsertedLines(edit.insertText());
            for (int n = 0; n < edit.deleteLineCount(); n++) {
                lines.remove(edit.startLine());
            }
            lines.addAll(edit.startLine(), replacement);
            if (lines.size() > MAX_LINES) {
                throw new IllegalArgumentException("patched program exceeds maxProgramLines");
            }
        }

        String result = String.join(separator, lines) + (finalNewline && !lines.isEmpty() ? separator : "");
        if (result.length() > MAX_SOURCE_CHARS) {
            throw new IllegalArgumentException("patched program exceeds maxCodeChars");
        }
        return new Result(result, originalLineCount, lines.size(), inserted, deleted, !result.equals(source));
    }

    private static List<String> splitLines(String source, boolean trailingNewline) {
        if (source.isEmpty()) return new ArrayList<>();
        String[] parts = source.split("\\r\\n|\\r|\\n", -1);
        int length = parts.length - (trailingNewline ? 1 : 0);
        List<String> result = new ArrayList<>(length);
        for (int i = 0; i < length; i++) result.add(parts[i]);
        return result;
    }

    private static List<String> splitInsertedLines(String text) {
        if (text.isEmpty()) return List.of();
        boolean trailingNewline = endsWithSeparator(text);
        String[] parts = text.split("\\r\\n|\\r|\\n", -1);
        int length = parts.length - (trailingNewline ? 1 : 0);
        List<String> result = new ArrayList<>(length);
        for (int i = 0; i < length; i++) result.add(parts[i]);
        return result;
    }

    private static String detectSeparator(String source) {
        int lf = source.indexOf('\n');
        int cr = source.indexOf('\r');
        if (lf < 0 && cr < 0) return "\n";
        if (cr >= 0 && (lf < 0 || cr < lf)) {
            return cr + 1 < source.length() && source.charAt(cr + 1) == '\n' ? "\r\n" : "\r";
        }
        return lf > 0 && source.charAt(lf - 1) == '\r' ? "\r\n" : "\n";
    }

    private static boolean endsWithSeparator(String source) {
        return source.endsWith("\n") || source.endsWith("\r");
    }
}
