package com.financier.app

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Looper
import android.util.Base64
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.financier.app.common.AuthVault
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.LocaleHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.AppSettingsEntity
import com.financier.app.data.local.entity.BudgetEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.TransactionEntity
import com.financier.app.data.local.entity.UserEntity
import com.financier.app.data.repository.TransactionPeriod
import com.financier.app.ui.budget.BudgetFragment
import com.financier.app.ui.budget.BudgetViewModel
import com.financier.app.ui.dashboard.DashboardViewModel
import com.financier.app.ui.profile.ManageAccountsViewModel
import com.financier.app.ui.profile.ProfileFragment
import com.financier.app.ui.transactions.AddTransactionBottomSheet
import com.financier.app.ui.transactions.ManageCategoriesBottomSheet
import com.financier.app.ui.transactions.TransactionFiltersBottomSheet
import com.financier.app.ui.transactions.TransactionsFragment
import com.financier.app.ui.transactions.TransactionsViewModel
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UiFixesAndAccuracyTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private var previousDbInstance: Any? = null
    private var userId: Long = 0L
    private var vndAccId: Long = 0L
    private var usdAccId: Long = 0L
    private var foodCatId: Long = 0L
    private var salaryCatId: Long = 0L

    private val testPinProtector = object : AuthVault.PinEnvelopeProtector {
        override fun wrap(userId: Long, plainVerifier: String): String {
            val payload = Base64.encodeToString(plainVerifier.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            return "testv1:$userId:$payload"
        }

        override fun unwrap(userId: Long, wrapped: String): String? {
            val parts = wrapped.split(':')
            if (parts.size != 3 || parts[0] != "testv1" || parts[1].toLongOrNull() != userId) return null
            return String(Base64.decode(parts[2], Base64.NO_WRAP), Charsets.UTF_8)
        }
    }

    @Before
    fun setUp() {
        runBlocking {
        context = ApplicationProvider.getApplicationContext()
        AuthVault.setTestProviders(
            prefsProvider = { ctx, name -> ctx.getSharedPreferences("uifix_test_$name", Context.MODE_PRIVATE) },
            pinProtector = testPinProtector
        )
        SessionManager.resetForTest()
        context.getSharedPreferences("uifix_test_financier_session", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("uifix_test_financier_auth_vault", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("locale_pref", Context.MODE_PRIVATE).edit().clear().commit()

        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        previousDbInstance = swapAppDatabaseInstance(db)

        userId = db.userDao().insertUser(
            UserEntity(username = "ui_tester", displayName = "UI Tester", passwordHash = "h", role = "user")
        )
        vndAccId = db.financialAccountDao().insertAccount(
            FinancialAccountEntity(userId = userId, name = "Ví VND", accountType = "CASH", initialBalance = 2_000_000.0, currency = "VND")
        )
        usdAccId = db.financialAccountDao().insertAccount(
            FinancialAccountEntity(userId = userId, name = "USD Box", accountType = "BANK", initialBalance = 100.0, currency = "USD")
        )
        db.settingsDao().insertSettings(
            AppSettingsEntity(userId = userId, language = "en", currency = "VND", selectedAccountId = -1L)
        )
        CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), userId, context)
        foodCatId = db.categoryDao().getCategoryByCodeForUser(userId, "EXPENSE", "food")!!.id
        salaryCatId = db.categoryDao().getCategoryByCodeForUser(userId, "INCOME", "salary")!!.id

        SessionManager.saveSession(context, userId, "ui_tester", "UI Tester", "user", "#9A4771")
        }
    }

    @After
    fun tearDown() {
        swapAppDatabaseInstance(previousDbInstance)
        db.close()
        SessionManager.resetForTest()
        AuthVault.setTestProviders(null, null)
        context.getSharedPreferences("uifix_test_financier_session", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("uifix_test_financier_auth_vault", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("locale_pref", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun bug4_profileFragment_persistsLanguageBeforeRecreateAndSurvivesRecreation() {
        runBlocking {
        val prevLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val ctrl1 = Robolectric.buildActivity(TestFragmentHostActivity::class.java)
                .create().start().resume().visible()
            val act1 = ctrl1.get()
            val profileFrag = ProfileFragment()
            act1.supportFragmentManager.beginTransaction()
                .replace(TestFragmentHostActivity.CONTAINER_ID, profileFrag, "profile")
                .commitNow()

            waitUntilIdle {
                profileFrag.view?.findViewById<TextView>(R.id.tv_language)?.text?.isNotBlank() == true
            }

            // Open language dialog and pick Vietnamese (index 0)
            profileFrag.requireView().findViewById<View>(R.id.row_language).performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull("Language dialog must appear", dialog)
            Shadows.shadowOf(dialog).clickOnItem(0)

            // Wait until both DB setting and LocaleHelper commit AND recreate() is invoked
            waitUntilIdle {
                act1.recreateCount > 0 &&
                    runBlocking { db.settingsDao().getSettingsByUser(userId)?.language == "vi" }
            }
            assertEquals("vi", runBlocking { db.settingsDao().getSettingsByUser(userId)?.language })
            assertEquals("vi", LocaleHelper.getLanguage(context))
            assertTrue("Activity recreate() must fire only after DB commit", act1.recreateCount >= 1)

            // Simulate recreated host activity & confirm ProfileFragment renders persisted language
            val saved = Bundle()
            ctrl1.saveInstanceState(saved)
            ctrl1.pause().stop().destroy()

            val ctrl2 = Robolectric.buildActivity(TestFragmentHostActivity::class.java)
                .create(saved).start().resume().visible()
            val act2 = ctrl2.get()
            val restoredProfile = act2.supportFragmentManager.findFragmentByTag("profile") as ProfileFragment
            waitUntilIdle {
                restoredProfile.view?.findViewById<TextView>(R.id.tv_language)?.text?.toString() ==
                    act2.getString(R.string.lang_vietnamese)
            }
            assertEquals(
                act2.getString(R.string.lang_vietnamese),
                restoredProfile.requireView().findViewById<TextView>(R.id.tv_language).text.toString()
            )
            ctrl2.pause().stop().destroy()
        } finally {
            Locale.setDefault(prevLocale)
        }
        }
    }

    @Test
    fun bug9_transactionsFragment_preservesFilterPillsAndBadgeAcrossRotation() {
        val ctrl1 = Robolectric.buildActivity(TestFragmentHostActivity::class.java)
            .create().start().resume().visible()
        val act1 = ctrl1.get()
        val txFrag = TransactionsFragment()
        act1.supportFragmentManager.beginTransaction()
            .replace(TestFragmentHostActivity.CONTAINER_ID, txFrag, "tx_tab")
            .commitNow()

        waitUntilIdle {
            txFrag.view?.findViewById<View>(R.id.btn_type_expense) != null
        }

        // Select EXPENSE pill and apply account + category + month filter via FragmentResult
        txFrag.requireView().findViewById<View>(R.id.btn_type_expense).performClick()
        act1.supportFragmentManager.setFragmentResult(
            TransactionFiltersBottomSheet.REQUEST_KEY,
            Bundle().apply {
                putString(TransactionFiltersBottomSheet.EXTRA_ACTION, TransactionFiltersBottomSheet.ACTION_APPLY)
                putString(TransactionFiltersBottomSheet.EXTRA_PERIOD, TransactionPeriod.MONTH.name)
                putBoolean(TransactionFiltersBottomSheet.EXTRA_HAS_DAY, false)
                putLong(TransactionFiltersBottomSheet.EXTRA_ACCOUNT_ID, vndAccId)
                putLong(TransactionFiltersBottomSheet.EXTRA_CATEGORY_ID, foodCatId)
            }
        )

        waitUntilIdle {
            val badge = txFrag.view?.findViewById<TextView>(R.id.tv_active_filter_badge)
            badge?.visibility == View.VISIBLE && badge.text.toString().contains("Ví VND")
        }

        // Rotate / recreate host activity
        val saved = Bundle()
        ctrl1.saveInstanceState(saved)
        ctrl1.pause().stop().destroy()

        val ctrl2 = Robolectric.buildActivity(TestFragmentHostActivity::class.java)
            .create(saved).start().resume().visible()
        val act2 = ctrl2.get()
        val restoredFrag = act2.supportFragmentManager.findFragmentByTag("tx_tab") as TransactionsFragment

        waitUntilIdle {
            val badge = restoredFrag.view?.findViewById<TextView>(R.id.tv_active_filter_badge)
            badge?.visibility == View.VISIBLE && badge.text.toString().contains("Ví VND")
        }

        val expensePill = restoredFrag.requireView().findViewById<TextView>(R.id.btn_type_expense)
        val allPill = restoredFrag.requireView().findViewById<TextView>(R.id.btn_type_all)
        val activeColor = ContextCompat.getColor(act2, R.color.on_primary)
        val inactiveColor = ContextCompat.getColor(act2, R.color.on_surface)
        assertEquals("EXPENSE pill must stay active after rotation", activeColor, expensePill.currentTextColor)
        assertEquals("ALL pill must stay inactive after rotation", inactiveColor, allPill.currentTextColor)

        val badge = restoredFrag.requireView().findViewById<TextView>(R.id.tv_active_filter_badge)
        assertEquals(View.VISIBLE, badge.visibility)
        assertTrue(badge.text.toString().contains("Ví VND"))
        ctrl2.pause().stop().destroy()
    }

    @Test
    fun budgetFragment_computesDaysLeftForViewedMonth() {
        // 1. Direct unit checks for past, current, and future months (including Feb leap/non-leap)
        val today = Calendar.getInstance().apply {
            clear()
            set(2026, Calendar.DECEMBER, 20)
        }
        assertEquals(0, BudgetFragment.computeDaysLeftInMonth(11, 2026, today))
        assertEquals(11, BudgetFragment.computeDaysLeftInMonth(12, 2026, today))
        assertEquals(31, BudgetFragment.computeDaysLeftInMonth(1, 2027, today))
        assertEquals(28, BudgetFragment.computeDaysLeftInMonth(2, 2027, today))
        assertEquals(29, BudgetFragment.computeDaysLeftInMonth(2, 2024, Calendar.getInstance().apply {
            clear()
            set(2024, Calendar.JANUARY, 15)
        }))

        // 2. Fragment UI check: stepping to previous and future months updates tv_projected_spend
        val prevLocale = Locale.getDefault()
        LocaleHelper.setLocale(context, "en")
        Locale.setDefault(Locale.US)
        try {
            val ctrl = Robolectric.buildActivity(TestFragmentHostActivity::class.java)
                .create().start().resume().visible()
            val act = ctrl.get()
            val budgetFrag = BudgetFragment()
            act.supportFragmentManager.beginTransaction()
                .replace(TestFragmentHostActivity.CONTAINER_ID, budgetFrag, "budget")
                .commitNow()

            waitUntilIdle {
                budgetFrag.view?.findViewById<TextView>(R.id.tv_projected_spend)?.text?.isNotBlank() == true
            }

            // Step to previous month -> shows month-ended text (0 days left)
            budgetFrag.requireView().findViewById<View>(R.id.btn_prev_month).performClick()
            waitUntilIdle {
                val txt = budgetFrag.view?.findViewById<TextView>(R.id.tv_projected_spend)?.text?.toString().orEmpty()
                txt == act.getString(R.string.budget_used_month_ended, 0)
            }
            assertEquals(
                act.getString(R.string.budget_used_month_ended, 0),
                budgetFrag.requireView().findViewById<TextView>(R.id.tv_projected_spend).text.toString()
            )

            // Step forward twice -> future month shows full day count in that month
            val nextCal = Calendar.getInstance().apply { add(Calendar.MONTH, 1) }
            val nextMonthDays = nextCal.getActualMaximum(Calendar.DAY_OF_MONTH)
            val activeLocale = Locale.getDefault()
            val nextMonthName = SimpleDateFormat("LLLL", activeLocale).format(nextCal.time)
                .replaceFirstChar { if (it.isLowerCase()) it.titlecase(activeLocale) else it.toString() }
            val expectedFutureText = act.getString(R.string.budget_used_days_in_month, 0, nextMonthDays, nextMonthName)

            budgetFrag.requireView().findViewById<View>(R.id.btn_next_month).performClick()
            budgetFrag.requireView().findViewById<View>(R.id.btn_next_month).performClick()
            waitUntilIdle {
                budgetFrag.view?.findViewById<TextView>(R.id.tv_projected_spend)?.text?.toString() == expectedFutureText
            }
            assertEquals(
                expectedFutureText,
                budgetFrag.requireView().findViewById<TextView>(R.id.tv_projected_spend).text.toString()
            )
            ctrl.pause().stop().destroy()
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun bug1_filtersAndManageCategoriesSheets_zeroArgInstantiationAndStateRestoration() {
        // Zero-arg constructors required by FragmentManager on rotation/process death
        val zeroArgFilters = TransactionFiltersBottomSheet::class.java.getDeclaredConstructor().newInstance()
        val zeroArgCats = ManageCategoriesBottomSheet::class.java.getDeclaredConstructor().newInstance()
        assertNotNull(zeroArgFilters)
        assertNotNull(zeroArgCats)

        // 1. TransactionFiltersBottomSheet preserves period/day/account/category across recreation
        val controller1 = Robolectric.buildActivity(AppCompatActivity::class.java)
            .create().start().resume().visible()
        val activity1 = controller1.get()
        activity1.setTheme(R.style.Theme_Financier)

        val filterSheet = TransactionFiltersBottomSheet.newInstance(
            period = TransactionPeriod.MONTH,
            day = Triple(2026, 11, 15),
            accountId = vndAccId,
            categoryId = foodCatId
        )
        filterSheet.show(activity1.supportFragmentManager, "tx_filters")
        waitUntilIdle { filterSheet.view != null }

        val savedFiltersBundle = Bundle()
        controller1.saveInstanceState(savedFiltersBundle)
        controller1.pause().stop().destroy()

        val controller2 = Robolectric.buildActivity(AppCompatActivity::class.java)
            .create(savedFiltersBundle).start().resume().visible()
        val activity2 = controller2.get()
        val restoredFilters = activity2.supportFragmentManager.findFragmentByTag("tx_filters") as TransactionFiltersBottomSheet
        waitUntilIdle { restoredFilters.view != null }

        var capturedResult: Bundle? = null
        activity2.supportFragmentManager.setFragmentResultListener(
            TransactionFiltersBottomSheet.REQUEST_KEY,
            activity2
        ) { _, result ->
            capturedResult = result
        }

        restoredFilters.requireView().findViewById<View>(R.id.btn_apply_filters).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertNotNull("FragmentResult must fire after rotation", capturedResult)
        assertEquals(
            TransactionFiltersBottomSheet.ACTION_APPLY,
            capturedResult!!.getString(TransactionFiltersBottomSheet.EXTRA_ACTION)
        )
        assertEquals(
            TransactionPeriod.SELECTED_DAY.name,
            capturedResult!!.getString(TransactionFiltersBottomSheet.EXTRA_PERIOD)
        )
        assertTrue(capturedResult!!.getBoolean(TransactionFiltersBottomSheet.EXTRA_HAS_DAY))
        assertEquals(2026, capturedResult!!.getInt(TransactionFiltersBottomSheet.EXTRA_DAY_YEAR))
        assertEquals(11, capturedResult!!.getInt(TransactionFiltersBottomSheet.EXTRA_DAY_MONTH))
        assertEquals(15, capturedResult!!.getInt(TransactionFiltersBottomSheet.EXTRA_DAY_OF_MONTH))
        assertEquals(vndAccId, capturedResult!!.getLong(TransactionFiltersBottomSheet.EXTRA_ACCOUNT_ID))
        assertEquals(foodCatId, capturedResult!!.getLong(TransactionFiltersBottomSheet.EXTRA_CATEGORY_ID))
        controller2.pause().stop().destroy()

        // 2. ManageCategoriesBottomSheet preserves selected tab across recreation & delivers FragmentResult
        val catCtrl1 = Robolectric.buildActivity(AppCompatActivity::class.java)
            .create().start().resume().visible()
        val catAct1 = catCtrl1.get()
        catAct1.setTheme(R.style.Theme_Financier)

        val manageSheet = ManageCategoriesBottomSheet.newInstance(initialType = "INCOME")
        manageSheet.show(catAct1.supportFragmentManager, "manage_cats")
        waitUntilIdle {
            val rv = manageSheet.view?.findViewById<RecyclerView>(R.id.rv_manage_categories)
            (rv?.adapter?.itemCount ?: 0) > 0
        }

        val savedCatBundle = Bundle()
        catCtrl1.saveInstanceState(savedCatBundle)
        catCtrl1.pause().stop().destroy()

        val catCtrl2 = Robolectric.buildActivity(AppCompatActivity::class.java)
            .create(savedCatBundle).start().resume().visible()
        val catAct2 = catCtrl2.get()
        val restoredManage = catAct2.supportFragmentManager.findFragmentByTag("manage_cats") as ManageCategoriesBottomSheet
        waitUntilIdle {
            val rv = restoredManage.view?.findViewById<RecyclerView>(R.id.rv_manage_categories)
            (rv?.adapter?.itemCount ?: 0) > 0
        }

        val btnTabIncome = restoredManage.requireView().findViewById<MaterialButton>(R.id.btn_tab_income)
        val primaryColor = ContextCompat.getColor(catAct2, R.color.primary)
        assertEquals(
            ColorStateList.valueOf(primaryColor),
            btnTabIncome.backgroundTintList
        )

        var categoriesChangedFired = false
        catAct2.supportFragmentManager.setFragmentResultListener(
            ManageCategoriesBottomSheet.REQUEST_CATEGORIES_CHANGED,
            catAct2
        ) { _, _ ->
            categoriesChangedFired = true
        }

        val rv = restoredManage.requireView().findViewById<RecyclerView>(R.id.rv_manage_categories)
        rv.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST)
        )
        rv.layout(0, 0, 1080, 1000)
        val firstRow = rv.findViewHolderForAdapterPosition(0)?.itemView
        assertNotNull(firstRow)
        firstRow!!.findViewById<View>(R.id.btn_archive_toggle).performClick()

        waitUntilIdle { categoriesChangedFired }
        assertTrue(categoriesChangedFired)
        catCtrl2.pause().stop().destroy()
    }

    @Test
    fun bug2_addTransactionEdit_preservesEditArgsAcrossRotationAndGuardsVndDecimal() {
        runBlocking {
        val txId = db.transactionDao().insertTransaction(
            TransactionEntity(
                userId = userId,
                accountId = vndAccId,
                amount = 75_000.0,
                type = "EXPENSE",
                category = "food",
                categoryId = foodCatId,
                note = "Old lunch",
                dateMs = 1_764_000_000_000L,
                version = 1
            )
        )
        val existingTx = db.transactionDao().getTransactionByIdForUser(txId, userId)!!

        val controller1 = Robolectric.buildActivity(AppCompatActivity::class.java)
            .create().start().resume().visible()
        val activity1 = controller1.get()
        activity1.setTheme(R.style.Theme_Financier)

        val addSheet = AddTransactionBottomSheet.newInstance(existingTx)
        addSheet.show(activity1.supportFragmentManager, "edit_tx")
        waitUntilIdle {
            val tvSource = addSheet.view?.findViewById<TextView>(R.id.tv_source_account)?.text?.toString().orEmpty()
            tvSource.contains("Ví VND")
        }

        // VND decimal guard disables btnDot
        val btnDot = addSheet.requireView().findViewById<View>(R.id.btn_dot)
        assertFalse("Decimal dot must be disabled for 0-decimal VND", btnDot.isEnabled)

        addSheet.requireView().findViewById<EditText>(R.id.et_note).setText("Edited lunch after rotate")

        val savedBundle = Bundle()
        controller1.saveInstanceState(savedBundle)
        controller1.pause().stop().destroy()

        val controller2 = Robolectric.buildActivity(AppCompatActivity::class.java)
            .create(savedBundle).start().resume().visible()
        val activity2 = controller2.get()
        val restoredSheet = activity2.supportFragmentManager.findFragmentByTag("edit_tx") as AddTransactionBottomSheet
        waitUntilIdle {
            val tvSource = restoredSheet.view?.findViewById<TextView>(R.id.tv_source_account)?.text?.toString().orEmpty()
            tvSource.contains("Ví VND")
        }

        assertEquals(
            activity2.getString(R.string.edit_transaction),
            restoredSheet.requireView().findViewById<TextView>(R.id.tv_sheet_title).text.toString()
        )
        assertEquals(
            "Edited lunch after rotate",
            restoredSheet.requireView().findViewById<EditText>(R.id.et_note).text.toString()
        )

        var ledgerChanged = false
        activity2.supportFragmentManager.setFragmentResultListener("financier_ledger_changed", activity2) { _, _ ->
            ledgerChanged = true
        }

        restoredSheet.requireView().findViewById<View>(R.id.btn_save).performClick()
        waitUntilIdle { ledgerChanged }

        val allTxs = db.transactionDao().getAllTransactionsSync(userId)
        assertEquals("Saving edited transaction after rotation must not create duplicate", 1, allTxs.size)
        assertEquals(txId, allTxs.single().id)
        assertEquals("Edited lunch after rotate", allTxs.single().note)
        assertEquals(2, allTxs.single().version)
        controller2.pause().stop().destroy()

        // Also verify decimal dot is enabled when only USD account exists
        val usdOnlyUser = db.userDao().insertUser(
            UserEntity(username = "usd_user", displayName = "USD", passwordHash = "h")
        )
        db.financialAccountDao().insertAccount(
            FinancialAccountEntity(userId = usdOnlyUser, name = "USD Cash", accountType = "CASH", initialBalance = 50.0, currency = "USD")
        )
        SessionManager.saveSession(context, usdOnlyUser, "usd_user", "USD", "user", "#9A4771")
        val ctrlUsd = Robolectric.buildActivity(AppCompatActivity::class.java)
            .create().start().resume().visible()
        val actUsd = ctrlUsd.get()
        actUsd.setTheme(R.style.Theme_Financier)
        val usdSheet = AddTransactionBottomSheet.newInstance()
        usdSheet.show(actUsd.supportFragmentManager, "add_usd")
        waitUntilIdle {
            val tvSource = usdSheet.view?.findViewById<TextView>(R.id.tv_source_account)?.text?.toString().orEmpty()
            tvSource.contains("USD Cash")
        }
        assertTrue("Decimal dot must be enabled for USD", usdSheet.requireView().findViewById<View>(R.id.btn_dot).isEnabled)
        ctrlUsd.pause().stop().destroy()
        }
    }

    @Test
    fun bug5_dashboardViewModel_scopesBudgetToSelectedAccountAndDeduplicatesOverlappingBudgets() {
        runBlocking {
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val month = cal.get(Calendar.MONTH) + 1
        val year = cal.get(Calendar.YEAR)

        // Two overlapping budgets matching the same "food" category for current month
        db.budgetDao().insertBudget(
            BudgetEntity(userId = userId, category = "food", categoryId = foodCatId, limitAmount = 1_000_000.0, currency = "VND", month = month, year = year)
        )
        db.budgetDao().insertBudget(
            BudgetEntity(userId = userId, category = "food", categoryId = null, limitAmount = 500_000.0, currency = "VND", month = month, year = year)
        )

        // Spend 300k in VND cash account and 20 USD (= 500k VND) in USD account
        db.transactionDao().insertTransaction(
            TransactionEntity(userId = userId, accountId = vndAccId, amount = 300_000.0, type = "EXPENSE", category = "food", categoryId = foodCatId, note = "Lunch VND", dateMs = now)
        )
        db.transactionDao().insertTransaction(
            TransactionEntity(userId = userId, accountId = usdAccId, amount = 20.0, type = "EXPENSE", category = "food", categoryId = foodCatId, note = "Dinner USD", dateMs = now)
        )

        // 1. All accounts: total spent = 800,000 VND (counted once, never 1,600,000!)
        val store = ViewModelStore()
        val vm = ViewModelProvider(store, DashboardViewModel.Factory(context, userId))[DashboardViewModel::class.java]
        try {
            waitUntilIdle { vm.budget.value != null && vm.selectedAccountId.value == -1L }
            assertEquals(800_000.0 to 1_500_000.0, vm.budget.value)

            // 2. Scoped to vndAccId -> budget spent must reflect ONLY vndAccId (300,000 VND)
            vm.selectAccount(vndAccId)
            waitUntilIdle { vm.selectedAccountId.value == vndAccId }
            assertEquals(300_000.0 to 1_500_000.0, vm.budget.value)
            assertEquals(300_000.0, vm.monthlyExpense.value ?: 0.0, 0.01)

            // 3. Scoped to usdAccId -> budget spent reflects ONLY usdAccId (20 USD = 500,000 VND)
            vm.selectAccount(usdAccId)
            waitUntilIdle { vm.selectedAccountId.value == usdAccId }
            assertEquals(500_000.0 to 1_500_000.0, vm.budget.value)
            assertEquals(500_000.0, vm.monthlyExpense.value ?: 0.0, 0.01)
        } finally {
            store.clear()
        }
        }
    }

    @Test
    fun bug6_manageAccountsViewModel_convertsExactBigDecimalWithoutPreRoundingOrNPlusOne() {
        runBlocking {
        val executedQueries = CopyOnWriteArrayList<String>()
        val queryExecutor = Executors.newSingleThreadExecutor()
        val trackedDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback(
                object : RoomDatabase.QueryCallback {
                    override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
                        executedQueries.add(sqlQuery)
                    }
                },
                queryExecutor
            )
            .build()

        val prev = swapAppDatabaseInstance(trackedDb)
        try {
            val uid = trackedDb.userDao().insertUser(
                UserEntity(username = "acc_exact", displayName = "Exact", passwordHash = "h")
            )
            trackedDb.settingsDao().insertSettings(
                AppSettingsEntity(userId = uid, currency = "USD")
            )
            // 10 VND accounts each with 124.9 VND:
            // Pre-rounding to VND scale (0) would turn 124.9 -> 125.0 -> 125/25000 = 0.005 -> 0.01 USD * 10 = 0.10 USD.
            // Exact BigDecimal conversion converts 124.9 / 25000 = 0.004996 -> 0.00 USD * 10 = 0.00 USD.
            val accounts = mutableListOf<FinancialAccountEntity>()
            for (i in 1..10) {
                val id = trackedDb.financialAccountDao().insertAccount(
                    FinancialAccountEntity(userId = uid, name = "VND-$i", accountType = "CASH", initialBalance = 124.9, currency = "VND")
                )
                accounts.add(trackedDb.financialAccountDao().getAccountByIdForUser(id, uid)!!)
            }
            val usdId = trackedDb.financialAccountDao().insertAccount(
                FinancialAccountEntity(userId = uid, name = "USD Main", accountType = "BANK", initialBalance = 10.0, currency = "USD")
            )
            trackedDb.transactionDao().insertTransaction(
                TransactionEntity(userId = uid, accountId = usdId, amount = 5.25, type = "INCOME", category = "salary", note = "Pay", dateMs = 1_764_000_000_000L)
            )
            accounts.add(trackedDb.financialAccountDao().getAccountByIdForUser(usdId, uid)!!)

            val store = ViewModelStore()
            val vm = ViewModelProvider(store, ManageAccountsViewModel.Factory(context, uid))[ManageAccountsViewModel::class.java]
            try {
                executedQueries.clear()
                vm.refreshSummary(accounts)
                waitUntilIdle { vm.summaryState.value != null }

                val state = vm.summaryState.value!!
                assertEquals("USD", state.displayCurrency)
                assertEquals(15.25, state.totalConverted, 0.0001)

                val perAccountTxQueries = executedQueries.count {
                    it.contains("FROM transactions", ignoreCase = true) && it.contains("account_id =", ignoreCase = true)
                }
                val aggregateSumQueries = executedQueries.count {
                    it.contains("FROM transactions", ignoreCase = true) && it.contains("GROUP BY account_id, type", ignoreCase = true)
                }
                assertEquals("Must not issue N+1 per-account transaction queries", 0, perAccountTxQueries)
                assertEquals("Must issue exactly 1 aggregate balance sum query", 1, aggregateSumQueries)
            } finally {
                store.clear()
            }
        } finally {
            swapAppDatabaseInstance(prev)
            trackedDb.close()
            queryExecutor.shutdownNow()
        }
        }
    }

    @Test
    fun bug9_transactionsViewModel_savedStateHandlePreservesFilters() {
        val handle = SavedStateHandle()
        val store1 = ViewModelStore()
        val vm1 = TransactionsViewModel(context, userId, handle)
        vm1.setFilterType("EXPENSE")
        vm1.applyFilters(
            period = TransactionPeriod.SELECTED_DAY,
            selectedDay = Triple(2026, 11, 20),
            accountId = vndAccId,
            categoryId = foodCatId
        )
        vm1.search("phở")
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        waitUntilIdle { vm1.filterCriteria.value?.query == "phở" }
        store1.clear()

        // Recreate ViewModel with the same SavedStateHandle after configuration change / process death
        val store2 = ViewModelStore()
        val vm2 = TransactionsViewModel(context, userId, handle)
        try {
            waitUntilIdle { vm2.filterCriteria.value?.categoryCode != null }
            val restored = vm2.filterCriteria.value!!
            assertEquals("EXPENSE", restored.type)
            assertEquals(TransactionPeriod.SELECTED_DAY, restored.period)
            assertEquals(Triple(2026, 11, 20), restored.selectedDay)
            assertEquals(vndAccId, restored.accountId)
            assertEquals(foodCatId, restored.categoryId)
            assertEquals("phở", restored.query)
        } finally {
            store2.clear()
        }
    }

    @Test
    fun budgetViewModel_computesOverallPercentageHalfUpAndLocalizesViewedMonth() {
        runBlocking {
        db.settingsDao().insertSettings(
            AppSettingsEntity(userId = userId, language = "en", currency = "USD")
        )
        val prevLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val now = System.currentTimeMillis()
            val cal = Calendar.getInstance().apply { timeInMillis = now }
            val month = cal.get(Calendar.MONTH) + 1
            val year = cal.get(Calendar.YEAR)

            db.budgetDao().insertBudget(
                BudgetEntity(userId = userId, category = "food", categoryId = foodCatId, limitAmount = 300.0, currency = "USD", month = month, year = year)
            )
            // 200 / 300 = 66.666...% -> HALF_UP rounds to 67 (truncation would give 66)
            db.transactionDao().insertTransaction(
                TransactionEntity(userId = userId, accountId = usdAccId, amount = 200.0, type = "EXPENSE", category = "food", categoryId = foodCatId, note = "Groceries", dateMs = now)
            )

            val store = ViewModelStore()
            val vm = ViewModelProvider(store, BudgetViewModel.Factory(context, userId))[BudgetViewModel::class.java]
            try {
                waitUntilIdle { vm.overallPercentage.value != null && vm.budgetItems.value?.isNotEmpty() == true }
                assertEquals(67, vm.overallPercentage.value)
                assertEquals(month to year, vm.viewedMonthYear.value)
                assertFalse("Month label must be localized, not hardcoded Tháng", vm.monthLabel.value.orEmpty().startsWith("Tháng"))

                // Check previousMonth wraps viewedMonthYear & triggers localized label update
                val expectedPrev = if (month == 1) (12 to year - 1) else ((month - 1) to year)
                vm.previousMonth()
                waitUntilIdle { vm.viewedMonthYear.value == expectedPrev }
                assertEquals(expectedPrev, vm.viewedMonthYear.value)
            } finally {
                store.clear()
            }
        } finally {
            Locale.setDefault(prevLocale)
        }
        }
    }

    private fun swapAppDatabaseInstance(target: Any?): Any? {
        val field = AppDatabase::class.java.getDeclaredField("INSTANCE")
        field.isAccessible = true
        val prev = field.get(null)
        field.set(null, target)
        return prev
    }

    private fun waitUntilIdle(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(25, TimeUnit.MILLISECONDS)
            if (condition()) return
            Thread.sleep(15L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
}

class TestFragmentHostActivity : AppCompatActivity() {
    var recreateCount: Int = 0
        private set

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyCurrentLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Financier)
        super.onCreate(savedInstanceState)
        setContentView(FrameLayout(this).apply { id = CONTAINER_ID })
    }

    override fun recreate() {
        recreateCount++
        super.recreate()
    }

    companion object {
        const val CONTAINER_ID = 0x1000F1
    }
}
