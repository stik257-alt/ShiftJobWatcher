package ru.shiftjob.watcher

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scheduleHourlyWatcher(this)
        setContent {
            MaterialTheme {
                VacancyFeedScreen()
            }
        }
    }
}

@Composable
fun VacancyFeedScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var items by remember { mutableStateOf(VacancyStore.load(context)) }
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("График 1/3 · от 100 000 ₽ · Москва") }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {}

    fun refresh() {
        scope.launch {
            loading = true
            runCatching {
                VacancySync.runOnce(context, sendNotifications = false)
            }.onSuccess { (all, fresh) ->
                items = all
                statusText = "Найдено: ${all.size} · новых за проверку: ${fresh.size}"
            }.onFailure { err ->
                statusText = err.message ?: "Не удалось обновить список"
            }
            loading = false
        }
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        refresh()
    }

    val filtered = remember(items, query) {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) items
        else items.filter {
            it.title.lowercase().contains(needle) ||
                it.employer.lowercase().contains(needle) ||
                it.metro.lowercase().contains(needle)
        }
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Дежурный техник / инженер",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = { refresh() }, enabled = !loading) {
                    Text(if (loading) "Поиск..." else "Обновить")
                }
            }

            Spacer(Modifier.height(4.dp))
            Text(text = statusText, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Фильтр по метро, объекту или должности") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(12.dp))

            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(filtered, key = { it.id }) { vacancy ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "${vacancy.source} · ${vacancy.publishedAt}",
                                style = MaterialTheme.typography.labelSmall,
                            )
                            Text(
                                text = vacancy.title,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = vacancy.salaryText,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            val place = buildString {
                                append(vacancy.employer)
                                if (vacancy.metro.isNotBlank()) {
                                    append(" · м. ").append(vacancy.metro)
                                }
                            }
                            Text(text = place, style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.height(10.dp))
                            Button(onClick = {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(vacancy.url))
                                context.startActivity(intent)
                            }) {
                                Text("Открыть вакансию")
                            }
                        }
                    }
                }
            }
        }
    }
}
