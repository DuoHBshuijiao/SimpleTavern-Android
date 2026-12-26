package com.simpletavern.app.stage.pages

import com.simpletavern.core.model.PricingRule
import com.simpletavern.core.model.PricingSnapshot
import com.simpletavern.core.model.StError
import com.simpletavern.core.model.UsageTokens
import java.math.BigDecimal
import java.util.Locale
import java.util.UUID

internal class PriceInputError(message: String) : IllegalArgumentException(message)

internal fun priceProblem(error: Exception): String = when {
    error is PriceInputError -> error.message.orEmpty()
    error is StError.Conflict -> "价格已在别处更改。本次没有覆盖新版本。"
    error is StError.Validation -> when {
        "regex" in error.message -> "正则需要至少三个有效字符，并支持 RE2 语法。"
        "alias" in error.message -> "请核对模型别名的长度和数量。"
        "date" in error.message || "time" in error.message || "interval" in error.message ->
            "请核对生效日期和先后顺序。可填 2026-01-01 或带时区的完整时间。"
        "budget" in error.message || "256 KiB" in error.message -> "价格列表超过上限，请减少规则或缩短内容。"
        else -> "价格无效，请核对模型、币种、费率和服务档位。"
    }
    error is StError.Unsupported -> "这个版本含未支持的计费项，或目录没有可用价格。可改用自定义规则。"
    else -> "暂时无法读取或保存价格，请重试。"
}

private fun String.blankToNull() = trim().ifEmpty { null }

internal fun String.priceTier() = trim().lowercase(Locale.ROOT).let {
    when {
        it.length > 64 || it.any(Char::isISOControl) -> throw PriceInputError("服务档位最长 64 个字符。")
        it.isEmpty() || it == "default" -> "standard"
        else -> it
    }
}

internal fun String.priceProvider(required: Boolean): String? {
    val id = blankToNull()
    if (required && id == null) throw PriceInputError("请先选择或填写连接 ID。")
    if (id != null && (id.length > 512 || id.any(Char::isISOControl)))
        throw PriceInputError("连接 ID 最长 512 个字符，不含换行。")
    return id
}

private fun String.price(label: String): String? {
    val raw = blankToNull() ?: return null
    val value = if (raw.length <= 64) raw.toBigDecimalOrNull() else null
    if (value == null || value.signum() < 0 || value.scale() !in -12..12 || value > BigDecimal("1000000000000"))
        throw PriceInputError("$label 单价须在 0 到 1 万亿之间，最多 12 位小数。")
    return value.stripTrailingZeros().toPlainString()
}

// Preserve unfamiliar rule metadata and distinguish free (0) from unknown (no price).
internal data class PriceDraft(
    val base: PricingRule,
    val model: String = base.canonicalModelId.orEmpty(),
    val provider: String = base.provider.orEmpty(),
    val tier: String = base.serviceTier,
    val currency: String = base.currency,
    val input: String = base.inputPerMillion.orEmpty(),
    val output: String = base.outputPerMillion.orEmpty(),
    val read: String = base.cacheReadPerMillion.orEmpty(),
    val write: String = base.cacheWritePerMillion.orEmpty(),
    val longWrite: String = base.cacheWriteLongPerMillion.orEmpty(),
    val aliases: String = base.aliases.joinToString("\n"),
    val regex: String = base.regexAliases.joinToString("\n"),
    val from: String = base.effectiveFrom.orEmpty(),
    val until: String = base.effectiveTo.orEmpty(),
    val mixed: Boolean = base.coversMixedModalities,
    val enabled: Boolean = base.enabled,
) {
    fun rule(): PricingRule {
        val names = aliases.lines().mapNotNull { it.blankToNull() }.distinct()
        val patterns = regex.lines().filter { it.isNotBlank() }.distinct()
        if (model.isBlank() && names.isEmpty() && patterns.isEmpty()) throw PriceInputError("请填模型 ID 或匹配别名。")
        if (model.trim().length > 512) throw PriceInputError("模型 ID 最长 512 个字符。")
        if (names.size > 32 || names.any { it.length !in 3..512 })
            throw PriceInputError("最多 32 个别名，每个 3 到 512 个字符。")
        if (patterns.size > 8 || patterns.any { it.length !in 3..512 })
            throw PriceInputError("最多 8 条正则，每条 3 到 512 个字符。")
        val code = currency.trim().uppercase(Locale.ROOT)
        if (!code.matches(Regex("[A-Z]{3}"))) throw PriceInputError("币种请用三个字母，例如 USD 或 CNY。")
        if (listOf(input, output, read, write, longWrite).all { it.isBlank() })
            throw PriceInputError("请至少填写一项单价，免费请填 0。")
        return base.copy(
            provider = provider.priceProvider(false), canonicalModelId = model.blankToNull(),
            aliases = names, regexAliases = patterns, currency = code,
            inputPerMillion = input.price("输入"), outputPerMillion = output.price("输出"),
            cacheReadPerMillion = read.price("缓存读取"), cacheWritePerMillion = write.price("缓存写入"),
            cacheWriteLongPerMillion = longWrite.price("一小时写入"), serviceTier = tier.priceTier(),
            enabled = enabled, effectiveFrom = from.blankToNull(), effectiveTo = until.blankToNull(),
            coversMixedModalities = mixed,
        )
    }
}

internal val PricingRule.title: String
    get() = canonicalModelId?.takeIf { it.isNotBlank() } ?: aliases.firstOrNull() ?: regexAliases.firstOrNull() ?: "未命名规则"

internal val PricingSnapshot.customPrices get() = value.rules.filter { it.source == "user" }
internal val PricingSnapshot.catalogPrices get() = value.rules.filter { it.source == "catalog" }

internal fun PricingRule.asNewPrice() = copy(id = "user:${UUID.randomUUID()}", source = "user", sourceUrl = null)

internal fun PricingSnapshot.withCustomPrice(price: PricingRule): List<PricingRule> {
    val rules = customPrices.toMutableList()
    val index = rules.indexOfFirst { it.id == price.id }
    if (index >= 0) rules[index] = price else {
        if (value.rules.size >= 200) throw PriceInputError("已达 200 条价格上限，请先移除不再使用的规则。")
        rules.add(price)
    }
    return rules
}

internal fun PricingRule.rates() = listOf(
    "输入" to inputPerMillion, "输出" to outputPerMillion,
    "缓存读" to cacheReadPerMillion, "缓存写" to cacheWritePerMillion,
    "一小时写入" to cacheWriteLongPerMillion,
)

// The offline directory may carry more precision than the ledger accepts. Never round
// a reference price just to make it fit. Keep the original visible for comparison.
internal fun PricingRule.catalogWarning(): String? {
    val rates = rates().mapNotNull { it.second }
    return if (rates.any { it.length > 64 || it.toBigDecimalOrNull()?.let { n ->
        n.signum() >= 0 && n.scale() in -12..12 && n <= BigDecimal("1000000000000")
    } != true }) "单价超出本机支持的范围或 12 位小数精度，无法原样安装。请核对供应商价格后添加自定义规则。"
    else null
}

internal fun PricingRule.samePriceTarget(other: PricingRule) =
    provider?.trim().equals(other.provider?.trim(), true) &&
        canonicalModelId?.trim().equals(other.canonicalModelId?.trim(), true) &&
        serviceTier.trim().equals(other.serviceTier.trim(), true)

/** The core replaces the entire catalog half. Only update the exact selected slot and keep
 * other providers and previously installed rates, even when the offline reference changes. */
internal fun PricingSnapshot.withCatalogPrice(preview: PricingRule): List<PricingRule> {
    val rules = catalogPrices.toMutableList()
    val index = rules.indexOfFirst { it.samePriceTarget(preview) }
    if (index >= 0) {
        rules[index] = preview.copy(id = rules[index].id)
    } else {
        if (value.rules.size >= 200) throw PriceInputError("已达 200 条价格上限，请先移除不再使用的规则。")
        rules.add(preview.copy(id = "catalog:${UUID.randomUUID()}"))
    }
    return rules
}

internal data class PriceTrial(
    val model: String, val provider: String, val tier: String,
    val input: String = "", val output: String = "", val read: String = "",
    val write: String = "", val longWrite: String = "", val resolved: String = "",
) {
    fun tokens(): UsageTokens {
        fun count(label: String, text: String) = text.trim().ifEmpty { "0" }.toLongOrNull()
            ?.takeIf { it >= 0 } ?: throw PriceInputError("$label 请填非负整数。")
        if (model.isBlank()) throw PriceInputError("请先填写模型 ID。")
        if (listOf(input, output, read, write, longWrite).all { it.isBlank() })
            throw PriceInputError("请至少填写一种 token 数量。")
        val short = count("缓存写入", write)
        val long = count("一小时写入", longWrite)
        if (short > Long.MAX_VALUE - long) throw PriceInputError("缓存写入数量过大。")
        return UsageTokens(
            inputTokens = count("普通输入", input), inputTokensIncludeCache = false,
            outputTokens = count("输出", output), outputTokensIncludeReasoning = true,
            cacheReadInputTokens = count("缓存读取", read), cacheWriteInputTokens = short + long,
            cacheWriteShortTokens = short, cacheWriteLongTokens = long,
            serviceTier = tier.priceTier(), resolvedModel = resolved.blankToNull(),
        )
    }
}
