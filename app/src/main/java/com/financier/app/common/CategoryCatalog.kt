package com.financier.app.common

import android.content.ContentValues
import android.content.Context
import androidx.annotation.DrawableRes
import androidx.sqlite.db.SupportSQLiteDatabase
import com.financier.app.R
import com.financier.app.data.local.dao.CategoryDao
import com.financier.app.data.local.entity.CategoryEntity
import java.text.Normalizer
import java.util.Locale

/**
 * Dynamic per-profile category registry, icon/color catalog, and fallback display resolution.
 * Replaces static hardcoded XML category arrays while preserving legacy codes across migrations.
 */
object CategoryCatalog {

    data class BuiltInSpec(
        val code: String,
        val type: String,
        val defaultNameVi: String,
        val defaultNameEn: String,
        val nameRes: Int,
        val iconKey: String,
        val colorHex: String,
        val sortOrder: Int,
        val archivedByDefault: Boolean = false
    )

    data class CategoryAppearance(
        @DrawableRes val iconRes: Int,
        val displayName: String,
        val colorHex: String,
        val isArchived: Boolean = false
    )

    data class IconChoice(
        val key: String,
        @DrawableRes val drawableRes: Int
    )

    val ICON_CHOICES: List<IconChoice> = listOf(
        IconChoice("food", R.drawable.ic_cat_food),
        IconChoice("transport", R.drawable.ic_cat_transport),
        IconChoice("shopping", R.drawable.ic_cat_shopping),
        IconChoice("health", R.drawable.ic_cat_health),
        IconChoice("entertainment", R.drawable.ic_cat_entertainment),
        IconChoice("housing", R.drawable.ic_cat_housing),
        IconChoice("education", R.drawable.ic_cat_education),
        IconChoice("gym", R.drawable.ic_cat_gym),
        IconChoice("bills", R.drawable.ic_cat_bills),
        IconChoice("travel", R.drawable.ic_cat_travel),
        IconChoice("pets", R.drawable.ic_cat_pets),
        IconChoice("income", R.drawable.ic_cat_income),
        IconChoice("others", R.drawable.ic_cat_others)
    )

    val COLOR_CHOICES: List<String> = listOf(
        "#E9789A", "#659CEB", "#E7A14B", "#E66D78",
        "#9B78D4", "#A97965", "#42AEB8", "#CF5D98",
        "#DA7759", "#4E9EC9", "#77A95A", "#188B76",
        "#788397", "#7046D2"
    )

    val BUILTIN_SPECS: List<BuiltInSpec> = listOf(
        // Expense defaults
        BuiltInSpec("food", "EXPENSE", "Ăn uống", "Food & Dining", R.string.cat_food, "food", "#E9789A", 1),
        BuiltInSpec("transport", "EXPENSE", "Di chuyển", "Transport", R.string.cat_transport, "transport", "#659CEB", 2),
        BuiltInSpec("shopping", "EXPENSE", "Mua sắm", "Shopping", R.string.cat_shopping, "shopping", "#E7A14B", 3),
        BuiltInSpec("health", "EXPENSE", "Sức khỏe", "Health", R.string.cat_health, "health", "#E66D78", 4),
        BuiltInSpec("entertainment", "EXPENSE", "Giải trí", "Entertainment", R.string.cat_entertainment, "entertainment", "#9B78D4", 5),
        BuiltInSpec("housing", "EXPENSE", "Nhà ở", "Housing", R.string.cat_housing, "housing", "#A97965", 6),
        BuiltInSpec("education", "EXPENSE", "Giáo dục", "Education", R.string.cat_education, "education", "#42AEB8", 7),
        BuiltInSpec("gym", "EXPENSE", "Thể thao", "Gym & Sports", R.string.cat_gym, "gym", "#CF5D98", 8),
        BuiltInSpec("bills", "EXPENSE", "Hóa đơn", "Bills & Utilities", R.string.cat_bills, "bills", "#DA7759", 9),
        BuiltInSpec("travel", "EXPENSE", "Du lịch", "Travel", R.string.cat_travel, "travel", "#4E9EC9", 10),
        BuiltInSpec("pets", "EXPENSE", "Thú cưng", "Pets", R.string.cat_pets, "pets", "#77A95A", 11),
        BuiltInSpec("transfer", "EXPENSE", "Chuyển khoản", "Transfer", R.string.cat_transfer, "bills", "#7046D2", 12),
        BuiltInSpec("others", "EXPENSE", "Khác", "Others", R.string.cat_others, "others", "#788397", 13),

        // Income defaults
        BuiltInSpec("salary", "INCOME", "Lương", "Salary", R.string.cat_salary, "income", "#188B76", 1),
        BuiltInSpec("freelance", "INCOME", "Làm thêm", "Freelance", R.string.cat_freelance, "income", "#42AEB8", 2),
        BuiltInSpec("investment", "INCOME", "Đầu tư", "Investment", R.string.cat_investment, "income", "#4E9EC9", 3),
        BuiltInSpec("gift", "INCOME", "Quà tặng", "Gift", R.string.cat_gift, "income", "#E9789A", 4),
        BuiltInSpec("transfer", "INCOME", "Nhận chuyển khoản", "Incoming Transfer", R.string.cat_transfer_in, "income", "#7046D2", 5),
        BuiltInSpec("income", "INCOME", "Thu nhập chung", "General Income", R.string.cat_general_income, "income", "#188B76", 6),
        BuiltInSpec("others", "INCOME", "Khác", "Others", R.string.cat_others, "others", "#788397", 7)
    )

    @DrawableRes
    fun iconResForKey(iconKey: String): Int {
        return ICON_CHOICES.firstOrNull { it.key.equals(iconKey, ignoreCase = true) }?.drawableRes
            ?: R.drawable.ic_cat_others
    }

    fun validColorOrDefault(colorHex: String?): String {
        val cleaned = colorHex?.trim().orEmpty()
        return if (cleaned.matches(Regex("^#[0-9A-Fa-f]{6}$"))) cleaned else "#788397"
    }

    fun defaultCategoryEntitiesForUser(userId: Long, context: Context? = null, createdAt: Long = System.currentTimeMillis()): List<CategoryEntity> {
        return BUILTIN_SPECS.map { spec ->
            val localizedName = context?.getString(spec.nameRes) ?: spec.defaultNameVi
            CategoryEntity(
                userId = userId,
                code = spec.code,
                name = localizedName,
                type = spec.type,
                iconKey = spec.iconKey,
                colorHex = spec.colorHex,
                isDefault = true,
                isArchived = spec.archivedByDefault,
                sortOrder = spec.sortOrder,
                createdAt = createdAt
            )
        }
    }

    suspend fun ensureDefaultsForUser(categoryDao: CategoryDao, userId: Long, context: Context? = null) {
        if (userId <= 0L) return
        val existing = categoryDao.getCategoriesForUserSync(userId)
        val existingKeys = existing.map { "${it.type.uppercase(Locale.US)}|${it.code.lowercase(Locale.US)}" }.toSet()
        val missing = defaultCategoryEntitiesForUser(userId, context)
            .filter { "${it.type.uppercase(Locale.US)}|${it.code.lowercase(Locale.US)}" !in existingKeys }
        if (missing.isNotEmpty()) {
            categoryDao.insertCategoriesIgnore(missing)
        }
    }

    fun seedDefaultsViaSql(db: SupportSQLiteDatabase, userId: Long, nowMs: Long = System.currentTimeMillis()) {
        for (spec in BUILTIN_SPECS) {
            val cv = ContentValues().apply {
                put("user_id", userId)
                put("code", spec.code)
                put("name", spec.defaultNameVi)
                put("type", spec.type)
                put("icon_key", spec.iconKey)
                put("color_hex", spec.colorHex)
                put("is_default", 1)
                put("is_archived", if (spec.archivedByDefault) 1 else 0)
                put("sort_order", spec.sortOrder)
                put("created_at", nowMs)
            }
            db.insert("categories", android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE, cv)
        }
    }

    fun slugFromName(rawName: String, suffix: String): String {
        val normalized = Normalizer.normalize(rawName.trim(), Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace("đ", "d")
            .replace("Đ", "d")
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(24)
        return if (normalized.isEmpty()) "custom_$suffix" else "custom_${normalized}_$suffix"
    }

    fun resolveAppearance(
        context: Context,
        categoryId: Long?,
        code: String,
        type: String? = null,
        categoriesById: Map<Long, CategoryEntity> = emptyMap(),
        categoriesByTypeAndCode: Map<String, CategoryEntity> = emptyMap()
    ): CategoryAppearance {
        val byId = categoryId?.let { categoriesById[it] }
        if (byId != null) {
            return CategoryAppearance(
                iconRes = iconResForKey(byId.iconKey),
                displayName = byId.name,
                colorHex = validColorOrDefault(byId.colorHex),
                isArchived = byId.isArchived
            )
        }
        val cleanCode = code.trim().lowercase(Locale.US)
        val normalizedType = type?.uppercase(Locale.US)
        val byKey = if (normalizedType != null) {
            categoriesByTypeAndCode["$normalizedType|$cleanCode"]
        } else {
            categoriesByTypeAndCode["EXPENSE|$cleanCode"] ?: categoriesByTypeAndCode["INCOME|$cleanCode"]
        }
        if (byKey != null) {
            return CategoryAppearance(
                iconRes = iconResForKey(byKey.iconKey),
                displayName = byKey.name,
                colorHex = validColorOrDefault(byKey.colorHex),
                isArchived = byKey.isArchived
            )
        }
        val builtIn = BUILTIN_SPECS.firstOrNull {
            it.code.equals(cleanCode, ignoreCase = true) &&
                (normalizedType == null || it.type.equals(normalizedType, ignoreCase = true))
        }
        if (builtIn != null) {
            return CategoryAppearance(
                iconRes = iconResForKey(builtIn.iconKey),
                displayName = context.getString(builtIn.nameRes),
                colorHex = builtIn.colorHex,
                isArchived = false
            )
        }
        val fallbackName = if (cleanCode.isBlank()) context.getString(R.string.cat_others) else cleanCode.replaceFirstChar { it.uppercase() }
        return CategoryAppearance(
            iconRes = R.drawable.ic_cat_others,
            displayName = fallbackName,
            colorHex = "#788397",
            isArchived = false
        )
    }

    fun indexByTypeAndCode(categories: List<CategoryEntity>): Map<String, CategoryEntity> {
        return categories.associateBy { "${it.type.uppercase(Locale.US)}|${it.code.lowercase(Locale.US)}" }
    }
}
