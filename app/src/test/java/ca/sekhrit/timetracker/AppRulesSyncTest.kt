package ca.sekhrit.timetracker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRulesSyncTest {
    @Test
    fun joiningWithOneEditedSettingDoesNotUploadFactoryRules() {
        val defaults = AppRulesEngine.SyncedSettings()
        val factory = AppRulesEngine.factoryRules(defaults)
        val local = factory.copy(settings = defaults.copy(dayStartHour = 8))
        val remote = AppRulesEngine.normalize(AppRulesEngine.RulesPayload(
            categories = listOf(AppRulesEngine.SyncedCategory("Coding")),
            categoryRules = listOf(AppRulesEngine.SyncedCategoryRule("Coding", regex = "Editor")),
            settings = defaults.copy(dayStartHour = 5, minTimeblockDuration = 400),
        ))
        val merged = AppRulesEngine.applyLocalDelta(factory, local, remote)
        assertEquals(remote.categories, merged.categories)
        assertEquals(remote.categoryRules, merged.categoryRules)
        assertEquals(remote.settings!!.copy(dayStartHour = 8), merged.settings)
    }

    @Test
    fun editMadeDuringUploadReplacesTheAcknowledgedPattern() {
        val sent = AppRulesEngine.normalize(AppRulesEngine.RulesPayload(
            categories = listOf(AppRulesEngine.SyncedCategory("Coding")),
            categoryRules = listOf(AppRulesEngine.SyncedCategoryRule("Coding", regex = "First save")),
        ))
        val local = sent.copy(categoryRules = sent.categoryRules.map {
            if (it.categoryName == "Coding") it.copy(regex = "Second save") else it
        })
        val remote = sent.copy(skippedApps = listOf("Other device"))
        val merged = AppRulesEngine.applyLocalDelta(sent, local, remote)
        assertEquals(local.categoryRules, merged.categoryRules)
        assertEquals(remote.skippedApps, merged.skippedApps)
    }

    @Test
    fun normalizationPreservesIntentionalWhitespaceAndEnforcesMiscellaneousFallback() {
        val raw = AppRulesEngine.RulesPayload(
            categories = listOf(
                AppRulesEngine.SyncedCategory(name = "Coding", priority = 400, color = "#1100FF"),
                AppRulesEngine.SyncedCategory(name = "Rust", parentName = "Coding", priority = 50),
                AppRulesEngine.SyncedCategory(name = "Orphan", parentName = "Missing", priority = 10)
            ),
            categoryRules = listOf(
                AppRulesEngine.SyncedCategoryRule(categoryName = "Coding", regex = " - PDF"),
                AppRulesEngine.SyncedCategoryRule(categoryName = "Rust", parentName = "Coding", regex = "cargo"),
                AppRulesEngine.SyncedCategoryRule(categoryName = "Coding", regex = "   ")
            ),
            appGroups = listOf(
                AppRulesEngine.SyncedAppGroup(name = "YouTube", regex = "(?i)youtube")
            ),
            skippedApps = listOf("^Search$", "^Search$", "  ")
        )

        val normalized = AppRulesEngine.normalize(raw)
        assertTrue(normalized.categories.any { it.name == "Miscellaneous" && it.parentName == null && it.priority == 0 })
        assertFalse(normalized.categories.any { it.name == "Orphan" })
        assertTrue(normalized.categoryRules.any { it.categoryName == "Coding" && it.regex == " - PDF" })
        assertTrue(normalized.categoryRules.any { it.categoryName == "Miscellaneous" && it.regex == ".*" })
        assertFalse(normalized.categoryRules.any { it.regex.trim().isEmpty() })
        assertEquals(listOf("^Search$"), normalized.skippedApps)
    }

    @Test
    fun resolveCategoryMatchesDesktopSubcategoryPrecedence() {
        val categories = listOf(
            AppRulesEngine.SyncedCategory(name = "Social", priority = 700),
            AppRulesEngine.SyncedCategory(name = "Coding", priority = 400),
            AppRulesEngine.SyncedCategory(name = "Rust", parentName = "Coding", priority = 9000),
            AppRulesEngine.SyncedCategory(name = "Python", parentName = "Coding", priority = 100)
        )
        val rules = listOf(
            AppRulesEngine.SyncedCategoryRule(categoryName = "Coding", regex = "Editor"),
            AppRulesEngine.SyncedCategoryRule(categoryName = "Rust", parentName = "Coding", regex = "Editor.*rs"),
            AppRulesEngine.SyncedCategoryRule(categoryName = "Python", parentName = "Coding", regex = "Editor.*"),
            AppRulesEngine.SyncedCategoryRule(categoryName = "Social", regex = "Discord")
        )

        // Subcategory claims its parent's title without outranking top-level Social.
        assertEquals("Coding", AppRulesEngine.resolveCategory("Editor main.rs", categories, rules))
        assertEquals("Social", AppRulesEngine.resolveCategory("Discord Editor main.rs", categories, rules))
        assertEquals("Miscellaneous", AppRulesEngine.resolveCategory("Unmatched App", categories, rules))
    }

    @Test
    fun resolveAppGroupPrefersMostSpecificMatch() {
        val groups = listOf(
            AppRulesEngine.SyncedAppGroup(name = "YouTube", regex = "(?i)youtube"),
            AppRulesEngine.SyncedAppGroup(name = "YouTube Music", regex = "(?i)youtube music")
        )
        assertEquals("YouTube Music", AppRulesEngine.resolveAppGroup("Track - YouTube Music - Vivaldi", groups))
        assertEquals("YouTube", AppRulesEngine.resolveAppGroup("Video - YouTube", groups))
        assertEquals("Cursor", AppRulesEngine.resolveAppGroup("Cursor", groups))
    }

    @Test
    fun skippedMatchingAndRustHexRegexesWork() {
        assertTrue(AppRulesEngine.matchesSkipped("^Search$", "com.google.search", "Search"))
        assertFalse(AppRulesEngine.matchesSkipped("^$", "com.whatsapp", "WhatsApp"))
        assertTrue(AppRulesEngine.matchesSkipped("^$", "", ""))

        val compiled = AppRulesEngine.compileRegex("""(?i)^For Honor(?:\x{00AE})?$""")
        assertNotNull(compiled)
        assertTrue(compiled!!.containsMatchIn("For Honor®"))
        assertTrue(compiled.containsMatchIn("For Honor"))
    }

    @Test
    fun detectsAndroidDefaultSeedSafely() {
        val defaultPayload = AppRulesEngine.RulesPayload(
            categories = listOf(
                AppRulesEngine.SyncedCategory(name = "Miscellaneous", priority = 0),
                AppRulesEngine.SyncedCategory(name = "Social", priority = 10)
            ),
            categoryRules = listOf(
                AppRulesEngine.SyncedCategoryRule(categoryName = "Miscellaneous", regex = ".*"),
                AppRulesEngine.SyncedCategoryRule(categoryName = "Social", regex = ".*tiktok.*")
            )
        )
        assertTrue(AppRulesEngine.isAndroidDefaultSeed(defaultPayload))

        val customized = defaultPayload.copy(skippedApps = listOf("^Search$"))
        assertFalse(AppRulesEngine.isAndroidDefaultSeed(customized))

        val customCat = defaultPayload.copy(
            categories = defaultPayload.categories + AppRulesEngine.SyncedCategory(name = "Work", priority = 200)
        )
        assertFalse(AppRulesEngine.isAndroidDefaultSeed(customCat))
    }
}
