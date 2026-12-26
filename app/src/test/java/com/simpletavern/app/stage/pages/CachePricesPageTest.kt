package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.ui.LocalCore
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class CachePricesPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private val at = "2026-12-01T00:00:00Z"
    private val owner = GeminiCacheOwner("session-a", null, "source-a", "private-slot", "gemini-2.5-flash",
        "https://generativelanguage.googleapis.com", null, "preset-a")
    private val input = CachePriceInput("USD", "0.1", "2", "3")
    private val other = input.rule(owner.copy(chatId = "session-b"), "other")
    private val catalog = GeminiCachePricingRule("catalog:test", "EUR", "0", "1", "2", source = "catalog")
    private val visible = mutableStateOf(true)
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }

    @Before fun start() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io { core.onProcessStart() }
    }

    private fun editor() {
        compose.setContent {
            CompositionLocalProvider(LocalCore provides core, LocalDark provides true,
                LocalDensity provides Density(LocalDensity.current.density, 1.2f)) {
                val scope = rememberCoroutineScope()
                val c = remember { CacheController(DeviceCacheSource(core, owner.chatId), CacheMember(null, "会话"), scope) }
                if (visible.value) CachePricesPage(c, owner) { visible.value = false }
            }
        }
        waitFor("固定创建费")
    }

    private fun waitFor(label: String) = compose.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty()
    }
    private fun closed() = compose.waitUntil(15_000) { shadowOf(Looper.getMainLooper()).idle(); !visible.value }
    private fun field(n: Int) = compose.onAllNodes(hasSetTextAction())[n].performScrollTo()
    private fun row(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun scope(vararg rules: GeminiCachePricingRule) = CachePriceScope(GeminiCachePricingSnapshot(
        GeminiCachePricingRuleSet(rules = rules.toList()), PricingVersion("e", 0)), owner)

    @Test fun exactDecimalQuoteDistinguishesMissingPricesFromExplicitZero() {
        val page = scope()
        val cost = page.quote(input, "250000", "7200", at)
        assertEquals("0.6", cost.creationAmount)
        assertEquals("1.5", cost.projectedStorageAmount)
        assertEquals("2.1", cost.projectedTotalAmount)
        val partial = page.quote(input.copy(write = ""), "250000", "7200", at)
        assertEquals("0.1", partial.creationFixedAmount)
        assertNull(partial.creationAmount)
        assertNull(partial.projectedTotalAmount)
        assertEquals("0", page.quote(CachePriceInput("CNY", "0", "0", "0"), "", "1", at).projectedTotalAmount)
        assertEquals("no_matching_cache_price", page.quote(page.initial, "1", "1", at).reason)
        assertThrows(StError.Validation::class.java) { page.quote(input, "-1", "3600", at) }
        assertThrows(StError.Validation::class.java) { page.quote(input, "3", "604801", at) }
        for (value in listOf("-1", "0.0000000000001", "1e6", "NaN", "1000000000001"))
            assertThrows(StError.Validation::class.java) { page.changes(input.copy(storage = value), at) }
    }

    @Test fun ruleScopeIsExactAndDoesNotOverwriteOtherSourcesOrTimeWindows() {
        val disabled = input.rule(owner, "disabled").copy(enabled = false)
        val expired = input.rule(owner, "expired").copy(effectiveTo = "2025-01-01T00:00:00Z")
        val page = scope(other, disabled, expired, catalog)
        val changes = page.changes(input, at)
        assertEquals(listOf(other, disabled, expired), changes.dropLast(1))
        val set = GeminiCachePricingRuleSet(rules = changes + catalog)
        assertEquals(changes.last(), GeminiCachePricing.select(set, owner, at).rule)
        for (elsewhere in listOf(owner.copy(chatId = "c"), owner.copy(providerId = "p"),
            owner.copy(model = "another"), owner.copy(sourceNamespace = "another")))
            assertEquals(catalog, GeminiCachePricing.select(set, elsewhere, at).rule)
        val timed = input.rule(owner, "active").copy(effectiveFrom = "2025-01-01T00:00:00Z")
        assertThrows(StError.Validation::class.java) { scope(timed).changes(input, at) }
        assertThrows(StError.Validation::class.java) { scope(input.rule(owner, "first"), input.rule(owner, "second")).changes(null, at) }
    }

    @Test fun aConflictRetainsTheDraftAndRequiresAnExplicitSecondSave() {
        editor()
        field(1).performTextReplacement("0.1")
        field(2).performTextReplacement("2")
        field(3).performTextReplacement("3")
        waitFor("0.6 USD")
        compose.onNodeWithText("0.6 USD", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/cache-prices.png")
        compose.onNodeWithText("private-slot", substring = true).assertDoesNotExist()
        io { core.replaceGeminiCachePricingRules(listOf(other), core.getGeminiCachePricingRules().version) }
        compose.onNodeWithText("保存").performClick()
        waitFor("保留输入并刷新")
        compose.onNodeWithText("保留输入并刷新").performClick()
        waitFor("请核对后重新保存")
        field(1).assertTextEquals("0.1")
        assertEquals(listOf(other), io { core.getGeminiCachePricingRules().value.rules })
        compose.onNodeWithText("保存").performClick()
        closed()
        val rules = io { core.getGeminiCachePricingRules().value }
        assertEquals(2, rules.rules.size)
        assertTrue(other in rules.rules)
        val saved = GeminiCachePricing.select(rules, owner, at).rule!!
        assertEquals(input.rule(owner, saved.id), saved)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h740dp-xhdpi")
    fun removalKeepsTheCatalogAndOtherSessionPrices() {
        io {
            val saved = core.installGeminiCachePricingCatalog(listOf(catalog), core.getGeminiCachePricingRules().version)
            core.replaceGeminiCachePricingRules(listOf(other, input.rule(owner, "mine")), saved.version)
        }
        editor()
        row("移除本会话单价")
        row("确认移除")
        closed()
        val rules = io { core.getGeminiCachePricingRules().value }
        assertEquals(listOf(catalog, other), rules.rules)
        assertEquals(catalog, GeminiCachePricing.select(rules, owner, at).rule)
    }
}
