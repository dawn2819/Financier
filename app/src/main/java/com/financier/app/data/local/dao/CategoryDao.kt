package com.financier.app.data.local.dao

import androidx.lifecycle.LiveData
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.financier.app.data.local.entity.CategoryEntity

@Dao
interface CategoryDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCategory(category: CategoryEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCategoriesIgnore(categories: List<CategoryEntity>)

    @Update
    suspend fun updateCategory(category: CategoryEntity)

    @Query("SELECT * FROM categories WHERE user_id = :userId ORDER BY type ASC, is_archived ASC, sort_order ASC, id ASC")
    fun getCategoriesForUser(userId: Long): LiveData<List<CategoryEntity>>

    @Query("SELECT * FROM categories WHERE user_id = :userId ORDER BY type ASC, is_archived ASC, sort_order ASC, id ASC")
    suspend fun getCategoriesForUserSync(userId: Long): List<CategoryEntity>

    @Query("SELECT * FROM categories WHERE user_id = :userId AND type = :type AND is_archived = 0 ORDER BY sort_order ASC, id ASC")
    suspend fun getActiveCategoriesByTypeSync(userId: Long, type: String): List<CategoryEntity>

    @Query("SELECT * FROM categories WHERE user_id = :userId AND type = :type ORDER BY is_archived ASC, sort_order ASC, id ASC")
    suspend fun getAllCategoriesByTypeSync(userId: Long, type: String): List<CategoryEntity>

    @Query("SELECT * FROM categories WHERE id = :categoryId AND user_id = :userId LIMIT 1")
    suspend fun getCategoryByIdForUser(categoryId: Long, userId: Long): CategoryEntity?

    @Query("SELECT * FROM categories WHERE user_id = :userId AND LOWER(type) = LOWER(:type) AND LOWER(code) = LOWER(:code) LIMIT 1")
    suspend fun getCategoryByCodeForUser(userId: Long, type: String, code: String): CategoryEntity?

    @Query("SELECT COUNT(*) FROM transactions WHERE user_id = :userId AND (category_id = :categoryId OR (category_id IS NULL AND LOWER(type) = LOWER(:type) AND LOWER(category) = LOWER(:code)))")
    suspend fun countTransactionsUsingCategory(userId: Long, categoryId: Long, type: String, code: String): Int

    @Query("SELECT COUNT(*) FROM budgets WHERE user_id = :userId AND (category_id = :categoryId OR (category_id IS NULL AND LOWER(category) = LOWER(:code)))")
    suspend fun countBudgetsUsingCategory(userId: Long, categoryId: Long, code: String): Int

    @Query("DELETE FROM categories WHERE id = :categoryId AND user_id = :userId")
    suspend fun deleteCategoryByIdForUser(categoryId: Long, userId: Long): Int
}
