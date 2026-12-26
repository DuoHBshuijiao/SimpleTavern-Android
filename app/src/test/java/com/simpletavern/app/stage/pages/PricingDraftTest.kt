package com.simpletavern.app.stage.pages

import com.simpletavern.core.model.PricingRule
import com.simpletavern.core.model.PricingRuleSet
import com.simpletavern.core.model.PricingSnapshot
import com.simpletavern.core.model.PricingVersion
import org.junit.Assert.*
import org.junit.Test

class PricingDraftTest {
    private val manual = PricingRule("usr", canonicalModelId = "atlas", sourceUrl = "local", aliases = listOf("atlas-old"))
    private val directory = manual.copy(id = "catalog:1", source = "catalog", provider = "north", inputPerMillion = "1")

    private fun book(vararg rules: PricingRule) =
        PricingSnapshot(PricingRuleSet(rules = rules.toList()), PricingVersion("test", 1))

    @Test fun zeroAndMissingAreDifferentAndTheDraftRetainsMetadata() {
        val edited = PriceDraft(manual, output = "1.000000000001", currency = "cny", read = "0", tier = "default").rule()
        assertNull(edited.inputPerMillion)
        assertEquals("1.000000000001", edited.outputPerMillion)
        assertEquals("0", edited.cacheReadPerMillion)
        assertEquals("CNY", edited.currency)
        assertEquals("standard", edited.serviceTier)
        assertEquals(manual.aliases, edited.aliases)
        assertEquals("local", edited.sourceUrl)
        assertTrue(edited.asNewPrice().id != manual.id)
        assertNull(edited.asNewPrice().sourceUrl)
    }

    @Test fun invalidRatesAndSelectorsFailBeforeSaving() {
        listOf("-1", "", "1.2.3", "1,000", "1e200", "NaN", "1.0000000000001", "1000000000001").forEach { input ->
            assertThrows(PriceInputError::class.java) { PriceDraft(manual, input = input).rule() }
        }
        assertNotNull(directory.copy(inputPerMillion = "0.049999999999999996").catalogWarning())
        assertNull(directory.copy(inputPerMillion = "0.000000000001").catalogWarning())
        val draft = PriceDraft(manual, input = "1")
        listOf(draft.copy(model = "", aliases = ""), draft.copy(currency = "C¥"), draft.copy(aliases = "aa"),
            draft.copy(provider = "x\ny"), draft.copy(tier = "x".repeat(65))).forEach {
            assertThrows(PriceInputError::class.java) { it.rule() }
        }
    }

    @Test fun replacingOneSlotPreservesOtherModelsProvidersAndTiers() {
        val other = directory.copy(id = "catalog:2", provider = "south")
        val fast = directory.copy(id = "catalog:3", serviceTier = "priority")
        val snapshot = book(directory, manual, other, fast)
        val incoming = directory.copy(id = "catalog:models-0", provider = "NORTH", inputPerMillion = "2")
        assertEquals(listOf(incoming.copy(id = directory.id), other, fast), snapshot.withCatalogPrice(incoming))
        val appended = snapshot.withCatalogPrice(incoming.copy(canonicalModelId = "fresh"))
        assertEquals(snapshot.catalogPrices, appended.take(3))
        assertTrue(appended.last().id.startsWith("catalog:"))
        assertEquals(4, appended.distinctBy { it.id }.size)
        assertEquals(listOf(manual.copy(enabled = false)), snapshot.withCustomPrice(manual.copy(enabled = false)))
    }

    @Test fun ruleLimitIsSharedAndInPlaceEditsAtTheLimitStayPossible() {
        val users = List(199) { manual.copy(id = "user:$it") }
        val snapshot = book(directory, *users.toTypedArray())
        assertEquals(199, snapshot.withCustomPrice(users.first()).size)
        assertEquals(1, snapshot.withCatalogPrice(directory).size)
        assertThrows(PriceInputError::class.java) { snapshot.withCustomPrice(manual) }
        assertThrows(PriceInputError::class.java) { snapshot.withCatalogPrice(directory.copy(provider = "west")) }
    }

    @Test fun trialQuantitiesKeepCacheSubcategoriesAndRejectOverflow() {
        val draft = PriceTrial("atlas", "north", "standard", input = "1", output = "2", read = "3", write = "4", longWrite = "5")
        val usage = draft.tokens()
        assertEquals(9L, usage.cacheWriteInputTokens)
        assertEquals(4L, usage.cacheWriteShortTokens)
        assertEquals(5L, usage.cacheWriteLongTokens)
        assertEquals(false, usage.inputTokensIncludeCache)
        assertEquals(true, usage.outputTokensIncludeReasoning)
        assertThrows(PriceInputError::class.java) { draft.copy(input = "-1").tokens() }
        assertThrows(PriceInputError::class.java) { draft.copy(read = "2.3").tokens() }
        assertThrows(PriceInputError::class.java) { draft.copy(write = Long.MAX_VALUE.toString()).tokens() }
    }
}
