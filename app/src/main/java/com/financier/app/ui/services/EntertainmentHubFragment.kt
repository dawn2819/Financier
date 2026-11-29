package com.financier.app.ui.services

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.financier.app.R
import com.financier.app.common.AppAudio
import com.financier.app.common.AuthVault
import com.financier.app.common.SecureStorageException
import com.financier.app.common.SecurityUtils
import com.financier.app.common.SessionManager
import com.financier.app.databinding.FragmentEntertainmentHubBinding
import com.financier.app.databinding.ItemCheckinDayBinding
import com.google.android.material.card.MaterialCardView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

class EntertainmentHubFragment : Fragment() {

    private var _binding: FragmentEntertainmentHubBinding? = null
    private val binding get() = _binding!!

    private var isSpinning = false
    private var currentWheelRotation = 0f

    // Wheel prizes in order (6 segments) — simulated rewards only, never alters real ledger.
    private val wheelPrizes = listOf(
        WheelPrize("100 điểm thưởng", 100.0, false, "Nhận 100 điểm thưởng mô phỏng Financier"),
        WheelPrize("Voucher EVN 50K", 50000.0, true, "Voucher giảm 50K hóa đơn tiền điện (mô phỏng)"),
        WheelPrize("Chúc bạn may mắn lần sau", 0.0, false, "Chúc bạn may mắn vào ngày mai nhé!"),
        WheelPrize("500 điểm thưởng", 500.0, false, "Nhận 500 điểm thưởng mô phỏng Financier!"),
        WheelPrize("Voucher Highlands 30K", 30000.0, true, "Voucher giảm 30K thanh toán Highlands (mô phỏng)"),
        WheelPrize("1.000 điểm thưởng", 1000.0, false, "Đại thắng 1.000 điểm thưởng mô phỏng Financier!")
    )

    data class WheelPrize(
        val name: String,
        val amount: Double,
        val isVoucher: Boolean,
        val description: String
    )

    data class VoucherItem(
        val title: String,
        val description: String,
        val code: String
    )

    private val userVouchers = mutableListOf(
        VoucherItem("Giảm 50.000 ₫ Hóa đơn Điện", "Áp dụng hóa đơn EVN từ 200.000 ₫", "EVN50K"),
        VoucherItem("Hoàn 20% Nước sinh hoạt", "Giảm tối đa 30.000 ₫ khi thanh toán nước", "WATER20"),
        VoucherItem("Giảm 30K Nạp điện thoại", "Áp dụng nạp điện thoại mệnh giá từ 100.000 ₫", "PHONE30")
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentEntertainmentHubBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.toolbar.setNavigationOnClickListener {
            AppAudio.playClick(requireContext())
            findNavController().navigateUp()
        }

        setupCheckin()
        setupLuckyWheel()
        setupTarotCards()
        renderVouchers()
    }

    // -------------------------------------------------------------
    // 1. DAILY CHECK-IN
    // -------------------------------------------------------------
    private fun setupCheckin() {
        val ctx = requireContext()
        runCatching { ctx.deleteSharedPreferences("financier_entertainment") }

        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        val userId = SessionManager.getUserId(ctx)
        val initialState = if (SessionManager.isSessionUnlocked(ctx) && userId > 0L) {
            try {
                AuthVault.getCheckinState(ctx, userId)
            } catch (_: SecureStorageException) {
                AuthVault.CheckinState("", 0)
            }
        } else {
            AuthVault.CheckinState("", 0)
        }

        updateCheckinUI(initialState.streak, initialState.lastDate == todayStr)

        binding.btnCheckinNow.setOnClickListener {
            AppAudio.playClick(ctx)
            val activeUserId = SessionManager.getUserId(ctx)
            if (!SessionManager.isSessionUnlocked(ctx) || activeUserId <= 0L) {
                Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val currentState = try {
                AuthVault.getCheckinState(ctx, activeUserId)
            } catch (_: SecureStorageException) {
                Toast.makeText(ctx, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (currentState.lastDate == todayStr) {
                Toast.makeText(ctx, "Bạn đã điểm danh hôm nay rồi!", Toast.LENGTH_SHORT).show()
                updateCheckinUI(currentState.streak, true)
                return@setOnClickListener
            }

            val newStreak = if (currentState.streak >= 7) 1 else currentState.streak + 1
            val pointsGain = if (newStreak == 7) 500L else 100L
            try {
                val rewardOutcome = AuthVault.applySimulatedRewardEvent(
                    context = ctx,
                    userId = activeUserId,
                    eventId = "checkin_$todayStr",
                    pointsDelta = pointsGain,
                    isSpin = false,
                    todayDate = todayStr
                )
                AuthVault.saveCheckinState(ctx, activeUserId, todayStr, newStreak)
                val totalPoints = (rewardOutcome as? AuthVault.SimulatedRewardOutcome.Awarded)?.totalPoints
                    ?: AuthVault.getSimulatedRewards(ctx, activeUserId, todayStr).points
                updateCheckinUI(newStreak, true, totalPoints)

                AlertDialog.Builder(ctx)
                    .setTitle("🎉 Điểm danh thành công!")
                    .setMessage("Chúc mừng bạn đã nhận được +$pointsGain điểm thưởng mô phỏng (không ghi vào sổ thu/chi).\nChuỗi hiện tại: $newStreak ngày · Tổng điểm: $totalPoints điểm.")
                    .setPositiveButton("Tuyệt vời", null)
                    .show()
            } catch (_: SecureStorageException) {
                Toast.makeText(ctx, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
        }
    }

    private fun updateCheckinUI(streak: Int, isCheckedToday: Boolean, simulatedPoints: Long? = null) {
        val ctx = requireContext()
        val displayStreak = if (streak == 0) 1 else streak
        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        val pts = simulatedPoints ?: runCatching {
            val uid = SessionManager.getUserId(ctx)
            if (uid > 0L) AuthVault.getSimulatedRewards(ctx, uid, todayStr).points else 0L
        }.getOrDefault(0L)
        binding.tvStreakCount.text = "Chuỗi $displayStreak ngày · $pts điểm"

        if (isCheckedToday) {
            binding.btnCheckinNow.isEnabled = false
            binding.btnCheckinNow.text = "✓ Đã điểm danh hôm nay"
        } else {
            binding.btnCheckinNow.isEnabled = true
            binding.btnCheckinNow.text = "Điểm danh hôm nay (+điểm mô phỏng)"
        }

        // Update day items
        val dayViews = listOf(
            binding.day1.root to 1,
            binding.day2.root to 2,
            binding.day3.root to 3,
            binding.day4.root to 4,
            binding.day5.root to 5,
            binding.day6.root to 6,
            binding.day7.root to 7
        )

        for ((dayRoot, dayIndex) in dayViews) {
            val tvLabel = dayRoot.findViewById<TextView>(R.id.tv_day_label)
            val cardCircle = dayRoot.findViewById<MaterialCardView>(R.id.card_day_circle)
            val ivStatus = dayRoot.findViewById<ImageView>(R.id.iv_day_status)
            val tvReward = dayRoot.findViewById<TextView>(R.id.tv_day_reward)

            tvLabel.text = "N$dayIndex"
            tvReward.text = if (dayIndex == 7) "+500đ*" else "+100đ*"

            if (dayIndex <= streak) {
                cardCircle.setCardBackgroundColor(ContextCompat.getColor(requireContext(), R.color.primary))
                ivStatus.setImageResource(R.drawable.ic_check)
                ivStatus.setColorFilter(ContextCompat.getColor(requireContext(), android.R.color.white))
            } else {
                cardCircle.setCardBackgroundColor(ContextCompat.getColor(requireContext(), R.color.surface_container_highest))
                ivStatus.setImageResource(R.drawable.ic_add)
                ivStatus.setColorFilter(ContextCompat.getColor(requireContext(), R.color.on_surface_variant))
            }
        }
    }

    // -------------------------------------------------------------
    // 2. LUCKY WHEEL
    // -------------------------------------------------------------
    private fun setupLuckyWheel() {
        binding.btnSpinWheel.setOnClickListener {
            if (isSpinning) return@setOnClickListener
            val ctx = requireContext()
            val uid = SessionManager.getUserId(ctx)
            if (!SessionManager.isSessionUnlocked(ctx) || uid <= 0L) {
                Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
            val state = try {
                AuthVault.getSimulatedRewards(ctx, uid, todayStr)
            } catch (_: SecureStorageException) {
                Toast.makeText(ctx, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (state.spinsToday >= AuthVault.MAX_DAILY_SIMULATED_SPINS) {
                Toast.makeText(
                    ctx,
                    getString(R.string.lucky_wheel_daily_limit, AuthVault.MAX_DAILY_SIMULATED_SPINS),
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            AppAudio.playClick(ctx)
            spinWheel(uid, todayStr)
        }
    }

    private fun spinWheel(expectedUserId: Long, todayStr: String) {
        isSpinning = true
        binding.btnSpinWheel.isEnabled = false

        // Pick random prize index
        val targetIndex = Random.nextInt(wheelPrizes.size)
        val selectedPrize = wheelPrizes[targetIndex]

        val segmentAngle = 360f / wheelPrizes.size
        val extraRounds = 360f * 6
        val targetAngle = extraRounds + (360f - (targetIndex * segmentAngle + segmentAngle / 2f))

        val animator = ObjectAnimator.ofFloat(
            binding.ivLuckyWheel,
            "rotation",
            currentWheelRotation,
            currentWheelRotation + targetAngle
        )
        animator.duration = 3800
        animator.interpolator = DecelerateInterpolator(2.5f)

        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                currentWheelRotation = (currentWheelRotation + targetAngle) % 360f
                isSpinning = false
                if (!isAdded || _binding == null) return
                binding.btnSpinWheel.isEnabled = true

                handlePrizeWon(selectedPrize, expectedUserId, todayStr)
            }
        })

        animator.start()
    }

    private fun handlePrizeWon(prize: WheelPrize, expectedUserId: Long, todayStr: String) {
        val ctx = requireContext()
        if (!SessionManager.isSessionUnlocked(ctx) || SessionManager.getUserId(ctx) != expectedUserId) {
            return
        }
        AppAudio.playClick(ctx)
        val pointsDelta = if (!prize.isVoucher) prize.amount.toLong().coerceAtLeast(0L) else 0L
        val eventId = "wheel_${todayStr}_${SecurityUtils.generateRandomTokenHex(8)}"
        val outcome = try {
            AuthVault.applySimulatedRewardEvent(
                context = ctx,
                userId = expectedUserId,
                eventId = eventId,
                pointsDelta = pointsDelta,
                isSpin = true,
                todayDate = todayStr
            )
        } catch (_: SecureStorageException) {
            Toast.makeText(ctx, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
            return
        }

        if (outcome is AuthVault.SimulatedRewardOutcome.DailyLimitReached) {
            Toast.makeText(
                ctx,
                getString(R.string.lucky_wheel_daily_limit, AuthVault.MAX_DAILY_SIMULATED_SPINS),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        binding.tvWheelResult.text = "Kết quả: ${prize.name}"
        if (outcome is AuthVault.SimulatedRewardOutcome.Awarded) {
            val checkinState = runCatching { AuthVault.getCheckinState(ctx, expectedUserId) }
                .getOrDefault(AuthVault.CheckinState("", 0))
            updateCheckinUI(checkinState.streak, checkinState.lastDate == todayStr, outcome.totalPoints)
        }

        if (prize.isVoucher) {
            val newVoucher = VoucherItem(prize.name, prize.description, "WHEEL" + Random.nextInt(1000, 9999))
            userVouchers.add(0, newVoucher)
            renderVouchers()
        }

        AlertDialog.Builder(ctx)
            .setTitle(if (prize.amount > 0 || prize.isVoucher) "🎁 Chúc Mừng Bạn!" else "May Mắn Lần Sau")
            .setMessage("${prize.description}\n\n(Điểm thưởng và quà trò chơi mang tính mô phỏng, không làm thay đổi số dư thật.)")
            .setPositiveButton("Tuyệt vời", null)
            .show()
    }

    // -------------------------------------------------------------
    // 3. TAROT CARDS FLIP
    // -------------------------------------------------------------
    private fun setupTarotCards() {
        val tarotCards = listOf(
            binding.cardTarot1 to ("Tài Vận" to "Quẻ Tài Vận: Hôm nay vận may gõ cửa, có lộc ăn uống hoặc nhận tiền bất ngờ từ bạn bè. Số may mắn: 68 - 86."),
            binding.cardTarot2 to ("Công Danh" to "Quẻ Công Danh: Công việc hanh thông, kế hoạch chi tiêu đang đi đúng hướng, sắp có tin vui tăng thu nhập. Số may mắn: 39 - 79."),
            binding.cardTarot3 to ("Bình An" to "Quẻ Bình An: Tiền bạc ổn định, tâm an trí sáng, là thời điểm tốt để tích lũy và đầu tư kiến thức tài chính. Số may mắn: 28 - 99.")
        )

        for ((cardView, pair) in tarotCards) {
            cardView.setOnClickListener {
                AppAudio.playClick(requireContext())
                flipTarotCard(cardView, pair.first, pair.second)
            }
        }
    }

    private fun flipTarotCard(view: View, title: String, message: String) {
        // 3D rotation flip
        val flipOut = ObjectAnimator.ofFloat(view, "rotationY", 0f, 90f).apply { duration = 200 }
        val flipIn = ObjectAnimator.ofFloat(view, "rotationY", -90f, 0f).apply { duration = 200 }

        flipOut.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                view.alpha = 0.85f
                flipIn.start()
            }
        })

        flipIn.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (!isAdded) return
                AlertDialog.Builder(requireContext())
                    .setTitle("🔮 $title")
                    .setMessage(message)
                    .setPositiveButton("Đã hiểu", null)
                    .show()
            }
        })

        flipOut.start()
    }

    // -------------------------------------------------------------
    // 4. VOUCHERS LIST
    // -------------------------------------------------------------
    private fun renderVouchers() {
        binding.containerVouchers.removeAllViews()
        val inflater = LayoutInflater.from(requireContext())

        userVouchers.forEach { voucher ->
            val itemView = inflater.inflate(R.layout.item_voucher_card, binding.containerVouchers, false)
            val tvTitle = itemView.findViewById<TextView>(R.id.tv_voucher_title)
            val tvDesc = itemView.findViewById<TextView>(R.id.tv_voucher_desc)
            val tvCode = itemView.findViewById<TextView>(R.id.tv_voucher_code)
            val btnUse = itemView.findViewById<View>(R.id.btn_use_voucher)

            tvTitle.text = voucher.title
            tvDesc.text = voucher.description
            tvCode.text = "Mã: ${voucher.code} · HSD: 30 ngày"

            btnUse.setOnClickListener {
                AppAudio.playClick(requireContext())
                try {
                    findNavController().navigate(R.id.action_entertainmentHubFragment_to_billsHubFragment)
                } catch (_: Exception) {
                    Toast.makeText(requireContext(), "Mã '${voucher.code}' đã sẵn sàng áp dụng tại Hóa Đơn", Toast.LENGTH_SHORT).show()
                }
            }

            binding.containerVouchers.addView(itemView)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}