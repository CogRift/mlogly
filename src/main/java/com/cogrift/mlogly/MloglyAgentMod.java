package com.cogrift.mlogly;

import arc.ApplicationListener;
import arc.Core;
import arc.Events;
import arc.files.Fi;
import arc.util.CommandHandler;
import arc.util.Log;
import com.cogrift.mlogly.agent.AgentHttpServer;
import com.cogrift.mlogly.agent.AgentTraceBuffer;
import com.cogrift.mlogly.testing.HeadlessTestFixtures;
import com.cogrift.mlogly.ui.LogicEditorBridge;
import mindustry.core.Version;
import mindustry.game.EventType.ClientLoadEvent;
import mindustry.mod.Mod;

import java.io.IOException;
import java.nio.file.Path;

public final class MloglyAgentMod extends Mod {
    private AgentHttpServer agentServer;
    private AgentTraceBuffer traceBuffer;
    private GameIdentity identity;
    private String state = "not-started";
    private String failureCode = "";
    private int boundPort = -1;

    @Override
    public void init() {
        identity = new GameIdentity(
            Version.number,
            Version.build,
            Version.revision,
            Version.type,
            Version.modifier,
            Version.commitHash
        );

        if (!TargetBuild.matches(Version.number, Version.build, Version.revision)) {
            state = "unsupported-game-build";
            Log.err("[Mlogly] Agent disabled: expected @, running @",
                TargetBuild.expected(), identity.displayVersion());
            return;
        }

        Events.on(ClientLoadEvent.class, event -> LogicEditorBridge.install(
            () -> state,
            () -> agentServer == null ? "" : agentServer.agentApiUrl()
        ));

        try {
            int port = configuredPort();
            Fi tokenFile = getConfigFolder().child("agent.token");
            String token = AgentTokenStore.loadOrCreate(Path.of(tokenFile.absolutePath()));

            Fi traceHistory = getConfigFolder().child("trace-history.json");
            traceBuffer = new AgentTraceBuffer(Path.of(traceHistory.absolutePath()));
            Fi operationJournal = getConfigFolder().child("operation-journal.json");
            agentServer = new AgentHttpServer(port, token, identity, traceBuffer,
                Path.of(operationJournal.absolutePath()));
            agentServer.start();
            boundPort = agentServer.port();
            state = "ready";

            Core.app.addListener(new ApplicationListener() {
                @Override
                public void update() {
                    if (traceBuffer != null) traceBuffer.sample();
                }

                @Override
                public void dispose() {
                    closeServer();
                }
            });

            Log.info("[Mlogly] Agent API ready: @ (bootstrap: @, WebSocket events: @, Bearer token file: @)",
                agentServer.agentApiUrl(), agentServer.baseUrl(), agentServer.webSocketUrl(), tokenFile.absolutePath());
        } catch (IOException | RuntimeException failure) {
            state = "failed";
            failureCode = failure.getClass().getSimpleName();
            Log.err("[Mlogly] Agent bootstrap failed closed: @", failure);
            closeServer();
        }
    }

    @Override
    public void registerServerCommands(CommandHandler handler) {
        if ("1".equals(System.getenv("MLOGLY_TEST_FIXTURES"))) {
            handler.register(
                "mlogly-agent-test-fixture",
                "Create a deterministic processor and memory fixture for the headless conformance test.",
                args -> {
                    try {
                        HeadlessTestFixtures.Fixture fixture = HeadlessTestFixtures.createProcessorMemoryWorld();
                        Log.info("[MLOGLY_TEST_FIXTURE] microProcessorId=@ memoryCellId=@ logicProcessorId=@ memoryBankId=@",
                            fixture.microProcessorId(), fixture.memoryCellId(),
                            fixture.logicProcessorId(), fixture.memoryBankId());
                    } catch (RuntimeException failure) {
                        Log.err("[MLOGLY_TEST_FIXTURE] creation failed: @", failure);
                    }
                }
            );
        }

        handler.register(
            "mlogly-agent-status",
            "Display Mlogly Agent provider status.",
            args -> Log.info(
                "[Mlogly] provider=@ version=@ state=@ game=@ bind=127.0.0.1 port=@ failure=@",
                AgentHttpServer.PROVIDER_ID,
                AgentHttpServer.PROVIDER_VERSION,
                state,
                identity == null ? "unknown" : identity.displayVersion(),
                boundPort,
                failureCode.isEmpty() ? "none" : failureCode
            )
        );
    }

    private static int configuredPort() {
        String configured = System.getenv("MLOGLY_AGENT_PORT");
        if (configured == null || configured.isBlank()) return 8769;

        try {
            int port = Integer.parseInt(configured);
            if (port < 1024 || port > 65535) {
                throw new IllegalArgumentException("MLOGLY_AGENT_PORT must be between 1024 and 65535");
            }
            return port;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("MLOGLY_AGENT_PORT must be an integer", invalid);
        }
    }

    private void closeServer() {
        if (agentServer != null) {
            agentServer.close();
            agentServer = null;
        }
        if (traceBuffer != null) {
            traceBuffer.close();
            traceBuffer = null;
        }
    }
}
