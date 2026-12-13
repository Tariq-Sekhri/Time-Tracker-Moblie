package ca.sekhrit.timetracker

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Pure-Kotlin calendar block builder and cached rule matcher matching desktopCalendar.ts / model.ts. */
object CalendarBlockBuilder {
    private const val MAX_CACHE_ENTRIES = 20_000
    private const val SKIPPED_SENTINEL = "\u0000SKIP"

    data class GroupingSettings(
        val minLogDuration: Int,
        val maxAttachDistance: Int,
        val lookaheadWindow: Int,
        val minTimeblockDuration: Int
    )

    data class RawCalendarLog(
        val id: Long,
        val packageName: String,
        val appLabel: String?,
        val appName: String,
        val startTimestamp: Long,
        val endTimestamp: Long,
        val duration: Long,
        val deviceUuid: String,
        val deviceName: String,
        val isRemote: Boolean
    )

    data class ClippedCalendarLog(
        val raw: RawCalendarLog,
        val startTimestamp: Long,
        val endTimestamp: Long,
        val duration: Double
    )

    data class CalendarBlock(
        val id: String,
        val dayStart: Long,
        val dayEnd: Long,
        val packageName: String,
        val title: String,
        val color: String?,
        val start: Long,
        val end: Long,
        val activeSeconds: Double,
        val deviceUuid: String?,
        val deviceName: String?,
        val logs: List<ClippedCalendarLog> = emptyList()
    )

    private data class IndexedRule(val rank: Int, val matcher: AppRulesEngine.PatternMatcher)
    private data class CompiledGroup(val id: Long, val name: String, val matcher: AppRulesEngine.PatternMatcher, val specificity: Int)
    private data class UsageSkipRule(val pattern: String, val matcher: AppRulesEngine.PatternMatcher?)

    class CompiledRules private constructor(
        val version: Long,
        val categories: List<CategoryRow>,
        val regexes: List<CategoryRegexRow>,
        val appGroups: List<AppGroupRow>,
        val skippedApps: List<SkippedAppRow>,
        val unsupportedPatterns: List<String>,
        val topCategoriesByName: Map<String, CategoryRow>,
        private val orderedCategoryNames: Array<String>,
        private val exactMap: Map<String, Int>,
        private val exactCiMap: Map<String, Int>,
        private val nonExactRules: List<IndexedRule>,
        private val skippedMatchers: List<AppRulesEngine.PatternMatcher>,
        private val usageSkipRules: List<UsageSkipRule>,
        private val groupMatchers: List<CompiledGroup>
    ) {
        val hasDesktopRules: Boolean = categories.isNotEmpty() && regexes.isNotEmpty()

        private val categoryCache = ConcurrentHashMap<String, String>()
        private val remoteCategoryCache = ConcurrentHashMap<String, String>()
        private val groupCache = ConcurrentHashMap<String, String>()
        private val usageSkipCache = ConcurrentHashMap<String, Boolean>()
        private val remoteUsageSkipCache = ConcurrentHashMap<String, Boolean>()

        fun categoryFor(appName: String, appLabel: String?, packageName: String, isRemote: Boolean): String? {
            if (isRemote) {
                remoteCategoryCache[appName]?.let { return if (it == SKIPPED_SENTINEL) null else it }
                val resolved = computeCategory(listOf(appName.ifEmpty { "" }))
                if (remoteCategoryCache.size < MAX_CACHE_ENTRIES) {
                    remoteCategoryCache.putIfAbsent(appName, resolved ?: SKIPPED_SENTINEL)
                }
                return resolved
            }

            val key = "$appName\u0000${appLabel.orEmpty()}\u0000$packageName"
            categoryCache[key]?.let { return if (it == SKIPPED_SENTINEL) null else it }
            val candidates = ArrayList<String>(3)
            if (appName.isNotEmpty()) candidates.add(appName)
            if (!appLabel.isNullOrEmpty() && appLabel !in candidates) candidates.add(appLabel)
            if (packageName.isNotEmpty() && packageName !in candidates) candidates.add(packageName)
            if (candidates.isEmpty()) candidates.add("")
            val resolved = computeCategory(candidates)
            if (categoryCache.size < MAX_CACHE_ENTRIES) {
                categoryCache.putIfAbsent(key, resolved ?: SKIPPED_SENTINEL)
            }
            return resolved
        }

        private fun computeCategory(candidates: List<String>): String? {
            if (skippedMatchers.any { matcher -> candidates.any { matcher.matches(it) } }) {
                return null
            }
            var bestRank = Int.MAX_VALUE
            val checkCi = exactCiMap.isNotEmpty()
            for (candidate in candidates) {
                exactMap[candidate]?.let { if (it < bestRank) bestRank = it }
                if (checkCi) {
                    exactCiMap[candidate.lowercase(Locale.ROOT)]?.let { if (it < bestRank) bestRank = it }
                }
                for (rule in nonExactRules) {
                    if (rule.rank >= bestRank) break
                    if (rule.matcher.matches(candidate)) {
                        bestRank = rule.rank
                        break
                    }
                }
            }
            return if (bestRank < orderedCategoryNames.size) orderedCategoryNames[bestRank] else AppRulesEngine.FALLBACK_CATEGORY
        }

        fun matchingAppGroup(title: String): String? {
            if (groupMatchers.isEmpty()) return null
            groupCache[title]?.let { return if (it == SKIPPED_SENTINEL) null else it }
            val matched = groupMatchers.firstOrNull { it.matcher.matches(title) }?.name
            if (groupCache.size < MAX_CACHE_ENTRIES) {
                groupCache.putIfAbsent(title, matched ?: SKIPPED_SENTINEL)
            }
            return matched
        }

        fun resolveAppGroup(title: String): String = matchingAppGroup(title) ?: title

        fun isSkippedForUsage(packageName: String, appLabel: String?, isRemote: Boolean = false): Boolean {
            if (usageSkipRules.isEmpty()) return false
            if (isRemote && packageName == appLabel) {
                remoteUsageSkipCache[packageName]?.let { return it }
                val skipped = computeUsageSkipped(packageName, packageName)
                if (remoteUsageSkipCache.size < MAX_CACHE_ENTRIES) {
                    remoteUsageSkipCache.putIfAbsent(packageName, skipped)
                }
                return skipped
            }
            val key = "$packageName\u0000${appLabel.orEmpty()}"
            usageSkipCache[key]?.let { return it }
            val skipped = computeUsageSkipped(packageName, appLabel)
            if (usageSkipCache.size < MAX_CACHE_ENTRIES) {
                usageSkipCache.putIfAbsent(key, skipped)
            }
            return skipped
        }

        private fun computeUsageSkipped(packageName: String, appLabel: String?): Boolean {
            val candidates = ArrayList<String>(3)
            val cleanLabel = appLabel?.takeIf { it.isNotEmpty() }
            val cleanPkg = packageName.takeIf { it.isNotEmpty() }
            if (cleanLabel != null) candidates.add(cleanLabel)
            if (cleanPkg != null && cleanPkg != cleanLabel) candidates.add(cleanPkg)
            if (cleanPkg != null && cleanLabel != null) candidates.add("$cleanPkg $cleanLabel")
            if (candidates.isEmpty()) candidates.add("")
            return usageSkipRules.any { (pattern, matcher) ->
                if (matcher != null) candidates.any { matcher.matches(it) }
                else candidates.any { it.contains(pattern, ignoreCase = true) }
            }
        }

        companion object {
            fun compile(
                version: Long,
                categories: List<CategoryRow>,
                regexes: List<CategoryRegexRow>,
                appGroups: List<AppGroupRow>,
                skippedApps: List<SkippedAppRow>
            ): CompiledRules {
                val byId = categories.associateBy { it.id }
                val topCategoriesByName = categories.filter { it.parentId == null }.associateBy { it.name }

                data class RawOrdered(
                    val topPriority: Int,
                    val isParentRule: Int,
                    val ownPriority: Int,
                    val index: Int,
                    val category: String,
                    val matcher: AppRulesEngine.PatternMatcher
                )

                val rawOrdered = ArrayList<RawOrdered>(regexes.size)
                regexes.forEachIndexed { index, rule ->
                    val cat = byId[rule.categoryId] ?: return@forEachIndexed
                    val parent = cat.parentId?.let { byId[it] }
                    if (cat.parentId != null && parent == null) return@forEachIndexed
                    val matcher = AppRulesEngine.compileMatcher(rule.pattern) ?: return@forEachIndexed
                    rawOrdered.add(
                        RawOrdered(
                            topPriority = parent?.priority ?: cat.priority,
                            isParentRule = if (parent != null) 0 else 1,
                            ownPriority = if (parent != null) cat.priority else 0,
                            index = index,
                            category = parent?.name ?: cat.name,
                            matcher = matcher
                        )
                    )
                }
                rawOrdered.sortWith(
                    compareByDescending<RawOrdered> { it.topPriority }
                        .thenBy { it.isParentRule }
                        .thenByDescending { it.ownPriority }
                        .thenBy { it.index }
                )

                val orderedCategoryNames = Array(rawOrdered.size) { rawOrdered[it].category }
                val exactMap = HashMap<String, Int>(rawOrdered.size)
                val exactCiMap = HashMap<String, Int>()
                val nonExactRules = ArrayList<IndexedRule>()
                rawOrdered.forEachIndexed { rank, item ->
                    val m = item.matcher
                    if (m is AppRulesEngine.PatternMatcher.Exact) {
                        if (m.ignoreCase) {
                            exactCiMap.putIfAbsent(m.literal.lowercase(Locale.ROOT), rank)
                        } else {
                            exactMap.putIfAbsent(m.literal, rank)
                        }
                    } else {
                        nonExactRules.add(IndexedRule(rank, m))
                    }
                }

                val skippedMatchers = skippedApps.mapNotNull { AppRulesEngine.compileMatcher(it.pattern) }
                val usageSkipRules = skippedApps.map { UsageSkipRule(it.pattern, AppRulesEngine.compileMatcher(it.pattern)) }

                val groupMatchers = appGroups.mapNotNull { group ->
                    val matcher = AppRulesEngine.compileMatcher(group.pattern) ?: return@mapNotNull null
                    val specificity = group.pattern.count { it.isLetterOrDigit() }
                    CompiledGroup(group.id, group.name, matcher, specificity)
                }.sortedWith(compareByDescending<CompiledGroup> { it.specificity }.thenBy { it.id })

                val allPatterns = LinkedHashSet<String>(regexes.size + appGroups.size + skippedApps.size)
                for (r in regexes) allPatterns.add(r.pattern)
                for (g in appGroups) allPatterns.add(g.pattern)
                for (s in skippedApps) allPatterns.add(s.pattern)
                val unsupported = allPatterns.filter { !AppRulesEngine.isValidPattern(it) }

                return CompiledRules(
                    version = version,
                    categories = categories,
                    regexes = regexes,
                    appGroups = appGroups,
                    skippedApps = skippedApps,
                    unsupportedPatterns = unsupported,
                    topCategoriesByName = topCategoriesByName,
                    orderedCategoryNames = orderedCategoryNames,
                    exactMap = exactMap,
                    exactCiMap = exactCiMap,
                    nonExactRules = nonExactRules,
                    skippedMatchers = skippedMatchers,
                    usageSkipRules = usageSkipRules,
                    groupMatchers = groupMatchers
                )
            }
        }
    }

    private class MutableBlock(
        val id: String,
        val packageName: String,
        val title: String,
        val color: String?,
        var start: Long,
        var end: Long,
        var activeSeconds: Double,
        val deviceUuid: String?,
        val deviceName: String?,
        val logs: MutableList<ClippedCalendarLog>
    )

    fun buildRangeBlocks(
        logs: List<RawCalendarLog>,
        dayBounds: LongArray,
        settings: GroupingSettings,
        rules: CompiledRules
    ): List<CalendarBlock> {
        val dayCount = dayBounds.size - 1
        if (dayCount <= 0 || logs.isEmpty()) return emptyList()
        val buckets = Array(dayCount) { ArrayList<RawCalendarLog>() }
        for (log in logs) {
            var dayIndex = firstDayIndex(dayBounds, dayCount, log.startTimestamp)
            while (dayIndex < dayCount && dayBounds[dayIndex] < log.endTimestamp) {
                if (log.startTimestamp < dayBounds[dayIndex + 1] && log.endTimestamp > dayBounds[dayIndex]) {
                    buckets[dayIndex].add(log)
                }
                dayIndex++
            }
        }
        val result = ArrayList<CalendarBlock>()
        for (i in 0 until dayCount) {
            val bucket = buckets[i]
            if (bucket.isEmpty()) continue
            result.addAll(buildDayBlocks(bucket, dayBounds[i], dayBounds[i + 1], settings, rules, collectLogs = false))
        }
        return result
    }

    private fun firstDayIndex(dayBounds: LongArray, dayCount: Int, startTimestamp: Long): Int {
        var lo = 0
        var hi = dayCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (dayBounds[mid + 1] <= startTimestamp) lo = mid + 1 else hi = mid
        }
        return lo
    }

    fun buildDayBlocks(
        logs: List<RawCalendarLog>,
        dayStart: Long,
        dayEnd: Long,
        settings: GroupingSettings,
        rules: CompiledRules,
        collectLogs: Boolean = false
    ): List<CalendarBlock> {
        if (logs.isEmpty()) return emptyList()
        return if (rules.hasDesktopRules) {
            buildDesktopCategoryDayBlocks(logs, dayStart, dayEnd, settings, rules, collectLogs)
        } else {
            buildPerAppDayBlocks(logs, dayStart, dayEnd, settings, collectLogs)
        }
    }

    private fun buildDesktopCategoryDayBlocks(
        logs: List<RawCalendarLog>,
        dayStart: Long,
        dayEnd: Long,
        settings: GroupingSettings,
        rules: CompiledRules,
        collectLogs: Boolean
    ): List<CalendarBlock> {
        val ordered = ArrayList<ClippedCalendarLog>(logs.size)
        for (log in logs) {
            val from = maxOf(dayStart, log.startTimestamp)
            val to = minOf(dayEnd, log.endTimestamp)
            val dur = minOf(log.duration.toDouble(), maxOf(0.0, (to - from) / 1000.0))
            if (dur > 0.0) ordered.add(ClippedCalendarLog(log, from, to, dur))
        }
        if (ordered.isEmpty()) return emptyList()
        ordered.sortWith(compareBy<ClippedCalendarLog> { it.startTimestamp }.thenBy { it.raw.id })

        val seeds = ArrayList<MutableBlock>()
        val byCategory = HashMap<String, MutableList<MutableBlock>>()
        val shortLogs = ArrayList<Pair<ClippedCalendarLog, String>>()

        for (clipped in ordered) {
            val raw = clipped.raw
            val category = rules.categoryFor(raw.appName, raw.appLabel, raw.packageName, raw.isRemote) ?: continue
            if (clipped.duration < settings.minLogDuration) {
                shortLogs.add(clipped to category)
                continue
            }
            val previous = seeds.lastOrNull()
            if (previous != null && previous.title == category && clipped.startTimestamp <= previous.end) {
                previous.end = maxOf(previous.end, clipped.endTimestamp)
                previous.activeSeconds += clipped.duration
                if (collectLogs) previous.logs.add(clipped)
                continue
            }
            val block = MutableBlock(
                id = "$dayStart:${raw.deviceUuid}:${raw.id}",
                packageName = category,
                title = category,
                color = rules.topCategoriesByName[category]?.color,
                start = clipped.startTimestamp,
                end = clipped.endTimestamp,
                activeSeconds = clipped.duration,
                deviceUuid = null,
                deviceName = null,
                logs = if (collectLogs) mutableListOf(clipped) else mutableListOf()
            )
            seeds.add(block)
            byCategory.getOrPut(category) { ArrayList() }.add(block)
        }

        val maxDistancePlusOne = settings.maxAttachDistance * 1000L + 1L
        for ((clipped, category) in shortLogs) {
            var best: MutableBlock? = null
            var distance = maxDistancePlusOne
            val candidates = byCategory[category] ?: continue
            for (block in candidates) {
                if (block.start - clipped.startTimestamp >= distance) break
                val gap = maxOf(0L, block.start - clipped.startTimestamp, clipped.startTimestamp - block.end)
                if (gap < distance) {
                    best = block
                    distance = gap
                    if (gap == 0L) break
                }
            }
            if (best != null) {
                best.activeSeconds += clipped.duration
                if (collectLogs) best.logs.add(clipped)
            }
        }

        val lookaheadMs = settings.lookaheadWindow * 1000L
        val merged = ArrayList<MutableBlock>(seeds.size)
        val latest = HashMap<String, MutableBlock>()
        for (block in seeds) {
            val prior = latest[block.title]
            if (prior != null && block.start - prior.end <= lookaheadMs) {
                prior.end = maxOf(prior.end, block.end)
                prior.activeSeconds += block.activeSeconds
                if (collectLogs) prior.logs.addAll(block.logs)
            } else {
                merged.add(block)
                latest[block.title] = block
            }
        }

        val result = ArrayList<CalendarBlock>(merged.size)
        for (block in merged) {
            if (block.activeSeconds >= settings.minTimeblockDuration &&
                rules.topCategoriesByName[block.title]?.isVisible != false
            ) {
                result.add(
                    CalendarBlock(
                        id = block.id,
                        dayStart = dayStart,
                        dayEnd = dayEnd,
                        packageName = block.packageName,
                        title = block.title,
                        color = block.color,
                        start = block.start,
                        end = block.end,
                        activeSeconds = block.activeSeconds,
                        deviceUuid = null,
                        deviceName = null,
                        logs = if (collectLogs) block.logs else emptyList()
                    )
                )
            }
        }
        return result
    }

    private fun buildPerAppDayBlocks(
        logs: List<RawCalendarLog>,
        dayStart: Long,
        dayEnd: Long,
        settings: GroupingSettings,
        collectLogs: Boolean
    ): List<CalendarBlock> {
        val ordered = ArrayList<ClippedCalendarLog>(logs.size)
        for (log in logs) {
            val from = maxOf(dayStart, log.startTimestamp)
            val to = minOf(dayEnd, log.endTimestamp)
            val dur = minOf(log.duration.toDouble(), maxOf(0.0, (to - from) / 1000.0))
            if (dur >= settings.minLogDuration) ordered.add(ClippedCalendarLog(log, from, to, dur))
        }
        if (ordered.isEmpty()) return emptyList()
        ordered.sortBy { it.startTimestamp }

        val maxAttachMs = settings.maxAttachDistance * 1000L
        val blocks = ArrayList<MutableBlock>()
        val blocksByKey = HashMap<Pair<String, String>, MutableList<MutableBlock>>()
        for (clipped in ordered) {
            val raw = clipped.raw
            val key = raw.deviceUuid to raw.packageName
            val list = blocksByKey[key]
            var target: MutableBlock? = null
            if (list != null) {
                for (i in list.lastIndex downTo 0) {
                    val candidate = list[i]
                    if (clipped.startTimestamp - candidate.end <= maxAttachMs) {
                        target = candidate
                        break
                    }
                }
            }
            if (target != null) {
                target.end = maxOf(target.end, clipped.endTimestamp)
                target.activeSeconds += clipped.duration
                if (collectLogs) target.logs.add(clipped)
            } else {
                val created = MutableBlock(
                    id = "$dayStart:${raw.deviceUuid}:${raw.id}",
                    packageName = raw.packageName,
                    title = raw.appName,
                    color = null,
                    start = clipped.startTimestamp,
                    end = clipped.endTimestamp,
                    activeSeconds = clipped.duration,
                    deviceUuid = raw.deviceUuid,
                    deviceName = raw.deviceName,
                    logs = if (collectLogs) mutableListOf(clipped) else mutableListOf()
                )
                blocks.add(created)
                blocksByKey.getOrPut(key) { ArrayList() }.add(created)
            }
        }

        val lookaheadMs = settings.lookaheadWindow * 1000L
        val merged = ArrayList<MutableBlock>(blocks.size)
        val mergedByKey = HashMap<Pair<String, String>, MutableList<MutableBlock>>()
        for (block in blocks) {
            val key = (block.deviceUuid ?: "") to block.packageName
            val list = mergedByKey[key]
            var existing: MutableBlock? = null
            if (list != null) {
                for (i in list.lastIndex downTo 0) {
                    val candidate = list[i]
                    if (block.start - candidate.end <= lookaheadMs) {
                        existing = candidate
                        break
                    }
                }
            }
            if (existing != null) {
                existing.end = maxOf(existing.end, block.end)
                existing.activeSeconds += block.activeSeconds
                if (collectLogs) existing.logs.addAll(block.logs)
            } else {
                merged.add(block)
                mergedByKey.getOrPut(key) { ArrayList() }.add(block)
            }
        }

        val result = ArrayList<CalendarBlock>(merged.size)
        for (block in merged) {
            if (block.activeSeconds >= settings.minTimeblockDuration) {
                result.add(
                    CalendarBlock(
                        id = block.id,
                        dayStart = dayStart,
                        dayEnd = dayEnd,
                        packageName = block.packageName,
                        title = block.title,
                        color = null,
                        start = block.start,
                        end = block.end,
                        activeSeconds = block.activeSeconds,
                        deviceUuid = block.deviceUuid,
                        deviceName = block.deviceName,
                        logs = if (collectLogs) block.logs else emptyList()
                    )
                )
            }
        }
        return result
    }
}
