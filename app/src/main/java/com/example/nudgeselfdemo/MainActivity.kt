package com.example.nudgeselfdemo

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                NudgeHomeScreen()
            }
        }
    }
}

private val HighContrastBg = Color(0xFFF8FAFC)
private val HighContrastInk = Color(0xFF0F172A)
private val MutedInk = Color(0xFF475569)
private val CardSurface = Color(0xFFFFFFFF)
private val CardOutline = Color(0xFFCBD5E1)
private val PrimaryBlue = Color(0xFF1D4ED8)
private val WhatsAppGreen = Color(0xFF15803D)
private val GmailRed = Color(0xFFB91C1C)
private val WarningAmber = Color(0xFFB45309)
private val WarningBg = Color(0xFFFEF3C7)
private val EnabledBg = Color(0xFFDCFCE7)

@Composable
fun NudgeHomeScreen() {
    val context = LocalContext.current
    val isInspectionMode = LocalInspectionMode.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val isServiceConnected by NudgeSessionController.isServiceConnected.collectAsState()
    val activeGoal by NudgeSessionController.activeGoal.collectAsState()
    val activeFreeformGoal by NudgeSessionController.activeFreeformGoal.collectAsState()
    val currentCommand by NudgeSessionController.currentCommand.collectAsState()
    val selectedLocale by NudgeSessionController.selectedLocale.collectAsState()

    var isSettingsEnabled by remember {
        mutableStateOf(!isInspectionMode && isAccessibilityServiceEnabled(context))
    }
    var goalText by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    val serviceReady = isServiceConnected || isSettingsEnabled
    val isGuiding = activeGoal != null || activeFreeformGoal != null

    if (!isInspectionMode) {
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    isSettingsEnabled = isAccessibilityServiceEnabled(context)
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    val voiceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()?.trim()
            if (!spoken.isNullOrEmpty()) {
                goalText = spoken
                statusMessage = null
            }
        }
    }

    fun launchGoal(goal: UserGoal) {
        if (!serviceReady) {
            statusMessage = "Please enable Nudge in Accessibility Settings first."
            return
        }
        statusMessage = null
        NudgeSessionController.startGuide(goal)
        // Take the user to the Home screen so the floating pointer starts guiding immediately.
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        runCatching { context.startActivity(homeIntent) }
    }

    fun launchFreeformGoal(rawGoal: String) {
        if (!serviceReady) {
            statusMessage = "Please enable Nudge in Accessibility Settings first."
            return
        }
        val cleaned = rawGoal.trim()
        if (cleaned.isEmpty()) {
            statusMessage = "Type or say what you want help with first."
            return
        }
        statusMessage = null
        NudgeSessionController.startFreeformGuide(cleaned)
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        runCatching { context.startActivity(homeIntent) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(HighContrastBg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header
        Column {
            Text(
                text = "Nudge",
                fontSize = 30.sp,
                fontWeight = FontWeight.ExtraBold,
                color = HighContrastInk
            )
            Text(
                text = "Visual pointer + voice guide powered by Gemini 3.5 Flash-Lite. You always stay in control.",
                fontSize = 14.sp,
                color = MutedInk,
                lineHeight = 20.sp
            )
        }

        // Accessibility Permission Status Card
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = CardSurface,
            border = BorderStroke(
                width = 1.5.dp,
                color = if (serviceReady) WhatsAppGreen.copy(alpha = 0.45f) else WarningAmber.copy(alpha = 0.6f)
            ),
            shadowElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Accessibility Service",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = HighContrastInk
                    )
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = if (serviceReady) EnabledBg else WarningBg
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .background(
                                        if (serviceReady) WhatsAppGreen else WarningAmber,
                                        CircleShape
                                    )
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (serviceReady) "Enabled" else "Disabled",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (serviceReady) WhatsAppGreen else WarningAmber
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = if (serviceReady) {
                        "Ready to show the floating pointer and speak step-by-step guidance."
                    } else {
                        "Enable \"Nudge Visual & Voice Guide\" in Accessibility Settings so Nudge can show the pointer over other apps."
                    },
                    fontSize = 13.sp,
                    color = MutedInk,
                    lineHeight = 18.sp
                )

                if (!serviceReady) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { openAccessibilitySettings(context) },
                        colors = ButtonDefaults.buttonColors(containerColor = HighContrastInk),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Text(
                            text = "Open Accessibility Settings",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }
            }
        }

        // Language Selection
        Text(
            text = "Language",
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = HighContrastInk
        )
        val languages = listOf(
            "English" to Locale.Builder().setLanguage("en").setRegion("US").build(),
            "Hindi" to Locale.Builder().setLanguage("hi").build(),
            "Hinglish" to Locale.Builder().setLanguage("hi").setRegion("IN").build(),
            "Bengali" to Locale.Builder().setLanguage("bn").build()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            languages.forEach { (name, locale) ->
                val isSelected = selectedLocale.language == locale.language && selectedLocale.country == locale.country
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isSelected) PrimaryBlue else CardSurface,
                    border = BorderStroke(1.dp, if (isSelected) PrimaryBlue else CardOutline),
                    modifier = Modifier.clickable { NudgeSessionController.setLocale(locale) }
                ) {
                    Text(
                        text = name,
                        fontSize = 13.sp,
                        color = if (isSelected) Color.White else HighContrastInk,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // Quick-Start Preset Buttons
        Text(
            text = "Quick Start",
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = HighContrastInk
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Button(
                onClick = { launchGoal(UserGoal(TargetApp.WHATSAPP)) },
                colors = ButtonDefaults.buttonColors(containerColor = WhatsAppGreen),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp)
            ) {
                Text(
                    text = "Guide me on\nWhatsApp",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    lineHeight = 18.sp,
                    textAlign = TextAlign.Center
                )
            }

            Button(
                onClick = { launchGoal(UserGoal(TargetApp.GMAIL)) },
                colors = ButtonDefaults.buttonColors(containerColor = GmailRed),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp)
            ) {
                Text(
                    text = "Guide me on\nGmail",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    lineHeight = 18.sp,
                    textAlign = TextAlign.Center
                )
            }
        }

        // Goal Input + Voice + Start/Stop Toggle
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = CardSurface,
            border = BorderStroke(1.5.dp, CardOutline),
            shadowElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Or ask Nudge to help with any app",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = HighContrastInk
                )
                Spacer(modifier = Modifier.height(10.dp))

                OutlinedTextField(
                    value = goalText,
                    onValueChange = {
                        goalText = it
                        statusMessage = null
                    },
                    placeholder = {
                        Text(
                            text = "e.g., Turn on hotspot or Attach a photo in WhatsApp",
                            color = MutedInk.copy(alpha = 0.7f),
                            fontSize = 14.sp
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = HighContrastInk,
                        unfocusedTextColor = HighContrastInk,
                        focusedBorderColor = PrimaryBlue,
                        unfocusedBorderColor = CardOutline
                    ),
                    trailingIcon = {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = PrimaryBlue.copy(alpha = 0.1f),
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .clickable {
                                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                        putExtra(
                                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                                        )
                                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, selectedLocale.language + "-" + selectedLocale.country)
                                        putExtra(
                                            RecognizerIntent.EXTRA_PROMPT,
                                            "Say e.g. Send WhatsApp to Mom"
                                        )
                                    }
                                    try {
                                        voiceLauncher.launch(intent)
                                    } catch (_: ActivityNotFoundException) {
                                        statusMessage = "Voice input is unavailable on this device; type your goal above."
                                    }
                                }
                        ) {
                            Text(
                                text = "Mic",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = PrimaryBlue,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(12.dp))

                Button(
                    onClick = {
                        if (isGuiding) {
                            NudgeSessionController.stopGuide()
                            statusMessage = "Guide stopped."
                        } else {
                            launchFreeformGoal(goalText)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isGuiding) GmailRed else PrimaryBlue
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                ) {
                    Text(
                        text = if (isGuiding) "Stop Guide" else "Start Guide",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }

                statusMessage?.let { msg ->
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = msg,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = WarningAmber
                    )
                }
            }
        }

        // Active Guide Live Status Card
        if (isGuiding) {
            val goalLabel = activeGoal?.targetApp?.displayName?.uppercase()
                ?: activeFreeformGoal?.take(28)?.uppercase().orEmpty()
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xFF0F172A),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "ACTIVE GUIDE Â· $goalLabel",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color(0xFFFCD34D)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = currentCommand?.spokenText()
                            ?: "Switch to your Home screen to begin.",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { NudgeSessionController.stopGuide() },
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.5f)),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Stop Guide",
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

private fun openAccessibilitySettings(context: Context) {
    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
    }
    context.startActivity(intent)
}

private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val expected = ComponentName(
        context.packageName,
        "${context.packageName}.NudgeAccessibilityService"
    ).flattenToString()
    val enabledServices = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    return enabledServices
        .split(':')
        .any { it.equals(expected, ignoreCase = true) }
}

@Preview(showBackground = true)
@Composable
private fun NudgeHomePreview() {
    MaterialTheme {
        NudgeHomeScreen()
    }
}
