package com.example.vpnygg

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.example.vpnygg.ui.VPNYGGApp
import com.example.vpnygg.ui.theme.VPNYGGTheme

class MainActivity : ComponentActivity() {
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        (application as VPNYGGApplication).onNotificationPermissionResult(granted)
    }

    private val vpnConsent = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        (application as VPNYGGApplication)
            .onVpnConsentResult(result.resultCode == Activity.RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        (application as VPNYGGApplication).registerVpnConsentLauncher { intent ->
            vpnConsent.launch(intent)
        }
        (application as VPNYGGApplication).registerNotificationPermissionLauncher { permission ->
            notificationPermission.launch(permission)
        }
        // Permission prompts are driven by the first-run setup screen so the
        // user sees the explanation before the system dialog.
        setContent {
            VPNYGGTheme {
                VPNYGGApp()
            }
        }
    }

    override fun onDestroy() {
        (application as VPNYGGApplication).registerVpnConsentLauncher(null)
        (application as VPNYGGApplication).registerNotificationPermissionLauncher(null)
        super.onDestroy()
    }
}
