package com.financier.app.ui.crypto

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.financier.app.R
import com.financier.app.common.AuthVault
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SecureStorageException
import com.financier.app.common.SessionManager
import com.financier.app.databinding.FragmentCryptoWalletBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Locale

class CryptoWalletFragment : Fragment() {
    private var _binding: FragmentCryptoWalletBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentCryptoWalletBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ctx = requireContext()
        runCatching { ctx.deleteSharedPreferences(LEGACY_CRYPTO_PREFS) }
        binding.cryptoWatchButton.setOnClickListener {
            ensureCryptoConsent { watchAddress() }
        }
        binding.cryptoRefreshButton.setOnClickListener {
            if (!SessionManager.isSessionUnlocked(ctx)) {
                Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ensureCryptoConsent {
                loadMarket()
                val address = binding.cryptoAddress.text?.toString()?.trim().orEmpty()
                if (address.matches(ADDRESS_REGEX)) loadWallet(address, binding.cryptoTokenContract.text?.toString()?.trim().orEmpty())
            }
        }

        if (!SessionManager.isSessionUnlocked(ctx)) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return
        }
        val userId = SessionManager.getUserId(ctx)
        val saved = try {
            AuthVault.getCryptoWatchlist(ctx, userId)
        } catch (_: SecureStorageException) {
            Toast.makeText(ctx, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
            AuthVault.CryptoWatchlist("", "")
        }
        binding.cryptoAddress.setText(saved.address)
        binding.cryptoTokenContract.setText(saved.tokenContract)
        if (AuthVault.hasCryptoNetworkConsent(ctx, userId)) {
            loadMarket()
            if (saved.address.matches(ADDRESS_REGEX)) {
                loadWallet(saved.address, saved.tokenContract)
            }
        } else {
            ensureCryptoConsent {
                loadMarket()
                if (saved.address.matches(ADDRESS_REGEX)) {
                    loadWallet(saved.address, saved.tokenContract)
                }
            }
        }
    }

    private fun ensureCryptoConsent(onAllowed: () -> Unit) {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return
        }
        if (AuthVault.hasCryptoNetworkConsent(ctx, userId)) {
            onAllowed()
            return
        }
        ScreenSecurityHelper.showSecure(
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.crypto_network_consent_title)
                .setMessage(R.string.crypto_network_consent_msg)
                .setPositiveButton(R.string.crypto_network_consent_accept) { _, _ ->
                    if (SessionManager.isSessionUnlocked(ctx)) {
                        runCatching { AuthVault.setCryptoNetworkConsent(ctx, userId, true) }
                        onAllowed()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun watchAddress() {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return
        }
        val address = binding.cryptoAddress.text?.toString()?.trim().orEmpty()
        val token = binding.cryptoTokenContract.text?.toString()?.trim().orEmpty()
        if (!address.matches(ADDRESS_REGEX) || (token.isNotEmpty() && !token.matches(ADDRESS_REGEX))) {
            binding.cryptoWalletResult.text = getString(R.string.crypto_address_invalid)
            return
        }
        try {
            AuthVault.saveCryptoWatchlist(ctx, userId, address, token)
        } catch (_: SecureStorageException) {
            Toast.makeText(ctx, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
            return
        }
        loadWallet(address, token)
    }

    private fun loadMarket() {
        binding.cryptoMarketStatus.text = getString(R.string.crypto_loading)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { CryptoReadOnlyRepository.getMarketSnapshot() } }
            val current = _binding ?: return@launch
            result.onSuccess { snapshot ->
                val btc = snapshot.bitcoin
                val bnb = snapshot.bnb
                current.cryptoMarketStatus.text = listOf(
                    getString(R.string.crypto_btc_price, formatPrice(btc.usd), formatPrice(btc.vnd), formatChange(btc.change24h)),
                    getString(R.string.crypto_bnb_price, formatPrice(bnb.usd), formatPrice(bnb.vnd), formatChange(bnb.change24h))
                ).joinToString("\n")
            }.onFailure {
                current.cryptoMarketStatus.text = getString(R.string.crypto_price_error)
            }
        }
    }

    private fun loadWallet(address: String, token: String) {
        binding.cryptoWalletResult.text = getString(R.string.crypto_loading)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { CryptoReadOnlyRepository.getWalletSnapshot(address, token.ifBlank { null }) }
            }
            val current = _binding ?: return@launch
            result.onSuccess { snapshot ->
                val lines = mutableListOf(getString(R.string.crypto_wallet_balance, snapshot.bnb))
                if (snapshot.token != null) {
                    lines += getString(R.string.crypto_token_balance, snapshot.token, snapshot.tokenSymbol.orEmpty())
                }
                current.cryptoWalletResult.text = lines.joinToString("\n")
            }.onFailure {
                current.cryptoWalletResult.text = getString(R.string.crypto_wallet_error)
            }
        }
    }

    private fun formatPrice(value: String): String = value.toBigDecimalOrNull()?.let { amount ->
        NumberFormat.getNumberInstance(Locale.US).apply { maximumFractionDigits = if (amount > java.math.BigDecimal("100")) 0 else 2 }.format(amount)
    } ?: value

    private fun formatChange(value: String): String = value.toBigDecimalOrNull()?.let { "${"%.2f".format(Locale.US, it)}%" } ?: value

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val LEGACY_CRYPTO_PREFS = "crypto_watch_only"
        private val ADDRESS_REGEX = Regex("^0x[0-9a-fA-F]{40}$")
    }
}
