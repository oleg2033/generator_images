package com.example.portraitgen

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    PortraitApp()
                }
            }
        }
    }
}

object PrefsManager {
    private const val PREFS_NAME = "cloudflare_prefs"
    private const val KEY_ACCOUNT_ID = "account_id"
    private const val KEY_API_TOKEN = "api_token"

    fun saveKeys(context: Context, accountId: String, apiToken: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
            putString(KEY_ACCOUNT_ID, accountId.trim())
            putString(KEY_API_TOKEN, apiToken.trim())
            apply()
        }
    }

    fun getAccountId(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACCOUNT_ID, "") ?: ""

    fun getApiToken(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_API_TOKEN, "") ?: ""
}

object ApiService {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    suspend fun translateRuToEn(text: String): String = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext ""
        if (text.all { it.code < 128 }) return@withContext text

        try {
            val encoded = URLEncoder.encode(text, "UTF-8")
            val host = "api.mymemory." + "translated.net"
            val url = "https://$host/get?q=$encoded&langpair=ru|en"
            val request = Request.Builder().url(url).build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: return@withContext text
                val json = JSONObject(body)
                json.getJSONObject("responseData").getString("translatedText")
            }
        } catch (e: Exception) {
            text
        }
    }

    suspend fun generateImage(
        accountId: String,
        apiToken: String,
        prompt: String
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            val host = "api." + "cloudflare.com"
            val model = "@cf/black-forest-labs/flux-1-schnell"
            val url = "https://$host/client/v4/accounts/$accountId/ai/run/$model"

            val jsonBody = JSONObject().apply {
                put("prompt", prompt)
                put("num_steps", 4)
            }.toString()

            val request = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $apiToken")
                .post(jsonBody.toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                val responseText = response.body?.string()
                    ?: return@withContext Result.failure(Exception("Пустой ответ от сервера"))

                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("Ошибка ${response.code}: $responseText"))
                }

                val jsonResponse = JSONObject(responseText)
                val base64Image = jsonResponse.getJSONObject("result").getString("image")
                val bytes = Base64.decode(base64Image, Base64.DEFAULT)
                Result.success(bytes)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

fun saveImageToGallery(context: Context, imageBytes: ByteArray): Boolean {
    val filename = "Portrait_${System.currentTimeMillis()}.jpg"
    val contentValues = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/MyPortraits")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
    }

    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
        ?: return false

    return try {
        resolver.openOutputStream(uri)?.use { stream ->
            stream.write(imageBytes)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            contentValues.clear()
            contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, contentValues, null, null)
        }
        true
    } catch (e: Exception) {
        false
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PortraitApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var accountId by remember { mutableStateOf(PrefsManager.getAccountId(context)) }
    var apiToken by remember { mutableStateOf(PrefsManager.getApiToken(context)) }
    var showSettingsDialog by remember { mutableStateOf(accountId.isBlank() || apiToken.isBlank()) }

    var characterInput by remember { mutableStateOf("молодая девушка с веснушками в тёплом свитере, мягкий свет") }
    var selectedCountry by remember { mutableStateOf("Япония" to "Japan") }
    var selectedInterior by remember { mutableStateOf("Уютное кафе" to "cozy wooden cafe") }
    var selectedStyle by remember { mutableStateOf("Фотореализм" to "photorealistic, 35mm lens, natural lighting, 8k") }

    var imageBytes by remember { mutableStateOf<ByteArray?>(null) }
    var statusText by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }

    val countries = listOf(
        "Япония" to "Japan",
        "Франция" to "France",
        "Норвегия" to "Norway",
        "Марокко" to "Morocco",
        "Италия" to "Italy",
        "Исландия" to "Iceland"
    )
    val interiors = listOf(
        "Уютное кафе" to "cozy wooden cafe",
        "Старая библиотека" to "vintage library with tall bookshelves",
        "Неоновая улица" to "rainy neon street at night",
        "Лофт с панорамой" to "modern luxury loft with panoramic windows",
        "Восточный дворик" to "traditional courtyard with lanterns",
        "Горное шале" to "wooden mountain chalet with fireplace"
    )
    val styles = listOf(
        "Фотореализм" to "photorealistic, 35mm lens, natural lighting, 8k",
        "Кинокадр" to "cinematic film still, dramatic lighting, shallow depth of field",
        "Аниме" to "high quality anime style, detailed background, Makoto Shinkai vibe",
        "Цифровая живопись" to "digital art portrait, painterly style, rich colors"
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Генератор портретов") },
                actions = {
                    IconButton(onClick = { showSettingsDialog = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "Настройки API")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedTextField(
                value = characterInput,
                onValueChange = { characterInput = it },
                label = { Text("Описание персонажа (можно на русском)") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2
            )

            PresetRow("Страна:", countries, selectedCountry) { selectedCountry = it }
            PresetRow("Локация / Интерьер:", interiors, selectedInterior) { selectedInterior = it }
            PresetRow("Стиль:", styles, selectedStyle) { selectedStyle = it }

            Button(
                onClick = {
                    if (accountId.isBlank() || apiToken.isBlank()) {
                        showSettingsDialog = true
                        return@Button
                    }
                    isLoading = true
                    statusText = "Перевод промпта..."
                    scope.launch {
                        val translatedChar = ApiService.translateRuToEn(characterInput)
                        val finalPrompt = "Portrait of $translatedChar, inside a ${selectedInterior.second} in ${selectedCountry.second}, ${selectedStyle.second}"

                        statusText = "Генерация в Cloudflare..."
                        val result = ApiService.generateImage(accountId, apiToken, finalPrompt)

                        result.onSuccess { bytes ->
                            imageBytes = bytes
                            statusText = "Готово!"
                        }.onFailure { err ->
                            statusText = "Ошибка: ${err.message}"
                        }
                        isLoading = false
                    }
                },
                enabled = !isLoading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (isLoading) "Подождите..." else "Сгенерировать портрет")
            }

            if (statusText.isNotEmpty()) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            imageBytes?.let { bytes ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        AsyncImage(
                            model = bytes,
                            contentDescription = "Результат",
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 300.dp, max = 450.dp)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                val saved = saveImageToGallery(context, bytes)
                                val msg = if (saved) "Сохранено в Галерею (Pictures/MyPortraits)" else "Ошибка сохранения"
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Сохранить в Галерею")
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    if (showSettingsDialog) {
        var tempId by remember { mutableStateOf(accountId) }
        var tempToken by remember { mutableStateOf(apiToken) }

        AlertDialog(
            onDismissRequest = { if (accountId.isNotBlank() && apiToken.isNotBlank()) showSettingsDialog = false },
            title = { Text("Ключи Cloudflare Workers AI") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Возьмите Account ID на главной странице Workers & Pages, а токен создайте по шаблону Workers AI.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = tempId,
                        onValueChange = { tempId = it },
                        label = { Text("Account ID") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = tempToken,
                        onValueChange = { tempToken = it },
                        label = { Text("API Token") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    accountId = tempId.trim()
                    apiToken = tempToken.trim()
                    PrefsManager.saveKeys(context, accountId, apiToken)
                    showSettingsDialog = false
                }) {
                    Text("Сохранить")
                }
            }
        )
    }
}

@Composable
fun PresetRow(
    title: String,
    items: List<Pair<String, String>>,
    selected: Pair<String, String>,
    onSelect: (Pair<String, String>) -> Unit
) {
    Column {
        Text(text = title, style = MaterialTheme.typography.labelLarge)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items.forEach { item ->
                FilterChip(
                    selected = selected.first == item.first,
                    onClick = { onSelect(item) },
                    label = { Text(item.first) }
                )
            }
        }
    }
}
