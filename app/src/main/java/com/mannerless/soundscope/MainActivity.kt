package com.mannerless.soundscope

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.mannerless.soundscope.watch.WatchEvent
import com.mannerless.soundscope.watch.WatchService
import com.mannerless.soundscope.watch.WatchState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                Scaffold { innerPadding ->
                    Surface(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                        SoundscopeScreen()
                    }
                }
            }
        }
    }
}

private fun requiredPermissions(): List<String> {
    val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        perms.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    return perms
}

private fun hasAllPermissions(context: android.content.Context): Boolean =
    requiredPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

@Composable
private fun SoundscopeScreen() {
    val context = LocalContext.current

    var hasPermission by remember { mutableStateOf(hasAllPermissions(context)) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { hasPermission = hasAllPermissions(context) }

    val isRunning by WatchState.isRunning.collectAsState()
    val levelDbfs by WatchState.latestLevelDbfs.collectAsState()
    val events by WatchState.recentEvents.collectAsState()
    val error by WatchState.errorMessage.collectAsState()

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("Soundscope", style = MaterialTheme.typography.headlineMedium)
        Text(
            "detects faint or distant sounds, separates them from the room tone, and identifies each one",
            style = MaterialTheme.typography.bodySmall,
        )

        if (!hasPermission) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Microphone and notification access needed.")
                Button(onClick = { permissionLauncher.launch(requiredPermissions().toTypedArray()) }) {
                    Text("Grant access")
                }
            }
            return@Column
        }

        error?.let { Text("error: $it", color = MaterialTheme.colorScheme.error) }

        val clamped = levelDbfs.coerceIn(-90.0, 0.0)
        val progress = ((clamped + 90.0) / 90.0).toFloat()
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (levelDbfs.isFinite()) "%.0f dBFS".format(levelDbfs) else "-- dBFS", modifier = Modifier.padding(end = 8.dp))
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(8.dp))
        }

        Button(
            modifier = Modifier.padding(vertical = 12.dp),
            onClick = {
                val intent = Intent(context, WatchService::class.java)
                if (isRunning) {
                    intent.action = WatchService.ACTION_STOP
                    context.startService(intent)
                } else {
                    ContextCompat.startForegroundService(context, intent)
                }
            },
        ) {
            Text(if (isRunning) "Stop watching" else "Start watching")
        }

        Text(
            if (events.isEmpty()) "No events yet." else "${events.size} event(s), most recent first:",
            style = MaterialTheme.typography.titleSmall,
        )

        LazyColumn(modifier = Modifier.fillMaxSize().padding(top = 8.dp)) {
            items(events) { ev -> EventRow(ev) }
        }
    }
}

private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

@Composable
private fun EventRow(ev: WatchEvent) {
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(ev.label ?: "unidentified", style = MaterialTheme.typography.titleMedium)
                Text(timeFormat.format(Date(ev.timestampMs)), style = MaterialTheme.typography.bodySmall)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    "${ev.distanceVerdict ?: "?"}" +
                        (ev.distanceScore?.let { " (%.2f)".format(it) } ?: ""),
                )
                Text(ev.confidence?.let { "%.0f%%".format(it * 100) } ?: "")
            }
            Text(
                "%.2fs - %.2fs   %.0f-%.0f Hz".format(ev.start, ev.end, ev.bandHz.first, ev.bandHz.second),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
