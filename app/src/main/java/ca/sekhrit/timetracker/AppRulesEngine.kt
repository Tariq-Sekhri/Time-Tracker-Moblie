package ca.sekhrit.timetracker

import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName

/**
 * Pure Kotlin Full-Sync normalization, validation, and rule-matching engine shared
 * by Android persistence, sync, tracking services, and JVM unit tests.
 */
object AppRulesEngine {
    const val FALLBACK_CATEGORY = "Miscellaneous"
    const val DEFAULT_MISC_COLOR = "#9c9c9c"
    const val MAX_PATTERN_BYTES = 2_000

    private val canonicalGson = GsonBuilder().serializeNulls().create()
    private val rustHexEscape = Regex("""\\x\{([0-9a-fA-F]+)\}""")
    private val rustCapture = Regex("""(?<!\\)\(\?P?<[^=!>][^>]*>""")
    private val rustFlags = Regex("""(?<!\\)\(\?([imsuUxR-]+)([:)])""")
    private val javaGroup = Regex("""\(\?(?:[=!>]|<[=!])""")
    private val possessive = Regex("""(?:[+*?]|\{\d+(?:,\d*)?\})\+""")
    private val posixClass = Regex("""\[:(\^?)(alnum|alpha|ascii|blank|cntrl|digit|graph|lower|print|punct|space|upper|word|xdigit):\]""")
    private val posixRanges = mapOf(
        "alnum" to "A-Za-z0-9", "alpha" to "A-Za-z", "ascii" to "\\x00-\\x7F",
        "blank" to " \\t", "cntrl" to "\\x00-\\x1F\\x7F", "digit" to "0-9",
        "graph" to "\\x21-\\x7E", "lower" to "a-z", "print" to "\\x20-\\x7E",
        "punct" to "\\x21-\\x2F\\x3A-\\x40\\x5B-\\x60\\x7B-\\x7E", "space" to " \\t\\r\\n\\x0B\\x0C",
        "upper" to "A-Z", "word" to "A-Za-z0-9_", "xdigit" to "A-Fa-f0-9",
    )

    data class SyncedCategory(
        val name: String,
        @SerializedName("parent_name") val parentName: String? = null,
        val color: String? = null,
        val priority: Int = 0,
        @SerializedName("regex_enabled") val regexEnabled: Boolean = true,
        @SerializedName("is_visible") val isVisible: Boolean = true,
        @SerializedName("in_stats") val inStats: Boolean = true
    )

    data class SyncedCategoryRule(
        @SerializedName("category_name") val categoryName: String,
        @SerializedName("parent_name") val parentName: String? = null,
        val regex: String
    )

    data class SyncedManualRule(
        @SerializedName("category_path") val categoryPath: String,
        val regex: String
    )

    data class SyncedAppGroup(
        val name: String,
        val regex: String
    )

    data class SyncedSettings(
        @SerializedName("day_start_hour") val dayStartHour: Int = 6,
        @SerializedName("min_log_duration") val minLogDuration: Int = 1,
        @SerializedName("max_attach_distance") val maxAttachDistance: Int = 400,
        @SerializedName("lookahead_window") val lookaheadWindow: Int = 500,
        @SerializedName("min_timeblock_duration") val minTimeblockDuration: Int = 300
    )

    data class RulesPayload(
        val categories: List<SyncedCategory> = emptyList(),
        @SerializedName("category_rules") val categoryRules: List<SyncedCategoryRule> = emptyList(),
        @SerializedName("manual_rules") val manualRules: List<SyncedManualRule> = emptyList(),
        @SerializedName("app_groups") val appGroups: List<SyncedAppGroup> = emptyList(),
        @SerializedName("skipped_apps") val skippedApps: List<String> = emptyList(),
        val settings: SyncedSettings? = null
    )

    data class RulesSnapshot(
        val revision: Long = 0L,
        val payload: RulesPayload = RulesPayload()
    )

    data class RulesUpdate(
        @SerializedName("operation_id") val operationId: String,
        @SerializedName("base_revision") val baseRevision: Long,
        val payload: RulesPayload
    )

    private val defaultAndroidRulesByCategory: Map<String, Set<String>> = mapOf(
        "Miscellaneous" to setOf(".*"),
        "Social" to setOf(".*tiktok.*", ".*instagram.*", ".*facebook.*", ".*twitter.*", ".*reddit.*"),
        "Watching" to setOf(".*youtube.*", ".*netflix.*", ".*twitch.*", ".*primevideo.*", ".*disneyplus.*"),
        "Communication" to setOf(".*whatsapp.*", ".*discord.*", ".*messenger.*", ".*telegram.*", ".*slack.*"),
        "Productivity" to setOf(".*docs.*", ".*sheets.*", ".*outlook.*", ".*gmail.*", ".*calendar.*", ".*chrome.*"),
        "Games" to setOf(".*candycrush.*", ".*roblox.*", ".*genshin.*", ".*pubg.*")
    )

    fun factoryRules(settings: SyncedSettings): RulesPayload {
        val categories = listOf(
            SyncedCategory(FALLBACK_CATEGORY, color = DEFAULT_MISC_COLOR),
            SyncedCategory("Social", color = "#e91e63", priority = 10),
            SyncedCategory("Watching", color = "#ff9800", priority = 20),
            SyncedCategory("Communication", color = "#4caf50", priority = 30),
            SyncedCategory("Productivity", color = "#2196f3", priority = 40),
            SyncedCategory("Games", color = "#9c27b0", priority = 50),
        )
        val rules = categories.flatMap { category ->
            defaultAndroidRulesByCategory.getValue(category.name).map { SyncedCategoryRule(category.name, regex = it) }
        }
        return normalize(RulesPayload(categories = categories, categoryRules = rules, settings = settings))
    }

    private fun <T : Any, K> applyLocalRows(base: List<T>, local: List<T>, remote: List<T>, key: (T) -> K): List<T> {
        if (base == local) return remote
        val baseRows = base.associateBy(key)
        val localRows = local.associateBy(key)
        val remoteRows = remote.associateBy(key)
        return local.mapNotNull { row ->
            val id = key(row)
            if (baseRows[id] != row) row else remoteRows[id]
        } + remote.filter { key(it) !in baseRows && key(it) !in localRows }
    }

    fun applyLocalDelta(base: RulesPayload, local: RulesPayload, remote: RulesPayload): RulesPayload {
        val before = base.settings
        val edited = local.settings
        val synced = remote.settings
        val settings = if (before != null && edited != null && synced != null) {
            fun pick(base: Int, local: Int, remote: Int) = if (local == base) remote else local
            SyncedSettings(
                pick(before.dayStartHour, edited.dayStartHour, synced.dayStartHour),
                pick(before.minLogDuration, edited.minLogDuration, synced.minLogDuration),
                pick(before.maxAttachDistance, edited.maxAttachDistance, synced.maxAttachDistance),
                pick(before.lookaheadWindow, edited.lookaheadWindow, synced.lookaheadWindow),
                pick(before.minTimeblockDuration, edited.minTimeblockDuration, synced.minTimeblockDuration),
            )
        } else if (edited == before) synced else edited
        return normalize(RulesPayload(
            categories = applyLocalRows(base.categories, local.categories, remote.categories) { it.parentName to it.name },
            categoryRules = applyLocalRows(base.categoryRules, local.categoryRules, remote.categoryRules) {
                Triple(it.parentName, it.categoryName, it.regex)
            },
            manualRules = applyLocalRows(base.manualRules, local.manualRules, remote.manualRules) { it.categoryPath to it.regex },
            appGroups = applyLocalRows(base.appGroups, local.appGroups, remote.appGroups) { it.regex },
            skippedApps = applyLocalRows(base.skippedApps, local.skippedApps, remote.skippedApps) { it },
            settings = settings,
        ))
    }

    fun normalize(raw: RulesPayload): RulesPayload {
        // Guard against Gson Unsafe allocation leaving Kotlin non-null lists null when fields omit.
        @Suppress("USELESS_ELVIS")
        val rawCategories = raw.categories ?: emptyList()
        @Suppress("USELESS_ELVIS")
        val rawCategoryRules = raw.categoryRules ?: emptyList()
        @Suppress("USELESS_ELVIS")
        val rawManualRules = raw.manualRules ?: emptyList()
        @Suppress("USELESS_ELVIS")
        val rawAppGroups = raw.appGroups ?: emptyList()
        @Suppress("USELESS_ELVIS")
        val rawSkipped = raw.skippedApps ?: emptyList()

        val seenCats = HashSet<Pair<String?, String>>()
        val cleanedCats = mutableListOf<SyncedCategory>()
        for (cat in rawCategories) {
            val name = cat.name.trim()
            val parent = cat.parentName?.trim()?.takeIf { it.isNotEmpty() }
            val color = cat.color?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
            if (name.isEmpty()) continue
            if (name == FALLBACK_CATEGORY && parent != null) continue
            val priority = if (name == FALLBACK_CATEGORY && parent == null) 0 else cat.priority
            if (seenCats.add(parent to name)) {
                cleanedCats.add(
                    cat.copy(
                        name = name,
                        parentName = parent,
                        color = color,
                        priority = priority
                    )
                )
            }
        }
        if (cleanedCats.isNotEmpty() &&
            cleanedCats.none { it.parentName == null && it.name == FALLBACK_CATEGORY }
        ) {
            cleanedCats.add(
                SyncedCategory(
                    name = FALLBACK_CATEGORY,
                    parentName = null,
                    color = DEFAULT_MISC_COLOR,
                    priority = 0,
                    regexEnabled = true,
                    isVisible = true,
                    inStats = true
                )
            )
        }
        val topLevelNames = cleanedCats.asSequence()
            .filter { it.parentName == null }
            .map { it.name }
            .toSet()
        val finalCats = cleanedCats
            .filter { it.parentName == null || it.parentName in topLevelNames }
            .sortedWith(
                compareBy<SyncedCategory>(
                    { it.parentName != null },
                    { it.parentName ?: "" },
                    { it.name }
                )
            )
        val validCats = finalCats.mapTo(HashSet()) { it.parentName to it.name }

        val seenRules = HashSet<Triple<String?, String, String>>()
        val cleanedRules = mutableListOf<SyncedCategoryRule>()
        for (rule in rawCategoryRules) {
            val catName = rule.categoryName.trim()
            val parent = rule.parentName?.trim()?.takeIf { it.isNotEmpty() }
            val pattern = rule.regex // Intentionally preserve whitespace (e.g. " - PDF").
            if (pattern.trim().isEmpty()) continue
            val key = Triple(parent, catName, pattern)
            if ((parent to catName) in validCats && seenRules.add(key)) {
                cleanedRules.add(rule.copy(categoryName = catName, parentName = parent, regex = pattern))
            }
        }
        if (finalCats.isNotEmpty() &&
            cleanedRules.none { it.parentName == null && it.categoryName == FALLBACK_CATEGORY && it.regex == ".*" }
        ) {
            cleanedRules.add(SyncedCategoryRule(FALLBACK_CATEGORY, null, ".*"))
        }
        val seenManual = HashSet<Pair<String, String>>()
        val finalManual = mutableListOf<SyncedManualRule>()
        for (rule in rawManualRules) {
            val path = rule.categoryPath.trim()
            if (path.isEmpty() || rule.regex.trim().isEmpty()) continue
            if (seenManual.add(path to rule.regex)) {
                finalManual.add(rule.copy(categoryPath = path))
            }
        }

        val seenGroups = HashSet<String>()
        val finalGroups = mutableListOf<SyncedAppGroup>()
        for (group in rawAppGroups) {
            val name = group.name.trim()
            if (name.isEmpty() || group.regex.trim().isEmpty()) continue
            if (seenGroups.add(group.regex)) {
                finalGroups.add(group.copy(name = name))
            }
        }

        val seenSkipped = HashSet<String>()
        val finalSkipped = mutableListOf<String>()
        for (pattern in rawSkipped) {
            if (pattern.trim().isEmpty()) continue
            if (seenSkipped.add(pattern)) {
                finalSkipped.add(pattern)
            }
        }
        finalSkipped.sort()

        val finalSettings = raw.settings?.let { s ->
            SyncedSettings(
                dayStartHour = s.dayStartHour.coerceIn(0, 23),
                minLogDuration = s.minLogDuration.coerceIn(1, 86_400),
                maxAttachDistance = s.maxAttachDistance.coerceIn(0, 86_400),
                lookaheadWindow = s.lookaheadWindow.coerceIn(0, 86_400),
                minTimeblockDuration = s.minTimeblockDuration.coerceIn(1, 86_400)
            )
        }

        return RulesPayload(
            categories = finalCats,
            categoryRules = cleanedRules,
            manualRules = finalManual,
            appGroups = finalGroups,
            skippedApps = finalSkipped,
            settings = finalSettings
        )
    }

    fun canonicalJson(payload: RulesPayload): String = canonicalGson.toJson(normalize(payload))

    fun compileRegex(pattern: String): Regex? {
        if (pattern.trim().isEmpty()) return null
        val portable = posixClass.replace(pattern) { match ->
            val range = posixRanges.getValue(match.groupValues[2])
            if (match.groupValues[1].isEmpty()) range else "[^$range]"
        }
        val withoutCaptures = rustCapture.replace(portable, "(?:")
        val compatible = rustFlags.replace(withoutCaptures) { match ->
            val flags = match.groupValues[1].filterNot { it == 'U' || it == 'u' }.trimEnd('-')
            val end = match.groupValues[2]
            if (flags.isEmpty()) (if (end == ":") "(?:" else "") else "(?$flags$end"
        }
        val translated = rustHexEscape.replace(compatible) { match ->
            val codePoint = match.groupValues[1].toIntOrNull(16) ?: return@replace match.value
            if (codePoint in 0..0xFFFF) {
                String.format("\\u%04X", codePoint)
            } else if (codePoint <= Character.MAX_CODE_POINT) {
                val hi = Character.highSurrogate(codePoint).code
                val lo = Character.lowSurrogate(codePoint).code
                String.format("\\u%04X\\u%04X", hi, lo)
            } else {
                match.value
            }
        }
        return runCatching { Regex(translated) }.getOrNull()
    }

    sealed class PatternMatcher {
        data class Exact(val literal: String, val ignoreCase: Boolean) : PatternMatcher()
        data class Contains(val literal: String, val ignoreCase: Boolean) : PatternMatcher()
        data class StartsWith(val literal: String, val ignoreCase: Boolean) : PatternMatcher()
        data class EndsWith(val literal: String, val ignoreCase: Boolean) : PatternMatcher()
        data class GeneralRegex(val regex: Regex) : PatternMatcher()

        fun matches(text: String): Boolean = when (this) {
            is Exact -> text.equals(literal, ignoreCase = ignoreCase)
            is Contains -> text.contains(literal, ignoreCase = ignoreCase)
            is StartsWith -> text.startsWith(literal, ignoreCase = ignoreCase)
            is EndsWith -> text.endsWith(literal, ignoreCase = ignoreCase)
            is GeneralRegex -> regex.containsMatchIn(text)
        }
    }

    private const val SIMPLE_ESCAPABLE = "\\.^$*+?()[]{}|-"
    private const val REGEX_META = ".^$*+?()[]{}|"

    /**
     * Parses literal and anchored-literal patterns without compiling java.util.regex.Pattern.
     * Escapes are restricted to standard regex metacharacters valid in Rust, Java, and JS `u`-mode.
     */
    fun parseSimplePattern(pattern: String): PatternMatcher? {
        if (pattern.trim().isEmpty()) return null
        var idx = 0
        var ignoreCase = false
        if (pattern.startsWith("(?i)")) {
            ignoreCase = true
            idx += 4
        }
        var anchoredStart = false
        if (idx < pattern.length && pattern[idx] == '^') {
            anchoredStart = true
            idx += 1
        }
        var anchoredEnd = false
        val sb = StringBuilder(pattern.length - idx)
        while (idx < pattern.length) {
            val ch = pattern[idx]
            if (ch == '\\') {
                if (idx + 1 >= pattern.length) return null
                val next = pattern[idx + 1]
                if (next !in SIMPLE_ESCAPABLE) return null
                sb.append(next)
                idx += 2
                continue
            }
            if (ch == '$' && idx == pattern.length - 1) {
                anchoredEnd = true
                break
            }
            if (ch in REGEX_META) return null
            sb.append(ch)
            idx++
        }
        val literal = sb.toString()
        return when {
            anchoredStart && anchoredEnd -> PatternMatcher.Exact(literal, ignoreCase)
            anchoredStart -> PatternMatcher.StartsWith(literal, ignoreCase)
            anchoredEnd -> PatternMatcher.EndsWith(literal, ignoreCase)
            else -> PatternMatcher.Contains(literal, ignoreCase)
        }
    }

    fun compileMatcher(pattern: String): PatternMatcher? =
        parseSimplePattern(pattern) ?: compileRegex(pattern)?.let { PatternMatcher.GeneralRegex(it) }

    fun validatePattern(pattern: String) {
        require(pattern.trim().isNotEmpty()) { "Pattern cannot be empty" }
        require(pattern.toByteArray(Charsets.UTF_8).size <= MAX_PATTERN_BYTES) {
            "Pattern cannot exceed $MAX_PATTERN_BYTES bytes"
        }
        if (parseSimplePattern(pattern) != null) return
        require(!hasJavaOnlySyntax(pattern)) { "This pattern is not supported by Time Tracker sync" }
        requireNotNull(compileRegex(pattern)) { "Invalid regex pattern" }
    }

    fun isValidPattern(pattern: String): Boolean = runCatching { validatePattern(pattern) }.isSuccess

    private fun hasJavaOnlySyntax(pattern: String): Boolean {
        var depth = 0
        var index = 0
        while (index < pattern.length) {
            val char = pattern[index]
            if (char == '\\' && index + 1 < pattern.length) {
                if (depth == 0 && (pattern[index + 1] in '1'..'9' || pattern.startsWith("\\k<", index))) return true
                index += 2
                continue
            }
            if (depth == 0 && (javaGroup.matchAt(pattern, index) != null || possessive.matchAt(pattern, index) != null)) return true
            if (char == '[') depth++
            if (char == ']' && depth > 0) depth--
            index++
        }
        return false
    }

    fun isValidHexColor(color: String): Boolean =
        color.length == 7 && color[0] == '#' && color.substring(1).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    fun matchesSkipped(pattern: String, packageName: String, appLabel: String?): Boolean {
        if (pattern.trim().isEmpty()) return false
        val candidates = mutableListOf<String>()
        val cleanLabel = appLabel?.takeIf { it.isNotEmpty() }
        val cleanPkg = packageName.takeIf { it.isNotEmpty() }
        if (cleanLabel != null) candidates.add(cleanLabel)
        if (cleanPkg != null && cleanPkg != cleanLabel) candidates.add(cleanPkg)
        if (cleanPkg != null && cleanLabel != null) candidates.add("$cleanPkg $cleanLabel")
        if (candidates.isEmpty()) candidates.add("")
        val compiled = compileRegex(pattern)
        return if (compiled != null) {
            candidates.any { compiled.containsMatchIn(it) }
        } else {
            candidates.any { it.contains(pattern, ignoreCase = true) }
        }
    }

    /**
     * Sorts rules identically to Desktop `category_match.rs`:
     * a subcategory runs inside its parent's priority slot and ahead of its parent's own rules.
     */
    fun orderedCategoryRules(
        categories: List<SyncedCategory>,
        rules: List<SyncedCategoryRule>
    ): List<Pair<SyncedCategoryRule, Regex>> {
        val byKey = categories.associateBy { it.parentName to it.name }
        val parents = categories.filter { it.parentName == null }.associateBy { it.name }
        data class Ordered(
            val topPriority: Int,
            val isParentRule: Int,
            val ownPriority: Int,
            val index: Int,
            val rule: SyncedCategoryRule,
            val regex: Regex
        )
        val items = mutableListOf<Ordered>()
        rules.forEachIndexed { idx, rule ->
            val target = byKey[rule.parentName to rule.categoryName] ?: return@forEachIndexed
            val regex = compileRegex(rule.regex) ?: return@forEachIndexed
            val parent = rule.parentName?.let { parents[it] }
            items.add(
                Ordered(
                    topPriority = parent?.priority ?: target.priority,
                    isParentRule = if (parent != null) 0 else 1,
                    ownPriority = if (parent != null) target.priority else 0,
                    index = idx,
                    rule = rule,
                    regex = regex
                )
            )
        }
        items.sortWith(
            compareByDescending<Ordered> { it.topPriority }
                .thenBy { it.isParentRule }
                .thenByDescending { it.ownPriority }
                .thenBy { it.index }
        )
        return items.map { it.rule to it.regex }
    }

    fun resolveCategory(
        candidates: List<String>,
        categories: List<SyncedCategory>,
        rules: List<SyncedCategoryRule>
    ): String {
        val ordered = orderedCategoryRules(categories, rules)
        for ((rule, regex) in ordered) {
            if (candidates.any { regex.containsMatchIn(it) }) {
                return rule.parentName ?: rule.categoryName
            }
        }
        return FALLBACK_CATEGORY
    }

    fun resolveCategory(
        appName: String,
        categories: List<SyncedCategory>,
        rules: List<SyncedCategoryRule>
    ): String = resolveCategory(listOf(appName), categories, rules)

    fun resolveAppGroup(appName: String, groups: List<SyncedAppGroup>): String =
        matchingAppGroup(appName, groups) ?: appName

    fun matchingAppGroup(appName: String, groups: List<SyncedAppGroup>): String? {
        if (groups.isEmpty()) return null
        val matchers = groups.mapIndexedNotNull { idx, group ->
            val regex = compileRegex(group.regex) ?: return@mapIndexedNotNull null
            val specificity = group.regex.count { it.isLetterOrDigit() }
            Triple(specificity, idx, group.name to regex)
        }.sortedWith(compareByDescending<Triple<Int, Int, Pair<String, Regex>>> { it.first }.thenBy { it.second })

        return matchers.firstOrNull { (_, _, pair) -> pair.second.containsMatchIn(appName) }?.third?.first
    }

    fun isAndroidDefaultSeed(raw: RulesPayload): Boolean {
        val normalized = normalize(raw)
        if (normalized.appGroups.isNotEmpty() || normalized.skippedApps.isNotEmpty() || normalized.manualRules.isNotEmpty()) {
            return false
        }
        val expectedNames = defaultAndroidRulesByCategory.keys
        if (normalized.categories.any { it.parentName != null || it.name !in expectedNames }) {
            return false
        }
        return normalized.categoryRules.all { rule ->
            rule.parentName == null && defaultAndroidRulesByCategory[rule.categoryName]?.contains(rule.regex) == true
        }
    }
}
