package ca.sekhrit.timetracker

import android.content.Context

class CategoryManager(context: Context) {
    private val dbHelper = DatabaseHelper(context)

    fun resolveCategory(packageName: String, appLabel: String?): String {
        val cats = dbHelper.getCategories()
        val topById = cats.filter { it.parentId == null }.associateBy { it.id }
        val metaById = cats.associate { cat ->
            cat.id to (cat.name to cat.parentId?.let { topById[it]?.name })
        }
        val syncedCats = cats.mapNotNull { cat ->
            val parentName = cat.parentId?.let { topById[it]?.name }
            if (cat.parentId != null && parentName == null) return@mapNotNull null
            AppRulesEngine.SyncedCategory(
                name = cat.name,
                parentName = parentName,
                color = cat.color,
                priority = cat.priority,
                regexEnabled = cat.regexEnabled,
                isVisible = cat.isVisible,
                inStats = cat.inStats
            )
        }
        val syncedRules = dbHelper.getCategoryRegexes().mapNotNull { rule ->
            val (name, parentName) = metaById[rule.categoryId] ?: return@mapNotNull null
            AppRulesEngine.SyncedCategoryRule(
                categoryName = name,
                parentName = parentName,
                regex = rule.pattern
            )
        }
        val candidates = buildList {
            appLabel?.takeIf { it.isNotBlank() }?.let(::add)
            if (packageName.isNotBlank() && packageName != appLabel) add(packageName)
            if (isEmpty()) add("")
        }
        return AppRulesEngine.resolveCategory(candidates, syncedCats, syncedRules)
    }
}
