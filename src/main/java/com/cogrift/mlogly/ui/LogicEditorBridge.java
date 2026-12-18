package com.cogrift.mlogly.ui;

import arc.Core;
import arc.scene.ui.Label;
import mindustry.Vars;
import mindustry.logic.LAssembler;
import mindustry.logic.LExecutor;
import mindustry.logic.LStatement;
import mindustry.logic.LStatements;
import mindustry.logic.LogicDialog;
import mindustry.ui.dialogs.BaseDialog;

import java.lang.reflect.Field;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Adds a small, non-invasive Mlogly integration surface to Mindustry's built-in LogicDialog.
 * It never executes edited code and never mutates the editor buffer.
 */
public final class LogicEditorBridge {
    private static final String BUTTON_NAME = "mlogly-agent-bridge";
    private static final int MAX_EDITOR_CODE_CHARS = 100_000;
    private static volatile boolean installed;

    private LogicEditorBridge() {}

    public static void install(Supplier<String> providerStatus, Supplier<String> apiEndpoint) {
        if (Vars.headless || Vars.ui == null || Vars.ui.logic == null || installed) return;
        Objects.requireNonNull(providerStatus, "providerStatus");
        Objects.requireNonNull(apiEndpoint, "apiEndpoint");

        LogicDialog editor = Vars.ui.logic;
        editor.shown(() -> {
            if (editor.buttons.find(BUTTON_NAME) != null) return;
            editor.buttons.button("Mlogly", () -> showBridge(editor, providerStatus, apiEndpoint))
                .size(160f, 64f)
                .name(BUTTON_NAME);
        });
        installed = true;
    }

    private static void showBridge(LogicDialog editor, Supplier<String> providerStatus,
                                   Supplier<String> apiEndpoint) {
        BaseDialog dialog = new BaseDialog("Mlogly Agent");
        dialog.cont.defaults().left().growX();

        String endpoint = safeValue(apiEndpoint);
        dialog.cont.add("Provider: " + safeValue(providerStatus)).left().pad(6f).row();
        dialog.cont.add("Agent API: " + (endpoint.isBlank() ? "unavailable" : endpoint))
            .left().pad(6f).row();
        dialog.cont.add("The bridge validates and exports the editor buffer; it does not run it.")
            .wrap().left().pad(6f).row();

        Label validation = dialog.cont.add("Validation: not run").left().pad(6f).wrap().get();
        dialog.cont.button("Validate current program", () -> {
            Validation result = validate(editor.canvas.save(), editorPrivilege(editor));
            validation.setText(result.summary());
        }).width(300f).pad(6f).row();

        dialog.cont.button("Copy current program", () -> {
            Core.app.setClipboardText(editor.canvas.save());
            validation.setText("Current program copied to clipboard.");
        }).width(300f).pad(6f).row();

        if (!endpoint.isBlank()) {
            dialog.cont.button("Copy Agent API endpoint", () -> {
                Core.app.setClipboardText(endpoint);
                validation.setText("Agent API endpoint copied to clipboard.");
            }).width(300f).pad(6f).row();
        }

        dialog.addCloseButton();
        dialog.show();
    }

    private static boolean editorPrivilege(LogicDialog editor) {
        try {
            Field field = LogicDialog.class.getDeclaredField("privileged");
            field.setAccessible(true);
            return field.getBoolean(editor);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            // Conservative fallback: non-privileged validation is safer than silently granting syntax access.
            return false;
        }
    }

    private static String safeValue(Supplier<String> supplier) {
        try {
            String value = supplier.get();
            return value == null ? "" : value;
        } catch (RuntimeException unavailable) {
            return "unavailable";
        }
    }

    public static Validation validate(String code, boolean privileged) {
        if (code == null) code = "";
        if (code.length() > MAX_EDITOR_CODE_CHARS) {
            return new Validation(false, 0, 0, 0,
                "Source exceeds " + MAX_EDITOR_CODE_CHARS + " characters.");
        }

        int sourceLines = code.isEmpty() ? 0 : code.split("\\r\\n|\\r|\\n", -1).length;
        if (sourceLines > LExecutor.maxInstructions + 1) {
            return new Validation(false, 0, 0, 0,
                "Source exceeds Mindustry's instruction limit of " + LExecutor.maxInstructions + ".");
        }

        try {
            arc.struct.Seq<LStatement> statements = LAssembler.read(code, privileged);
            int invalid = 0;
            for (LStatement statement : statements) {
                if (statement instanceof LStatements.InvalidStatement) invalid++;
            }
            if (invalid > 0) {
                return new Validation(false, statements.size, 0, invalid,
                    invalid + " statement(s) were rejected by Mindustry's parser.");
            }

            LAssembler assembler = LAssembler.assemble(code, privileged);
            int instructions = assembler.instructions == null ? 0 : assembler.instructions.length;
            return new Validation(true, statements.size, instructions, 0,
                "Valid MLOG program: " + statements.size + " statement(s), "
                    + instructions + " instruction(s).");
        } catch (RuntimeException failure) {
            String message = failure.getMessage();
            if (message == null || message.isBlank()) message = failure.getClass().getSimpleName();
            if (message.length() > 240) message = message.substring(0, 240);
            return new Validation(false, 0, 0, 1, "Assembly failed: " + message);
        }
    }

    public record Validation(boolean valid, int statementCount, int instructionCount,
                             int invalidStatementCount, String diagnostic) {
        public String summary() {
            return (valid ? "VALID — " : "INVALID — ") + diagnostic;
        }
    }
}
