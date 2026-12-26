package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.core.model.PricingRule
import com.simpletavern.core.model.PricingSnapshot
import com.simpletavern.core.model.UsageTokens
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class PricingPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private val first = PricingRule("user:north", provider = "north", canonicalModelId = "harbor-chat",
        inputPerMillion = "1.25", outputPerMillion = "3.8", cacheReadPerMillion = "0.2", currency = "CNY")
    private val second = first.copy(id = "user:west", provider = "west", canonicalModelId = "harbor-light")
    private val prior = PricingRule("catalog:old", source = "catalog", canonicalModelId = "sky-text",
        provider = "other", inputPerMillion = "1.2", outputPerMillion = "2.4")
    private fun <T> io(block: suspend () -> T) = runBlocking(Dispatchers.IO) { block() }
    private fun snapshot(): PricingSnapshot = io { core.getPricingRules() }
    private fun seed(vararg rules: PricingRule) = io { core.replacePricingRules(rules.toList(), core.getPricingRules().version) }

    @Before fun start() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io { core.onProcessStart() }
    }

    private fun waitFor(text: String) {
        try {
            compose.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("未找到 $text\n" + compose.onRoot().printToString(), timeout)
        }
    }
    private fun tap(text: String) = compose.onNodeWithText(text).performClick()
    private fun row(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun edit(label: String, value: String) =
        compose.onNodeWithContentDescription(label).performScrollTo().performTextReplacement(value)
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }
    private fun launch(dark: Boolean = true, chat: String? = null) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark) { UsagePage(core, chat) {} }
        }
        waitFor("模型价格")
        row("模型价格")
        waitFor("添加规则")
    }

    @Test fun saveAndEstimateUseTheSamePriceAndDoNotGenerateUsage() {
        val before = core.httpLog()
        launch(false)
        tap("添加规则")
        edit("模型 ID", "harbor-chat")
        edit("连接 ID", "north")
        edit("币种", "CNY")
        edit("输入", "1.25")
        edit("输出", "3.8")
        edit("缓存读取", "0.2")
        shot("pricing-edit")
        tap("保存")
        waitFor("已保存")
        val rule = snapshot().customPrices.single()
        assertEquals("harbor-chat", rule.canonicalModelId)
        assertEquals("CNY", rule.currency)
        assertEquals("north", rule.provider)
        row("试算")
        edit("普通输入", "10000")
        edit("输出", "2000")
        row("缓存和实际模型")
        edit("缓存读取", "500")
        row("计算费用")
        waitFor("0.0202 CNY")
        compose.onNodeWithText("0.0202 CNY").assertIsDisplayed()
        shot("pricing-estimate")
        edit("缓存写入", "1")
        compose.onNodeWithText("0.0202 CNY").assertDoesNotExist()
        row("计算费用")
        waitFor("缺少单价")
        waitFor("仅已知部分合计 0.0202 CNY")
        tap("关闭")
        tap("关闭")
        waitFor("所选时段还没有用量记录")
        assertEquals(0L, io { core.usageSummary().eventCount })
        assertEquals(before, core.httpLog())
    }

    @Test fun directoryPreviewIsLocalAndConfirmationRetainsOtherCatalogAndCustomRules() {
        val initial = seed(first, second)
        io { core.installPricingCatalog(listOf(prior), initial.version) }
        val before = core.httpLog()
        launch()
        waitFor("harbor-light")
        shot("pricing-rules")
        tap("价格目录")
        compose.onNodeWithContentDescription("搜索模型名称或 ID").performTextReplacement("deepseek-ai/deepseek-v3.2-maas")
        waitFor("google-vertex · 输入")
        shot("pricing-catalog")
        compose.onNode(hasText("deepseek-ai/deepseek-v3.2-maas") and
            hasText("google-vertex · 输入", substring = true) and hasClickAction()).performClick()
        waitFor("连接 ID")
        row("选择连接")
        waitFor("默认连接")
        row("默认连接")
        row("核对价格")
        waitFor("确认安装")
        shot("pricing-preview")
        assertEquals(listOf(prior), snapshot().catalogPrices)
        tap("确认安装")
        waitFor("已保存")
        val after = snapshot()
        assertEquals(listOf(first, second), after.customPrices)
        assertEquals(2, after.catalogPrices.size)
        assertEquals(prior, after.catalogPrices.first())
        val added = after.catalogPrices.last()
        assertEquals("deepseek-ai/deepseek-v3.2-maas", added.canonicalModelId)
        assertEquals(io { core.defaultConnection().credentialId }, added.provider)
        val value = io { core.estimateUsageCost(PriceTrial(added.title, added.provider!!, "standard",
            input = "1000000", output = "0").tokens(), added.provider, added.canonicalModelId) }
        assertEquals("USD", value.currency)
        assertEquals(added.inputPerMillion?.toBigDecimal(), value.amount?.toBigDecimal())
        assertEquals(before, core.httpLog())
    }

    @Test fun pricingOpenedFromTheSessionBindsToTheActualConnectionNotThePresetName() {
        val before = core.httpLog()
        val chat = io {
            val at = "2026-01-02T00:00:00Z"
            val json = """{"credentialId":"sample-slot","protocol":"openai_compatible_chat",
                "model":"tide-chat","baseUrl":"https://example.invalid/v1","models":["tide-chat"]}"""
            core.savePreset(ModelPreset("sample-preset", "默认连接", json, at, at))
            core.saveCharacter(CharacterCard("island", "海岛", createdAt = at, updatedAt = at))
            val made = core.createChat("island", useOpeningMessage = false)
            core.saveChat(made.copy(overrides = made.overrides.copy(presetId = "sample-preset")))
            made.id
        }
        val selected = io { core.previewProvider(chat) }
        assertEquals("sample-slot", selected.credentialId)
        launch(chat = chat)
        tap("添加规则")
        waitFor("选择连接")
        row("选择连接")
        waitFor("预设 · 默认连接")
        row("预设 · 默认连接")
        compose.onNodeWithContentDescription("连接 ID").assertTextContains(selected.credentialId)
        compose.onNodeWithContentDescription("模型 ID").assertTextContains(selected.model)
        edit("输入", "9.25")
        tap("保存")
        waitFor("已保存")
        val price = snapshot().customPrices.single()
        assertEquals(selected.credentialId, price.provider)
        val usage = PriceTrial(selected.model, selected.credentialId, "standard", input = "1000000").tokens()
        val amount = io { core.estimateUsageCost(usage, selected.credentialId, selected.model) }
        assertEquals("9.25", amount.amount)
        val other = io { core.estimateUsageCost(usage, core.defaultConnection().credentialId, selected.model) }
        assertNull(other.amount)
        assertEquals(before, core.httpLog())
    }

    @Test fun staleEditingKeepsBothVersionsAndNeedsAnExplicitSecondSave() {
        seed(first)
        launch()
        tap("harbor-chat")
        row("编辑")
        edit("输入", "9.7")
        val remote = first.copy(inputPerMillion = "8.5")
        val external = seed(remote, second)
        tap("保存")
        waitFor("核对新版本")
        assertEquals(external, snapshot())
        row("核对新版本")
        waitFor("将另存为新规则")
        assertEquals(external, snapshot())
        compose.onNodeWithContentDescription("输入").assertTextContains("9.7")
        tap("保存")
        waitFor("已保存")
        val after = snapshot().customPrices
        assertEquals(listOf(remote, second), after.take(2))
        assertEquals("9.7", after.last().inputPerMillion)
        assertNotEquals(remote.id, after.last().id)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h740dp-xhdpi")
    fun invalidRuleNeverReplacesAnExistingRateAndTheDraftCanBeAbandoned() {
        val before = seed(first)
        launch()
        tap("harbor-chat")
        row("编辑")
        edit("输入", "-1")
        tap("保存")
        waitFor("单价须在")
        edit("输入", "4.3")
        row("匹配和有效期")
        edit("正则别名", "abc[")
        tap("保存")
        waitFor("RE2")
        assertEquals(before, snapshot())
        tap("关闭")
        tap("继续编辑")
        compose.onNodeWithContentDescription("输入").assertTextContains("4.3")
        tap("关闭")
        tap("不保存")
        waitFor("harbor-chat")
        assertEquals(before, snapshot())
    }

    @Test fun orderEnableAndRemovalAffectFutureEstimatesOnlyAfterTheUserActs() {
        val alternate = first.copy(id = "user:two", canonicalModelId = "harbor-alt", aliases = listOf("shared-chat"),
            inputPerMillion = "4.5")
        seed(first.copy(aliases = listOf("shared-chat")), alternate)
        val tokens = UsageTokens(inputTokens = 1000000, outputTokens = 0, inputTokensIncludeCache = false,
            outputTokensIncludeReasoning = true, cacheReadInputTokens = 0, cacheWriteInputTokens = 0)
        fun chosen() = io { core.estimateUsageCost(tokens, "north", "shared-chat").pricingRuleId }
        assertEquals(first.id, chosen())
        launch()
        tap("harbor-alt")
        row("上移")
        waitFor("已移至第 1 条")
        assertEquals(alternate.id, chosen())
        row("停用")
        waitFor("已停用 · harbor-alt")
        assertEquals(first.id, chosen())
        row("启用")
        waitFor("已启用 · harbor-alt")
        assertEquals(alternate.id, chosen())
        row("移除")
        row("取消")
        assertEquals(2, snapshot().customPrices.size)
        row("移除")
        row("确认移除")
        waitFor("已移除")
        assertEquals(first.id, chosen())
        assertEquals(1, snapshot().customPrices.size)
    }

    @Test fun exactModelAndTierDateAndRegexAreCheckedByTheRealLedger() {
        val a = first.copy(aliases = listOf("slot"))
        val regex = second.copy(provider = "north", regexAliases = listOf("^harbor-.*"), serviceTier = "priority",
            effectiveFrom = "2026-04-01", effectiveTo = "2026-04-30")
        seed(a, regex)
        val t = PriceTrial("harbor-mini", "north", "priority", input = "1000000").tokens()
        fun estimate(at: String, provider: String, tokens: UsageTokens = t) =
            io { core.estimateUsageCost(tokens, provider, "harbor-mini", at) }
        assertEquals(regex.id, estimate("2026-04-30T23:59:59Z", "north").pricingRuleId)
        assertNull(estimate("2026-05-01T00:00:00Z", "north").pricingRuleId)
        assertNull(estimate("2026-04-10T12:00:00Z", "other").pricingRuleId)
        assertNull(estimate("2026-04-10T12:00:00Z", "north", t.copy(serviceTier = "standard")).pricingRuleId)
        val matched = estimate("2026-04-10T12:00:00Z", "north", t.copy(serviceTier = "standard", resolvedModel = "harbor-chat"))
        assertEquals(a.id, matched.pricingRuleId)
        assertEquals("1.25", matched.amount)
    }
}
