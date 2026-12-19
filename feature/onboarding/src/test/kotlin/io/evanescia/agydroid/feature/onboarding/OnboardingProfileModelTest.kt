package io.evanescia.agydroid.feature.onboarding

import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.EngineKind.AGY_LOCAL
import io.evanescia.agydroid.core.agent.model.EngineKind.CODEX_LOCAL
import io.evanescia.agydroid.core.agent.model.EngineKind.CODEX_REMOTE
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.agent.model.ProductProfile.CODEX_REMOTE_ONLY
import io.evanescia.agydroid.core.agent.model.ProductProfile.CODEX_STANDALONE_FULL
import io.evanescia.agydroid.core.agent.model.ProductProfile.STUDIO_DUAL_ENGINE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingProfileModelTest {
    private val registrations = mapOf(
        CODEX_REMOTE_ONLY to listOf(CODEX_REMOTE),
        CODEX_STANDALONE_FULL to listOf(CODEX_LOCAL, CODEX_REMOTE),
        STUDIO_DUAL_ENGINE to listOf(AGY_LOCAL, CODEX_LOCAL, CODEX_REMOTE),
    )

    private fun checkPath(
        profile: ProductProfile,
        kind: EngineKind,
        layout: OnboardingLayoutMode,
        remote: Boolean,
        localCards: Boolean,
        hasLocalRuntime: Boolean = profile != CODEX_REMOTE_ONLY,
    ) {
        val view = OnboardingProfileModel.resolve(profile, registrations.getValue(profile), kind, hasLocalRuntime)
        assertEquals(layout, view.layoutMode)
        assertEquals(layout == OnboardingLayoutMode.CODEX_STANDALONE_CHOICE, view.showDualPathChoice)
        assertEquals(layout == OnboardingLayoutMode.STUDIO_DUAL_ENGINE, view.showStudioEngineSelector)
        assertEquals(layout == OnboardingLayoutMode.REMOTE_ONLY_TWO_STEP, view.showOptionalV2Step)
        assertEquals(remote, view.showRemoteEndpointStep)
        assertEquals(localCards, view.showBootstrapCard)
        assertEquals(localCards, view.showProxyFourChannelCard)
        assertEquals(localCards, view.showLocalBinaryCard)
        assertTrue(view.showAuthCard)
        assertEquals(remote, view.authCardOptional)
        val copy = listOf(
            view.bannerTitle, view.bannerSubtitle, view.bannerBadge,
            OnboardingProfileModel.completionButtonLabel(profile, kind, true),
            OnboardingProfileModel.completionButtonLabel(profile, kind, false),
        )
        assertTrue(copy.all { it.isNotBlank() })
        if (profile != STUDIO_DUAL_ENGINE) {
            assertTrue(view.bannerTitle.contains("CodexDroid"))
            copy.forEach {
                assertFalse(it.contains("agy", ignoreCase = true))
                assertFalse(it.contains("Google", ignoreCase = true))
            }
        }
    }

    @Test
    fun remoteOnlyHasTwoStepsAndOptionalAuthWithoutLocalSetup() {
        checkPath(CODEX_REMOTE_ONLY, CODEX_REMOTE, OnboardingLayoutMode.REMOTE_ONLY_TWO_STEP,
            remote = true, localCards = false)
    }

    @Test
    fun standaloneOnlyShowsSetupForChosenPath() {
        val layout = OnboardingLayoutMode.CODEX_STANDALONE_CHOICE
        checkPath(CODEX_STANDALONE_FULL, CODEX_REMOTE, layout, remote = true, localCards = false)
        checkPath(CODEX_STANDALONE_FULL, CODEX_LOCAL, layout, remote = false, localCards = true)
        checkPath(CODEX_STANDALONE_FULL, CODEX_LOCAL, layout, remote = false, localCards = false, hasLocalRuntime = false)
    }

    @Test
    fun studioHasASelectorForAllThreeEngines() {
        val layout = OnboardingLayoutMode.STUDIO_DUAL_ENGINE
        checkPath(STUDIO_DUAL_ENGINE, AGY_LOCAL, layout, remote = false, localCards = true)
        checkPath(STUDIO_DUAL_ENGINE, CODEX_LOCAL, layout, remote = false, localCards = true)
        checkPath(STUDIO_DUAL_ENGINE, CODEX_REMOTE, layout, remote = true, localCards = false)
    }

    @Test
    fun anyRegisteredReadyEngineIsEnoughEvenWhenOthersAreNotReady() {
        registrations.values.forEach { kinds ->
            assertFalse(OnboardingProfileModel.canComplete(kinds, emptySet()))
            assertFalse(OnboardingProfileModel.canComplete(emptyList(), kinds.toSet()))
            EngineKind.entries.forEach { ready ->
                assertEquals(ready in kinds, OnboardingProfileModel.canComplete(kinds, setOf(ready)))
            }
            assertTrue(OnboardingProfileModel.canComplete(kinds, kinds.toSet()))
        }
    }

    @Test
    fun installationSpaceTracksTheSelectedEngineAndExistingLocalBinary() {
        assertEquals(500, OnboardingProfileModel.minimumStorageMb(AGY_LOCAL, false))
        assertEquals(600, OnboardingProfileModel.minimumStorageMb(CODEX_LOCAL, false))
        assertEquals(1024, OnboardingProfileModel.minimumStorageMb(AGY_LOCAL, true))
        assertEquals(1024, OnboardingProfileModel.minimumStorageMb(CODEX_LOCAL, true))
        assertEquals(0, OnboardingProfileModel.minimumStorageMb(CODEX_REMOTE, false))
    }

    @Test
    fun hostLabelNeverUsesTheRawUrlAsFallback() {
        val label = OnboardingProfileModel::sanitizeRemoteHost
        assertEquals("未配置远程开发机", label(null))
        assertEquals("未配置远程开发机", label("  "))
        assertEquals("dev.example:8443", label("wss://user:secret@dev.example:8443/session?token=private#fragment"))
        assertEquals("localhost", label("ws://localhost:80/?key=secret"))
        assertEquals("[::1]:8100", label("ws://[::1]:8100/ws"))
        assertEquals("远程地址无效", label("wss://invalid host?token=secret"))
        assertEquals("远程地址无效", label("Bearer private"))
    }
}
