package com.ccvpn.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private val Bg = Color(0xFF0B1120)
private val Panel = Color(0xFF172337)
private val Blue = Color(0xFF2563EB)
private val Muted = Color(0xFF94A3B8)
private val Green = Color(0xFF34D399)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { CcVpnApp() }
    }
}

@Composable
fun CcVpnApp() {
    val context = LocalContext.current
    var selectedTab by remember { mutableStateOf(0) }
    var configs by remember(context) { mutableStateOf(ConfigStorage.load(context)) }
    var collecting by remember { mutableStateOf(false) }
    var collectMessage by remember { mutableStateOf("برای دریافت کانفیگ‌های عمومی، دکمه زیر را بزنید.") }
    val scope = rememberCoroutineScope()
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = Bg,
            surface = Panel,
            primary = Blue,
            secondary = Green,
            onBackground = Color.White,
            onSurface = Color.White
        )
    ) {
        Scaffold(
            containerColor = Bg,
            bottomBar = {
                NavigationBar(containerColor = Panel, contentColor = Color.White) {
                    val items = listOf("خانه", "کشورها", "برترین‌ها", "تنظیمات")
                    val icons = listOf(Icons.Default.Home, Icons.Default.Public, Icons.Default.EmojiEvents, Icons.Default.Settings)
                    items.forEachIndexed { index, label ->
                        NavigationBarItem(
                            selected = selectedTab == index,
                            onClick = { selectedTab = index },
                            icon = { Icon(icons[index], contentDescription = label) },
                            label = { Text(label, fontSize = 10.sp) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = Color.White,
                                indicatorColor = Blue,
                                unselectedIconColor = Muted,
                                selectedTextColor = Color.White,
                                unselectedTextColor = Muted
                            )
                        )
                    }
                }
            }
        ) { padding ->
            when (selectedTab) {
                0 -> HomeScreen(padding, configs, collecting, collectMessage) {
                    scope.launch {
                        collecting = true
                        collectMessage = "در حال دریافت از منابع عمومی..."
                        try {
                            val report = ConfigCollector.collect()
                            if (report.configs.isNotEmpty()) {
                                configs = report.configs
                                ConfigStorage.save(context, report.configs)
                                collectMessage = "${report.configs.size} کانفیگ ذخیره شد | منابع موفق: ${report.successfulSources} | ناموفق: ${report.failedSources} | بدون کانفیگ: ${report.emptySources}؛ هنوز تست نشده‌اند."
                            } else {
                                collectMessage = "کانفیگ تازه‌ای پیدا نشد | منابع موفق: ${report.successfulSources} | ناموفق: ${report.failedSources}؛ فهرست قبلی حفظ شد."
                            }
                        } catch (_: Exception) {
                            collectMessage = "دریافت ناموفق بود؛ اتصال اینترنت را بررسی کنید."
                        } finally {
                            collecting = false
                        }
                    }
                }
                1 -> CountriesScreen(padding, configs)
                2 -> TopScreen(padding, configs)
                else -> SettingsScreen(padding)
            }
        }
    }
}

@Composable
private fun HomeScreen(padding: PaddingValues, configs: List<CollectedConfig>, collecting: Boolean, collectMessage: String, onCollect: () -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item { Spacer(Modifier.height(24.dp)) }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Surface(color = Blue, shape = RoundedCornerShape(14.dp)) {
                    Icon(Icons.Default.Shield, null, Modifier.padding(12.dp), tint = Color.White)
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("CCVPN", fontSize = 25.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text("SMART VPN", fontSize = 10.sp, color = Muted, letterSpacing = 2.sp)
                }
                Spacer(Modifier.weight(1f))
                Icon(Icons.Default.Settings, null, tint = Muted)
            }
        }
        item { Spacer(Modifier.height(44.dp)) }
        item { Text("وضعیت اتصال", color = Muted, fontSize = 14.sp) }
        item {
            Text(
                "موتور اتصال هنوز آماده نیست",
                color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold
            )
        }
        item { Text("تا تکمیل و آزمایش موتور VPN، اتصال غیرفعال است.", color = Muted, fontSize = 11.sp) }
        item { Spacer(Modifier.height(26.dp)) }
        item {
            Surface(
                onClick = {},
                enabled = false,
                shape = CircleShape,
                color = Color(0xFF142B50),
                border = androidx.compose.foundation.BorderStroke(3.dp, Blue),
                modifier = Modifier.size(174.dp)
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Icon(Icons.Default.PowerSettingsNew, null, tint = Color(0xFF60A5FA), modifier = Modifier.size(54.dp))
                    Text("به‌زودی", color = Muted, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Text("در حال توسعه", color = Muted, fontSize = 11.sp)
                }
            }
        }
        item { Spacer(Modifier.height(28.dp)) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MetricCard("پینگ", "-- ms", Modifier.weight(1f))
                MetricCard("سرعت دانلود", "-- Mbps", Modifier.weight(1f))
            }
        }
        item { Spacer(Modifier.height(14.dp)) }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("بهترین سرور", color = Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    Text("هنوز سروری انتخاب نشده", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("پس از جمع‌آوری و تست نمایش داده می‌شود", color = Muted, fontSize = 11.sp)
                }
            }
        }
        item { Spacer(Modifier.height(14.dp)) }
        item {
            Button(
                onClick = onCollect,
                enabled = !collecting,
                modifier = Modifier.fillMaxWidth().height(54.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Default.Refresh, null)
                Spacer(Modifier.width(8.dp))
                Text(if (collecting) "در حال جمع‌آوری..." else "دریافت کانفیگ‌های عمومی")
            }
        }
        item {
            Spacer(Modifier.height(10.dp))
            Text(collectMessage, color = Muted, fontSize = 12.sp)
        }
        if (configs.isNotEmpty()) {
            item {
                Spacer(Modifier.height(12.dp))
                Text("کانفیگ‌های دریافت‌شده (${configs.size})", color = Color.White, fontWeight = FontWeight.Bold)
                Text("این فهرست هنوز تأییدشده یا رتبه‌بندی سرعت نیست.", color = Muted, fontSize = 11.sp)
            }
            items(configs.take(30).size) { index ->
                val config = configs[index]
                Card(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    colors = CardDefaults.cardColors(containerColor = Panel)
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(config.protocol + " · " + config.remark.take(48), color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text(config.host + ":" + config.port, color = Muted, fontSize = 11.sp)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun MetricCard(title: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(title, color = Muted, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            Text(value, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun CountriesScreen(padding: PaddingValues, configs: List<CollectedConfig>) {
    val countries = configs.mapNotNull { it.countryCode }
        .filter { it.matches(Regex("[A-Z]{2}")) }
        .groupingBy { it }
        .eachCount()
        .toList()
        .sortedByDescending { it.second }

    Column(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
        Text("کشورها و سرورها", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
        Text("کشورهای استخراج‌شده از برچسب کانفیگ‌ها؛ هنوز با موقعیت IP تأیید نشده‌اند.", color = Muted, fontSize = 12.sp)
        Spacer(Modifier.height(16.dp))
        if (countries.isEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                Text(
                    "هنوز کد کشور قابل تشخیصی در کانفیگ‌های دریافت‌شده وجود ندارد. تشخیص جغرافیایی واقعی در مرحله بعد اضافه می‌شود.",
                    color = Muted, modifier = Modifier.padding(18.dp)
                )
            }
        } else {
            countries.forEach { (code, count) ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                    colors = CardDefaults.cardColors(containerColor = Panel)
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(code, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
                        Spacer(Modifier.weight(1f))
                        Text("$count کانفیگ", color = Muted, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun TopScreen(padding: PaddingValues, configs: List<CollectedConfig>) {
    Column(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
        Text("۱۰۰ سرور برتر", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text("دریافت‌شده: ${configs.size} کانفیگ", color = Muted, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
        Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
            Text(
                if (configs.isEmpty()) {
                    "هنوز کانفیگی دریافت نشده است."
                } else {
                    "کانفیگ‌ها دریافت شده‌اند، اما تا زمان تست واقعی اتصال، پایداری و سرعت، رتبه‌بندی و معرفی ۱۰۰ مورد برتر انجام نمی‌شود."
                },
                color = Muted, modifier = Modifier.padding(18.dp)
            )
        }
    }
}

@Composable
private fun SettingsScreen(padding: PaddingValues) {
    Column(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
        Text("تنظیمات", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))
        Text("پروتکل‌های هدف", color = Muted)
        Spacer(Modifier.height(8.dp))
        listOf("VLESS", "VMess", "Trojan", "Shadowsocks", "Hysteria2", "TUIC", "WireGuard", "OpenVPN", "SOCKS").forEach {
            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                colors = CardDefaults.cardColors(containerColor = Panel)
            ) {
                Text(it, color = Color.White, modifier = Modifier.padding(13.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        Text("نسخه 0.1.0 · زیرساخت اولیه", color = Muted, fontSize = 11.sp)
    }
}
