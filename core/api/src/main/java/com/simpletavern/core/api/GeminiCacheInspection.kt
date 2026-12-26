package com.simpletavern.core.api

import com.simpletavern.core.model.*
import java.time.Instant

/** Local inspection only. GET can use an older positive observation. A mutation needs a
 * current-process confirmation, and generation needs the original live prefix as well. */
data class GeminiCacheEntry(
    val state: GeminiCacheResourceState,
    val inspectTaskId: String?,
    val bindingTaskId: String?,
    val confirmed: Boolean,
    val busy: Boolean,
    val automatic: Boolean,
    val selected: Boolean,
    val currentOwner: Boolean,
) {
    val usable get() = currentOwner && !busy && confirmed && state.status == "available" && bindingTaskId != null
    val mutable get() = currentOwner && !busy && confirmed && state.status in setOf("available", "expired")
}

data class GeminiCacheInspection(
    val owner: GeminiCacheOwner?,
    val selection: GeminiCacheGenerationSelection?,
    val entries: List<GeminiCacheEntry>,
    val recent: List<GeminiCacheTaskProgress>,
    val pending: List<GeminiCacheTaskProgress>,
)

internal data class CacheRuntime(
    val epoch: String,
    val bindings: Set<String>,
    val confirmations: Map<Pair<GeminiCacheOwner, String>, String>,
    val inUse: Set<String>,
    val selected: GeminiCacheGenerationSelection?,
)

/** Split the bounded Room snapshot once. A separate full-history projection for every row
 * would make opening a cache-heavy conversation quadratic. */
internal fun inspectCacheHistory(
    owner: GeminiCacheOwner?, characterId: String?, records: List<GeminiCacheTaskProgress>,
    runtime: CacheRuntime, pending: List<GeminiCacheTaskProgress>, at: String = Instant.now().toString(),
    resourceKey: (GeminiCacheOwner, String) -> String,
): GeminiCacheInspection {
    val local = records.filter { it.owner.characterId == characterId }
    val byId = records.associateBy { it.taskId }
    val groups = local.filter { it.resourceName != null }.groupBy { it.owner to it.resourceName!! }
    val entries = groups.map { (identity, rows) ->
        val (scope, name) = identity
        // Preserve the cross-resource parent checks in GeminiCacheLifecycle.project.
        for (record in rows) {
            val parents = if (record.lifecycleVersion == 1) record.lifecyclePreviousTaskIds else listOfNotNull(record.referenceTaskId)
            for (id in (parents + listOfNotNull(record.referenceTaskId))) {
                val parent = byId[id] ?: continue
                if (scope != parent.owner || name != parent.resourceName)
                    throw StError.Validation("cache record belongs to another resource")
            }
        }
        val view = GeminiCacheLifecycle.project(scope, name, rows, at)
        val proof = view.confirmedTaskId
        val confirmed = proof != null && runtime.confirmations[identity] == proof && byId[proof]?.processEpoch == runtime.epoch
        val inspect = proof ?: rows.filter { it.resource != null && it.remoteCompleted && it.action != GeminiCacheAction.DELETE }
            .maxByOrNull { Instant.parse(it.updatedAt) }?.taskId
        val live = rows.firstOrNull { it.action == GeminiCacheAction.CREATE && it.processEpoch == runtime.epoch &&
            it.taskId in runtime.bindings }
        GeminiCacheEntry(view, inspect, live?.taskId, confirmed, resourceKey(scope, name) in runtime.inUse ||
            view.status == "pending", rows.any { it.automatic }, rows.any { it.taskId == runtime.selected?.taskId }, scope == owner)
    }.sortedWith(compareByDescending<GeminiCacheEntry> { it.selected }.thenByDescending { it.currentOwner }
        .thenByDescending { Instant.parse(it.state.latestOperationAt) })
    return GeminiCacheInspection(owner, runtime.selected, entries,
        local.sortedByDescending { Instant.parse(it.updatedAt) }.take(12), pending.filter { it.owner.characterId == characterId })
}
