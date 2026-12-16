package com.example.vpnygg.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Central place for permission/system-screen helpers used by the first-run
 * setup screen. Android settings actions are intentionally opened one by one:
 * vendors often hide OEM-specific switches behind the app-details screen, so
 * the user gets explicit links instead of an unreliable "enable everything"
 * intent.
 */
object PermissionGuide {
    data class Status(
        val granted: Boolean,
        val label: String,
    )

    fun notificationStatus(context: Context): Status {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return Status(
                granted = NotificationManagerCompat.from(context).areNotificationsEnabled(),
                label = if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                    "Разрешены"
                } else {
                    "Отключены в настройках"
                },
            )
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED && NotificationManagerCompat.from(context).areNotificationsEnabled()
        return Status(
            granted = granted,
            label = if (granted) "Разрешены" else "Требуется разрешение",
        )
    }

    fun vpnStatus(context: Context): Status = try {
        val granted = VpnService.prepare(context) == null
        Status(
            granted = granted,
            label = if (granted) "Разрешено" else "Требуется подтверждение",
        )
    } catch (_: Throwable) {
        Status(granted = false, label = "Не удалось проверить")
    }

    fun batteryStatus(context: Context): Status {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return Status(true, "Оптимизация не применяется")
        }
        val manager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignored = manager?.isIgnoringBatteryOptimizations(context.packageName) == true
        return Status(
            granted = ignored,
            label = if (ignored) "Без ограничений" else "Оптимизация включена",
        )
    }

    fun backgroundDataStatus(context: Context): Status {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return Status(true, "Проверка недоступна")
        val status = try {
            manager.getRestrictBackgroundStatus()
        } catch (_: Throwable) {
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED
        }
        val granted = status != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        return Status(
            granted = granted,
            label = when (status) {
                ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> "Фоновый интернет ограничен"
                ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED -> "В исключениях"
                else -> "Не ограничен"
            },
        )
    }

    fun appDetailsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            android.net.Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun notificationSettingsIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return appDetailsIntent(context)
    }

    fun batteryOptimizationIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(android.net.Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return appDetailsIntent(context)
    }

    fun batteryOptimizationListIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            appDetailsIntent(context)
        }

    fun backgroundDataIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val action = "android.settings.IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS"
            val intent = Intent(action)
                .setData(android.net.Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(context.packageManager) != null) return intent
        }
        return appDetailsIntent(context)
    }
}
