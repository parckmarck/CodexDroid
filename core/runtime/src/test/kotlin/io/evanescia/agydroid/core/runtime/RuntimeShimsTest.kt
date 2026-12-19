package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.agent.model.ProductProfile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RuntimeShimsTest {
    @Test fun flavorAssetsMatchDeploymentListsAndSharedShimsAreIdentical() {
        val root = if (File("app-codex").isDirectory) File(".") else File("../..")
        val full = root.resolve("app-codex/src/full/assets/shims")
        val studio = root.resolve("app/src/main/assets/shims")
        val expected = listOf("proot-launch", "xdg-open", "termux-open-url", "termux-open", "codex")
        assertEquals(expected, RuntimePaths.shimNames(ProductProfile.CODEX_STANDALONE_FULL))
        assertEquals(expected + "agy", RuntimePaths.shimNames(ProductProfile.STUDIO_DUAL_ENGINE))
        assertEquals(expected + "agy", RuntimePaths.SHIM_NAMES)
        assertTrue(RuntimePaths.shimNames(ProductProfile.CODEX_REMOTE_ONLY).isEmpty())
        assertEquals(expected.toSet(), full.list()?.toSet())
        assertEquals(RuntimePaths.STUDIO_SHIM_NAMES.toSet(), studio.list()?.toSet())
        for (name in expected) assertArrayEquals(name, studio.resolve(name).readBytes(), full.resolve(name).readBytes())
    }
}
