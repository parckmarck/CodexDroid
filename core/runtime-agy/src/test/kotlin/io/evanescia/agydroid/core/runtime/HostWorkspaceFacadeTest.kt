package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.agent.engine.AgentSessionEngine
import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.facade.AuthMode
import io.evanescia.agydroid.core.agent.facade.HostWorkspaceFacade
import io.evanescia.agydroid.core.agent.facade.LocalBinaryHostFacade
import io.evanescia.agydroid.core.agent.facade.LocalRuntimeHostFacade
import io.evanescia.agydroid.core.agent.facade.LocalWorkspaceSettings
import io.evanescia.agydroid.core.agent.facade.OAuthLoginFlowState
import io.evanescia.agydroid.core.agent.model.ConfigOptionChoice
import io.evanescia.agydroid.core.agent.model.ConfigOptionItem
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.agent.model.StopOutcome
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.codex.client.CodexSessionStateReducer
import io.evanescia.agydroid.core.codex.protocol.CodexThread
import io.evanescia.agydroid.core.acp.protocol.SessionInfoItem
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import io.evanescia.agydroid.core.runtime.codex.CodexAuthManager
import io.evanescia.agydroid.core.runtime.codex.CodexAuthMode
import io.evanescia.agydroid.core.runtime.codex.CodexLocalAuthHostFacade
import io.evanescia.agydroid.core.runtime.codex.CodexLocalBinaryHostFacade
import io.evanescia.agydroid.core.runtime.codex.CodexModelHostFacade
import io.evanescia.agydroid.core.runtime.codex.CodexRemoteAuthHostFacade
import io.evanescia.agydroid.core.runtime.codex.CodexRuntimeInstaller
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.reflect.Proxy
import java.nio.file.Files

class HostWorkspaceFacadeTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths.fromAppDataDir(temp.root, "/system/lib64") }
    private val store = InMemoryRuntimeSecretStore()
    private val manager by lazy { AgyBinaryManager(paths, store, smokeTester = scriptSmokeTester(paths)) }
    private val engine by lazy {
        AgyAcpEngine(paths, ProotCommandBuilder(paths), store, manager, primaryAbiProvider = { "x86_64" })
    }
    private val binary by lazy { AgyLocalBinaryHostFacade(manager) { engine.disconnect("rollback") } }
    private val kind = EngineKind.AGY_LOCAL
    private val localKind = EngineKind.CODEX_LOCAL
    private val remoteKind = EngineKind.CODEX_REMOTE
    private var bootstrapInstalled = true

    // Only the Android services are stubbed. Auth, model selection, storage and the controller are real.
    private inline fun <reified T> platformStub(crossinline read: (String) -> Any): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            read(method.name)
        } as T

    private fun host(profile: ProductProfile = ProductProfile.STUDIO_DUAL_ENGINE): HostWorkspaceFacade {
        val engines = mutableListOf<HostEngineBinding>()
        val binaries = mutableMapOf<EngineKind, LocalBinaryHostFacade>()
        lateinit var facade: HostWorkspaceFacade
        if (profile == ProductProfile.STUDIO_DUAL_ENGINE) {
            val auth = AgyAuthManager(paths, store, persistentSessionController = engine,
                hasOtherReadyEngine = { facade.isEngineReady(localKind) || facade.isEngineReady(remoteKind) })
            engines += HostEngineBinding(engine, AgyAuthHostFacade(auth, store),
                AgyModelHostFacade(auth, store) { listOf("live", "cli") })
            binaries[kind] = binary
        }
        if (profile != ProductProfile.CODEX_REMOTE_ONLY) {
            val auth = CodexAuthManager(paths, store)
            val local = CodexAppServerEngine(localKind, secretStore = store,
                onAccountLoginCompleted = { auth.onAccountLoginCompleted(it) })
            engines += HostEngineBinding(local,
                CodexLocalAuthHostFacade(auth, local, store) { paths.defaultWorkspaceDir.path },
                CodexModelHostFacade(local, store))
            binaries[localKind] = CodexLocalBinaryHostFacade(CodexRuntimeInstaller(paths, store), paths, store) {
                local.disconnect("mutate")
            }
        }
        lateinit var remoteAuth: CodexRemoteAuthHostFacade
        val remote = CodexAppServerEngine(remoteKind, secretStore = store,
            onAccountLoginCompleted = { remoteAuth.onAccountLoginCompleted(it) })
        remoteAuth = CodexRemoteAuthHostFacade(remote)
        engines += HostEngineBinding(remote, remoteAuth, CodexModelHostFacade(remote, store))
        val runtime = if (binaries.isEmpty()) null else platformStub<LocalRuntimeHostFacade> { method ->
            when (method) {
                "isBootstrapInstalled" -> bootstrapInstalled
                "getBinaries" -> binaries
                "workspaceSettings" -> LocalWorkspaceSettings(false, false, false, paths.defaultWorkspaceDir.path, "/sdcard")
                else -> error("Unexpected runtime call: $method")
            }
        }
        facade = MultiEngineHostWorkspaceFacade(profile, store, engines,
            deviceControl = platformStub { error("Unexpected device call: $it") }, localRuntime = runtime)
        return facade
    }

    private fun installLocalCodex() {
        store.codexAuthModeName = "CHATGPT_DEVICE_CODE"
        paths.codexBinary.parentFile!!.mkdirs()
        for (file in listOf(paths.codexBinary, paths.codexCodeModeHostBinary)) {
            file.writeText("fixture")
            assertTrue(file.setExecutable(true))
        }
    }

    @Test fun coldStartRestoresReadyRemoteOrFallsBackToFirstReadyEngine() = runTest {
        val profiles = listOf(ProductProfile.CODEX_STANDALONE_FULL, ProductProfile.STUDIO_DUAL_ENGINE)
        store.codexRemoteEndpointUrl = "wss://dev.example/rpc"
        store.codexRemoteBearerToken = "capability"
        store.lastActiveEngineKind = "REMOVED_ENGINE"
        for (profile in profiles) {
            assertEquals(remoteKind, host(profile).engineOrchestrator.activeEngine.value.kind)
        }
        installLocalCodex()
        for (profile in profiles) {
            store.lastActiveEngineKind = null
            store.onboardingCompleted = false
            val router = host(profile).engineOrchestrator
            assertEquals(localKind, router.activeEngine.value.kind)
            router.switchTo(remoteKind).getOrThrow()
            assertEquals(remoteKind.name, store.lastActiveEngineKind)
            assertEquals(remoteKind, host(profile).engineOrchestrator.activeEngine.value.kind)
            store.onboardingCompleted = true
            assertEquals(remoteKind, host(profile).engineOrchestrator.activeEngine.value.kind)
        }
        store.codexRemoteBearerToken = null
        assertEquals(localKind, host().engineOrchestrator.activeEngine.value.kind)
    }

    @Test fun isolatedLogoutsPreserveOtherReadyEnginesAndOnboarding() = runTest {
        val host = host()
        host.onboardingCompleted = true
        val endpoint = host.engineOrchestrator.engineFor(remoteKind)!!.remoteEndpointCapability!!
        endpoint.configureEndpoint("wss://dev.example", "capability", "/work").getOrThrow()
        installLocalCodex()
        assertTrue(host.authFor(localKind).logoutDetailed().localPurgeVerified)
        assertTrue(host.isEngineReady(remoteKind))
        assertTrue(host().isEngineReady(remoteKind))
        assertEquals("capability", store.codexRemoteBearerToken)
        assertFalse(host.isEngineReady(localKind))
        val agy = host.authFor(kind)
        agy.configureApiKey("gemini-fixture-test", false)
        assertTrue(agy.logoutDetailed().localPurgeVerified)
        assertTrue(host.isOnboardingSatisfied())
        endpoint.clearEndpoint()
        assertNull(store.codexRemoteBearerToken)
        assertFalse(host.isEngineReady(remoteKind))
        installLocalCodex()
        agy.configureApiKey("gemini-fixture-test", false)
        assertTrue(agy.logoutDetailed().localPurgeVerified)
        assertTrue(host.isOnboardingSatisfied())
    }

    @Test fun wipeForgetsBothLocalCachesAndOnlyAllowlistedCodexDirectories() = runTest {
        val local = CodexSessionStateReducer()
        val remote = CodexSessionStateReducer()
        val router = EngineOrchestrator(listOf(engine, CodexAppServerEngine(localKind, reducer = local),
            CodexAppServerEngine(remoteKind, reducer = remote)), remoteKind)
        engine.repository.updateAvailableSessions(listOf(SessionInfoItem("agy")))
        local.onSessionsListed(listOf(CodexThread("local")))
        remote.onSessionsListed(listOf(CodexThread("remote")))
        paths.codexHomeDir.mkdirs()
        paths.codexAuthFile.writeText("auth")
        paths.codexConfigFile.writeText("config")
        store.codexThirdPartyApiKey = "secret"
        for (name in listOf("sessions", "archived_sessions")) {
            val dir = paths.codexHomeDir.resolve(name).apply { mkdirs() }
            dir.resolve("history.jsonl").writeText("history")
            Files.createSymbolicLink(dir.resolve("link").toPath(), paths.codexAuthFile.toPath())
        }
        assertEquals(2, router.clearLocalWorkspace(paths) {})
        assertTrue(engine.state.value.availableSessions.isEmpty())
        assertTrue(local.currentSnapshot().availableSessions.isEmpty())
        assertEquals("remote", remote.currentSnapshot().availableSessions.single().sessionId)
        assertFalse(paths.codexHomeDir.resolve("sessions").exists())
        assertFalse(paths.codexHomeDir.resolve("archived_sessions").exists())
        assertEquals("auth", paths.codexAuthFile.readText())
        assertEquals("config", paths.codexConfigFile.readText())
        assertEquals("secret", store.codexThirdPartyApiKey)
    }

    @Test
    fun studioRegistersThreeEnginesAndAgyAloneCanSatisfyOnboarding() = runTest {
        val host = host()
        assertEquals(ProductProfile.STUDIO_DUAL_ENGINE, host.productProfile)
        assertEquals(listOf(kind, localKind, remoteKind), host.engineOrchestrator.availableKinds)
        assertEquals(setOf(kind, localKind), host.localRuntime!!.binaries.keys)
        assertSame(engine, host.engineOrchestrator.activeEngine.value)
        assertEquals(paths.defaultWorkspaceDir.path, host.workspacePathFor(kind))
        assertEquals(host.workspacePathFor(kind), host.workspacePathFor(localKind))
        assertEquals("", host.workspacePathFor(remoteKind))
        host.httpProxyUrl = "http://localhost:1234"
        host.onboardingCompleted = true
        assertEquals(host.httpProxyUrl, store.httpProxyUrl)
        assertTrue(store.onboardingCompleted)
        paths.binDir.mkdirs()
        paths.agyBinary.writeText("fixture")
        paths.agyBinary.setExecutable(true)
        assertFalse(host.isOnboardingSatisfied())

        val auth = host.authFor(kind)
        assertEquals(OAuthLoginFlowState.Idle, auth.loginFlowState.value)
        assertTrue(AuthMode.GOOGLE_OAUTH in auth.supportedModes)
        assertFalse(auth.hasSavedOAuthCredentials())
        assertTrue(runCatching { auth.startOAuthLogin(AuthMode.CHATGPT_OAUTH) }.isFailure)
        auth.markBrowserLaunched()
        auth.onHostActivityResumed()
        val noLogin = runCatching { auth.replayManualCallbackUrl("invalid") }.exceptionOrNull()
        assertTrue(noLogin is IllegalStateException)
        auth.cancelActiveOAuthLogin()
        assertTrue((auth.loginFlowState.value as OAuthLoginFlowState.CancelledOrFailed).cancelledByUser)
        engine.repository.onSessionActivated("old", "/work", true)
        val key = "fixture-api-key"
        val status = auth.configureApiKey(key, verifyConnectivity = false)
        assertEquals(AuthMode.GEMINI_API_KEY, status.mode)
        assertFalse(status.summary.contains(key))
        assertNull(engine.state.value.activeSessionId)
        assertEquals(status.mode, (auth.loginFlowState.value as OAuthLoginFlowState.Completed).mode)
        assertTrue(host.isEngineReady(kind))
        assertFalse(host.isEngineReady(localKind))
        assertFalse(host.isEngineReady(remoteKind))
        assertTrue(host.isOnboardingSatisfied())
        assertTrue(auth.logoutDetailed().localPurgeVerified)
        assertNull(store.geminiApiKey)
        assertNull(host.httpProxyUrl)
        assertFalse(host.isOnboardingSatisfied())
    }

    @Test
    fun studioSwitchesAndReadinessFollowsAnyInstalledAndAuthenticatedEngine() = runTest {
        val host = host()
        val router = host.engineOrchestrator
        assertSame(router.engineFor(localKind), router.switchTo(localKind).getOrThrow())
        store.codexAuthModeName = "CHATGPT_DEVICE_CODE"
        paths.codexBinary.parentFile!!.mkdirs()
        paths.codexBinary.writeText("cli")
        paths.codexBinary.setExecutable(true)
        assertFalse(host.isEngineReady(localKind))
        paths.codexCodeModeHostBinary.writeText("host")
        paths.codexCodeModeHostBinary.setExecutable(true)
        assertTrue(host.isEngineReady(localKind))
        assertFalse(host.isOnboardingSatisfied())
        host.onboardingCompleted = true
        assertTrue(host.isOnboardingSatisfied())
        bootstrapInstalled = false
        assertFalse(host.isOnboardingSatisfied())
        val endpoint = requireNotNull(router.engineFor(remoteKind)?.remoteEndpointCapability)
        endpoint.configureEndpoint("wss://example.org/rpc", "secret", "/remote").getOrThrow()
        assertTrue(host.isOnboardingSatisfied())
        assertEquals("/remote", host.workspacePathFor(remoteKind))
        assertSame(router.engineFor(remoteKind), router.switchTo(remoteKind).getOrThrow())
        assertSame(engine, router.switchTo(kind).getOrThrow())
        endpoint.clearEndpoint()
        assertFalse(host.isOnboardingSatisfied())
    }

    @Test
    fun codexProfilesNeverRegisterAgyAndRemoteOnlyRequiresNoBootstrapOrLocalAccount() = runTest {
        for (profile in listOf(ProductProfile.CODEX_STANDALONE_FULL, ProductProfile.CODEX_REMOTE_ONLY)) {
            val host = host(profile)
            val router = host.engineOrchestrator
            assertNull(router.engineFor(kind))
            assertFalse(host.isEngineReady(kind))
            assertTrue(router.switchTo(kind).isFailure)
            assertTrue(runCatching { host.authFor(kind) }.isFailure)
            assertTrue(runCatching { host.modelsFor(kind) }.isFailure)
            assertTrue(runCatching { host.workspacePathFor(kind) }.isFailure)
            if (profile == ProductProfile.CODEX_REMOTE_ONLY) {
                assertEquals(listOf(remoteKind), router.availableKinds)
                assertNull(host.localRuntime)
            } else {
                assertEquals(listOf(localKind, remoteKind), router.availableKinds)
                assertEquals(setOf(localKind), host.localRuntime!!.binaries.keys)
            }
            assertEquals(router.availableKinds.first(), router.activeEngine.value.kind)
            host.onboardingCompleted = true
            assertFalse(host.isOnboardingSatisfied())
            val endpoint = requireNotNull(router.engineFor(remoteKind)?.remoteEndpointCapability)
            endpoint.configureEndpoint("wss://example.org", "secret", "/first").getOrThrow()
            assertTrue(host.isOnboardingSatisfied())
            assertFalse(host.authFor(remoteKind).currentAuthStatus().isAuthenticated)
            endpoint.selectWorkspace("/second").getOrThrow()
            assertEquals("/second", host.workspacePathFor(remoteKind))
            assertEquals("/second", host(profile).workspacePathFor(remoteKind))
            endpoint.clearEndpoint()
            assertFalse(host.isOnboardingSatisfied())
        }
    }

    @Test
    fun codexModelChoicesAndEffortSurviveRecreationWithoutAgyPreferences() = runTest {
        store.selectedModelId = "Gemini 4 Neon"
        store.selectedEffortLevel = "low"
        val host = host()
        val local = host.engineOrchestrator.switchTo(localKind).getOrThrow()
        local.selectModel("gpt-live").getOrThrow()
        local.selectEffort("xhigh").getOrThrow()
        val models = host().modelsFor(localKind)
        assertEquals("gpt-live", models.selectedModelId)
        assertEquals(ReasoningEffortLevel.XHIGH, models.selectedEffort)
        assertEquals("Gemini 4 Neon", store.selectedModelId)
        assertEquals("low", store.selectedEffortLevel)
        val option = ConfigOptionItem("model", "Model", currentValue = "gpt-live", options = listOf(
            ConfigOptionChoice("gpt-live", "Live Model"), ConfigOptionChoice("gemini-2.5-pro", "Gemini"),
        ))
        val choices = models.buildMergedModelChoices(option, listOf("gpt-live", "extra", "Orchestrator"))
        assertEquals(listOf("gpt-live", "extra", "gpt-5.4", "gpt-5.3-codex", "gpt-5.2-codex", "o4-mini"),
            choices.map { it.value })
        assertEquals("Live Model", models.formatActiveModelBadge(option))
        assertEquals("gpt-live", models.formatActiveModelBadge(null))
        store.codexThirdPartyApiConfig = ThirdPartyApiConfig(modelId = "provider-model")
        assertEquals("gpt-live", models.formatActiveModelBadge(null))
        store.codexAuthModeName = CodexAuthMode.THIRD_PARTY_PROXY.name
        val merged = models.buildMergedModelChoices(option, listOf("provider-model"))
        assertEquals("第三方配置", merged.single { it.value == "provider-model" }.sourceTag)
        assertEquals("provider-model", models.formatActiveModelBadge(option.copy(currentValue = " ")))
        assertEquals("Live Model", models.formatActiveModelBadge(option))
        val remote = host.engineOrchestrator.switchTo(remoteKind).getOrThrow()
        assertNull(host.modelsFor(remoteKind).selectedModelId)
        remote.selectModel("remote-model").getOrThrow()
        remote.selectEffort("medium").getOrThrow()
        val restored = host(ProductProfile.CODEX_REMOTE_ONLY).modelsFor(remoteKind)
        assertEquals("remote-model", restored.selectedModelId)
        assertEquals(ReasoningEffortLevel.MEDIUM, restored.selectedEffort)
        assertEquals("remote-model", restored.formatActiveModelBadge(null))
        assertFalse(restored.buildMergedModelChoices(null).any { it.value == "provider-model" })
        assertEquals("gpt-live", models.selectedModelId)
        assertEquals(ReasoningEffortLevel.XHIGH, models.selectedEffort)
    }

    @Test
    fun tierThreeStopsOnlyTheActiveEngineAndRecordsExactlyOneHostEvent() = runTest {
        val server = LocalMcpServer()
        val telemetry = EmergencyStopTelemetry()
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val remote = object : AgentSessionEngine by engine {
            override val kind = remoteKind
            override suspend fun emergencyStop(timeoutMs: Long, stopBackend: Boolean): StopOutcome {
                assertTrue(server.securityGuard.isHalted)
                events += "$timeoutMs:$stopBackend"
                return StopOutcome.COOPERATIVE_CANCELLED
            }
        }
        val router = EngineOrchestrator(listOf(engine, remote), kind)
        router.switchTo(remoteKind).getOrThrow()
        val metrics = router.executeStopPipeline(System.nanoTime(), StopTriggerSource.NOTIFICATION, server,
            telemetry, timeoutMs = 345, stopBackend = true) { events += "local" }
        assertEquals(listOf("345:true", "local"), events.sorted())
        assertEquals(StopOutcome.COOPERATIVE_CANCELLED, metrics.acpOutcome)
        assertEquals(1L, telemetry.stats.value.totalTriggers)
        assertEquals(metrics, telemetry.stats.value.lastEvent)
    }

    @Test
    fun workspaceChangesAndWipeTargetTheActiveLocalEngine() = runTest {
        val events = mutableListOf<String>()
        val file = paths.defaultWorkspaceDir.resolve("private.txt")
        file.parentFile!!.mkdirs()
        file.writeText("fixture")
        val local = object : AgentSessionEngine by engine {
            override val kind = EngineKind.CODEX_LOCAL
            override suspend fun disconnect(reason: String, forgetSession: Boolean) {
                assertTrue(file.exists())
                events += if (forgetSession) "forget" else "disconnect"
            }
        }
        val orchestrator = EngineOrchestrator(listOf(engine, local), local.kind)
        orchestrator.configureLocalWorkspace(store, mountSdcardEnabled = true, useSdcardWorkspace = true)
        orchestrator.configureLocalWorkspace(store, mountSdcardEnabled = true, useSdcardWorkspace = true)
        assertTrue(store.mountSdcardEnabled && store.useSdcardWorkspace)
        assertEquals(listOf("disconnect"), events)

        val deleted = orchestrator.clearLocalWorkspace(paths) { events += "terminals" }
        assertEquals(listOf("disconnect", "terminals", "forget"), events)
        assertEquals(1, deleted)
        assertFalse(file.exists())
        assertSame(local, orchestrator.activeEngine.value)
    }

    @Test
    fun localWorkspaceMaintenanceLeavesActiveRemoteSessionAlone() = runTest {
        val remote = object : AgentSessionEngine by engine {
            override val kind = EngineKind.CODEX_REMOTE
            override suspend fun disconnect(reason: String, forgetSession: Boolean) {
                error("Local maintenance must not disconnect a remote session")
            }
        }
        val orchestrator = EngineOrchestrator(listOf(engine, remote), remote.kind)
        orchestrator.configureLocalWorkspace(store, mountSdcardEnabled = true, useSdcardWorkspace = true)
        assertTrue(store.mountSdcardEnabled && store.useSdcardWorkspace)
        paths.defaultWorkspaceDir.mkdirs()
        val file = paths.defaultWorkspaceDir.resolve("private.txt").apply { writeText("fixture") }
        var stopped = false
        val deleted = orchestrator.clearLocalWorkspace(paths) {
            assertTrue(file.exists())
            stopped = true
        }
        assertTrue(stopped)
        assertEquals(1, deleted)
        assertFalse(file.exists())
        assertSame(remote, orchestrator.activeEngine.value)
    }

    @Test
    fun modelChoicesKeepAcpGroupingAndThirdPartyKeyReuse() = runTest {
        val host = host()
        val models = host.modelsFor(kind)
        val option = ConfigOptionItem("model", "Model", currentValue = "live", options = listOf(
            ConfigOptionChoice("live", "Active", "Description", "Group"),
        ))
        val choices = models.buildMergedModelChoices(option, models.queryAvailableModels())
        assertEquals(1, choices.count { it.value == "live" })
        assertEquals("[Group] Description", choices.first().subtitle)
        assertTrue(choices.any { it.value == "cli" })
        assertEquals("Active", models.formatActiveModelBadge(option))
        engine.selectModel("saved").getOrThrow()
        engine.selectEffort("extra").getOrThrow()
        assertEquals("saved", models.selectedModelId)
        assertEquals(ReasoningEffortLevel.XHIGH, models.selectedEffort)
        assertEquals(ReasoningEffortLevel.entries, models.effortLevels)

        val auth = host.authFor(kind)
        val config = ThirdPartyApiConfig(
            presetId = "CUSTOM_GEMINI", protocol = ThirdPartyProtocol.GEMINI_COMPATIBLE,
            baseUrl = "https://example.org", modelId = "custom",
        )
        assertTrue(auth.thirdPartyPresets.any { it.id == config.presetId })
        val status = auth.configureThirdPartyApi(config, "fixture-key", verifyConnectivity = false)
        assertEquals(AuthMode.THIRD_PARTY_API, status.mode)
        assertTrue(auth.hasSavedThirdPartyApiKey)
        auth.configureThirdPartyApi(config.copy(modelId = "other"), null, verifyConnectivity = false)
        assertEquals("fixture-key", store.thirdPartyApiKey)
        assertEquals("other", auth.thirdPartyApiConfig?.modelId)
        assertEquals("other", models.formatActiveModelBadge(option))
        assertEquals("other", models.buildMergedModelChoices(null).first().value)
        auth.logoutDetailed()
    }

    @Test
    fun binaryFacadeRequiresHostOwnedCandidateAndExplicitConsent() = runTest {
        val local = requireNotNull(host().localRuntime).binaries.getValue(kind)
        val candidate = local.prepareCustomImportCandidate({ "fixture".byteInputStream() }, "import")
        assertEquals("import", candidate.sourceLabel)
        assertEquals(7L, candidate.fileSizeBytes)
        assertFalse(candidate.isArm64)
        assertFalse(candidate.is16KbPageAligned)
        val foreign = AgyLocalBinaryHostFacade(AgyBinaryManager(paths, store, smokeTester = scriptSmokeTester(paths))) {}
        assertTrue(runCatching { foreign.discardCustomCandidate(candidate) }.exceptionOrNull() is IllegalArgumentException)
        val denied = runCatching { local.installCustomCandidate(candidate, false) }.exceptionOrNull()
        assertTrue(denied is RiskConsentRequiredException)
        assertFalse(local.isInstalled())
        assertTrue(paths.tmpStagingDir.listFiles().orEmpty().isNotEmpty())
        local.discardCustomCandidate(candidate)
        assertTrue(paths.tmpStagingDir.listFiles().orEmpty().isEmpty())
        store.activeBinaryMetadata = InstalledBinaryMetadata(
            "v1", "sha", SourceTrustLevel.OFFICIAL_HTTPS_HASH_VERIFIED, "fixture", 0,
        )
        assertTrue(requireNotNull(local.activeMetadata()).officialHashVerified)
        assertFalse(local.rollbackToBackup())
        assertEquals("rollback", engine.state.value.connectionMessage)
    }
}
