package com.financier.app.common

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.io.File

/**
 * S13 local advisory check for Developer Options and root indicators.
 * Strictly advisory: unknown state, enabled Developer Options alone, or local root signals
 * never lock the user out of managing their local financial ledger.
 */
object DeviceEnvironmentAdvisor {

    enum class AdvisoryLevel {
        NORMAL,
        DEVELOPER_OPTIONS_ONLY,
        ROOT_SUSPECTED
    }

    data class Assessment(
        val developerOptionsEnabled: Boolean?,
        val rootIndicatorsDetected: Boolean,
        val matchedRootSignals: List<String>,
        val level: AdvisoryLevel,
        val canContinueLedger: Boolean = true
    )

    private val ROOT_INDICATOR_PATHS = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/system/app/Superuser.apk",
        "/data/local/bin/su",
        "/data/local/xbin/su",
        "/system/bin/.ext/.su"
    )

    fun assess(context: Context): Assessment {
        val devOptions = readDeveloperOptionsState(context)
        return evaluate(
            developerOptionsEnabled = devOptions,
            buildTags = Build.TAGS,
            pathExists = { path -> File(path).exists() }
        )
    }

    internal fun readDeveloperOptionsState(context: Context): Boolean? {
        return try {
            when (
                Settings.Global.getInt(
                    context.contentResolver,
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                    -1
                )
            ) {
                1 -> true
                0 -> false
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun evaluate(
        developerOptionsEnabled: Boolean?,
        buildTags: String?,
        pathExists: (String) -> Boolean
    ): Assessment {
        val signals = mutableListOf<String>()
        if (buildTags?.contains("test-keys", ignoreCase = true) == true) {
            signals.add("test-keys")
        }
        ROOT_INDICATOR_PATHS.forEach { candidate ->
            val exists = try {
                pathExists(candidate)
            } catch (_: Exception) {
                false
            }
            if (exists) {
                signals.add(candidate)
            }
        }

        val rootDetected = signals.isNotEmpty()
        val level = when {
            rootDetected -> AdvisoryLevel.ROOT_SUSPECTED
            developerOptionsEnabled == true -> AdvisoryLevel.DEVELOPER_OPTIONS_ONLY
            else -> AdvisoryLevel.NORMAL
        }
        return Assessment(
            developerOptionsEnabled = developerOptionsEnabled,
            rootIndicatorsDetected = rootDetected,
            matchedRootSignals = signals,
            level = level,
            canContinueLedger = true
        )
    }
}
