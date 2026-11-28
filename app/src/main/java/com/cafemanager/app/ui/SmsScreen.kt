package com.cafemanager.app.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.ContactsContract
import android.telephony.SmsMessage
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cafemanager.app.data.AppDatabase
import com.cafemanager.app.data.SmsContact
import com.cafemanager.app.data.SmsOutbox
import com.cafemanager.app.data.SmsStatus
import com.cafemanager.app.sms.SmsSendService
import com.cafemanager.app.util.fa
import com.cafemanager.app.util.normDigits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** یک گیرنده: نام (می‌تواند خالی باشد) و موبایل یکدست‌شده (۰۹…) */
data class Rec(val name: String, val mobile: String)

/** شماره را به شکل 09xxxxxxxxx درمی‌آورد؛ اگر موبایل معتبر نبود null. */
fun normalizeMobile(raw: String): String? {
    var d = raw.normDigits().filter { it.isDigit() || it == '+' }.removePrefix("+")
    if (d.startsWith("0098")) d = "0" + d.removePrefix("0098")
    else if (d.startsWith("98") && d.length == 12) d = "0" + d.substring(2)
    else if (d.length == 10 && d.startsWith("9")) d = "0$d"
    return if (Regex("09\\d{9}").matches(d)) d else null
}

/** از یک متن (چسباندن لیست) همه‌ی شماره‌های موبایل معتبر را بدون تکرار درمی‌آورد. */
fun extractMobiles(text: String): List<String> {
    val out = LinkedHashSet<String>()
    for (line in text.normDigits().split(Regex("[\\n,;،]+"))) {
        val whole = normalizeMobile(line)
        if (whole != null) {
            out.add(whole)
            continue
        }
        for (tok in line.split(Regex("\\s+"))) normalizeMobile(tok)?.let { out.add(it) }
    }
    return out.toList()
}

private fun hasPerm(ctx: Context, p: String): Boolean =
    ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

private fun loadPhoneContacts(ctx: Context): List<Rec> {
    val out = LinkedHashMap<String, Rec>()
    val nameCol = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
    val numCol = ContactsContract.CommonDataKinds.Phone.NUMBER
    ctx.contentResolver.query(
        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
        arrayOf(nameCol, numCol), null, null, "$nameCol ASC"
    )?.use { c ->
        val iName = c.getColumnIndex(nameCol)
        val iNum = c.getColumnIndex(numCol)
        while (c.moveToNext()) {
            val m = normalizeMobile(c.getString(iNum) ?: "") ?: continue
            if (!out.containsKey(m)) out[m] = Rec((c.getString(iName) ?: "").trim(), m)
        }
    }
    return out.values.toList()
}

class SmsViewModel(app: Application) : AndroidViewModel(app) {
    private val db = AppDatabase.get(app)
    private val prefs = app.getSharedPreferences("sms_prefs", Context.MODE_PRIVATE)

    var text by mutableStateOf(prefs.getString("draft", "") ?: "")
        private set
    var delaySec by mutableIntStateOf(prefs.getInt("delaySec", 5))
        private set
    var pauseMin by mutableIntStateOf(prefs.getInt("batchPauseMin", 10))
        private set
    var info by mutableStateOf<String?>(null)
    val selected = mutableStateListOf<Rec>()

    val saved: StateFlow<List<SmsContact>> = db.smsContacts().all()
        .map { l ->
            l.sortedWith { a, b ->
                faCollator.compare(a.name.ifBlank { a.mobile }, b.name.ifBlank { b.mobile })
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val outbox: StateFlow<List<SmsOutbox>> = db.smsOutbox().lastBatch()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private fun launchSafe(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: Exception) {
                info = "عملیات انجام نشد. دوباره تلاش کنید."
            }
        }
    }

    fun updateText(t: String) {
        text = t
        prefs.edit().putString("draft", t).apply()
    }

    fun updateDelay(s: Int) {
        delaySec = s
        prefs.edit().putInt("delaySec", s).apply()
    }

    fun updatePause(m: Int) {
        pauseMin = m
        prefs.edit().putInt("batchPauseMin", m).apply()
    }

    fun add(list: List<Rec>) {
        val have = selected.map { it.mobile }.toHashSet()
        list.forEach { if (have.add(it.mobile)) selected.add(it) }
    }

    fun remove(mobile: String) {
        selected.removeAll { it.mobile == mobile }
    }

    fun clearSelected() {
        selected.clear()
    }

    fun saveContacts(list: List<Rec>) = launchSafe {
        db.smsContacts().insertAll(list.map { SmsContact(name = it.name, mobile = it.mobile) })
    }

    fun deleteSaved(mobiles: List<String>) = launchSafe {
        mobiles.chunked(500).forEach { db.smsContacts().deleteByMobiles(it) }
    }

    fun enqueue(ctx: Context) {
        val list = selected.toList()
        val msg = text.trim()
        if (list.isEmpty() || msg.isEmpty()) return
        launchSafe {
            val dao = db.smsOutbox()
            dao.cancelPending()
            dao.deleteOlder(System.currentTimeMillis() - 60L * 24 * 3600 * 1000)
            val batch = (dao.lastBatchId() ?: 0L) + 1
            dao.insertAll(list.map { SmsOutbox(batchId = batch, name = it.name, mobile = it.mobile, text = msg) })
            selected.clear()
            SmsSendService.start(ctx.applicationContext)
        }
    }

    fun resume(ctx: Context) = SmsSendService.start(ctx.applicationContext)
    fun stop(ctx: Context) = SmsSendService.stop(ctx.applicationContext)
    fun cancelRemaining() = launchSafe { db.smsOutbox().cancelPending() }
    fun retryFailed(ctx: Context) = launchSafe {
        db.smsOutbox().retryFailed()
        SmsSendService.start(ctx.applicationContext)
    }
}

@Composable
fun SmsScreen(onBack: () -> Unit) {
    val vm: SmsViewModel = viewModel()
    val ctx = LocalContext.current
    val saved by vm.saved.collectAsState()
    val outbox by vm.outbox.collectAsState()
    val running by SmsSendService.running.collectAsState()
    val waitMin by SmsSendService.waitMinutes.collectAsState()
    val customers by remember { AppDatabase.get(ctx).customers().search("") }.collectAsState(emptyList())

    var dialog by remember { mutableStateOf<String?>(null) }
    var phoneList by remember { mutableStateOf<List<Rec>?>(null) }

    val customerRecs = remember(customers) {
        customers.mapNotNull { c ->
            normalizeMobile(c.mobile)?.let { Rec("${c.firstName} ${c.lastName}".trim(), it) }
        }.distinctBy { it.mobile }
    }
    val savedRecs = remember(saved) { saved.map { Rec(it.name, it.mobile) } }

    // ---------- مجوزها ----------
    val smsPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.SEND_SMS] == true || hasPerm(ctx, Manifest.permission.SEND_SMS)) {
            vm.enqueue(ctx)
        } else {
            Toast.makeText(ctx, "بدون اجازه‌ی ارسال پیامک، ارسال ممکن نیست", Toast.LENGTH_LONG).show()
        }
    }
    val contactsPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) {
            dialog = "phone"
        } else {
            Toast.makeText(ctx, "اجازه‌ی دسترسی به مخاطبین داده نشد", Toast.LENGTH_LONG).show()
        }
    }
    val startSend: () -> Unit = {
        if (hasPerm(ctx, Manifest.permission.SEND_SMS)) {
            vm.enqueue(ctx)
        } else {
            val perms = if (Build.VERSION.SDK_INT >= 33) {
                arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.POST_NOTIFICATIONS)
            } else {
                arrayOf(Manifest.permission.SEND_SMS)
            }
            smsPerm.launch(perms)
        }
    }
    val openPhone: () -> Unit = {
        if (hasPerm(ctx, Manifest.permission.READ_CONTACTS)) {
            dialog = "phone"
        } else {
            contactsPerm.launch(Manifest.permission.READ_CONTACTS)
        }
    }

    LaunchedEffect(dialog) {
        if (dialog == "phone") {
            phoneList = null
            phoneList = withContext(Dispatchers.IO) {
                try {
                    loadPhoneContacts(ctx).sortedWith { a, b ->
                        faCollator.compare(a.name.ifBlank { a.mobile }, b.name.ifBlank { b.mobile })
                    }
                } catch (e: Exception) {
                    emptyList()
                }
            }
        }
    }

    // ---------- شمارنده‌ی حرف ----------
    val calc = remember(vm.text) { SmsMessage.calculateLength(vm.text, false) }
    val parts = calc[0]
    val used = calc[1]
    val left = calc[2]
    val perPart = if (calc[3] == SmsMessage.ENCODING_16BIT) 67 else 153
    val counter = when {
        vm.text.isEmpty() -> "هر پیامک فارسی تا ۷۰ حرف"
        parts == 1 -> "${used.fa()} از ${(used + left).fa()} حرف — ${left.fa()} حرف مانده"
        else -> "${used.fa()} حرف: ${parts.fa()} پیامک حساب می‌شود (هر بخش ${perPart.fa()} حرف)"
    }

    vm.info?.let { msg ->
        AlertDialog(
            onDismissRequest = { vm.info = null },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = { vm.info = null }) { Text("باشه") } }
        )
    }

    SubScreen("پیامک گروهی", onBack) { pad ->
        Column(
            Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedTextField(
                value = vm.text, onValueChange = vm::updateText,
                label = { Text("متن پیامک") }, minLines = 4,
                isError = parts > 1, modifier = Modifier.fillMaxWidth()
            )
            Text(
                counter, style = MaterialTheme.typography.bodySmall,
                color = if (parts > 1) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("گیرندگان: ${vm.selected.size.fa()} نفر", style = MaterialTheme.typography.titleSmall)
                    if (vm.selected.isNotEmpty()) {
                        val names = vm.selected.take(3).joinToString("، ") { it.name.ifBlank { it.mobile.fa() } }
                        val more = vm.selected.size - 3
                        Text(if (more > 0) "$names و ${more.fa()} نفر دیگر" else names, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { dialog = "customers" }, modifier = Modifier.weight(1f)) { Text("از مشتریان") }
                        OutlinedButton(onClick = { dialog = "saved" }, modifier = Modifier.weight(1f)) { Text("ذخیره‌شده‌ها") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { openPhone() }, modifier = Modifier.weight(1f)) { Text("مخاطبین گوشی") }
                        OutlinedButton(onClick = { dialog = "manual" }, modifier = Modifier.weight(1f)) { Text("افزودن شماره") }
                    }
                    if (vm.selected.isNotEmpty()) {
                        TextButton(onClick = { dialog = "list" }) { Text("مشاهده و حذف گیرندگان") }
                    }
                }
            }

            Text("فاصله‌ی بین دو پیامک", style = MaterialTheme.typography.titleSmall)
            val delays = listOf(3, 5, 10, 20)
            val delayLabels = delays.map { "${it.fa()} ثانیه" }
            ChipsRow(delayLabels, "${vm.delaySec.fa()} ثانیه") { vm.updateDelay(delays[delayLabels.indexOf(it)]) }

            Text("مکث بعد از هر ${SmsSendService.BATCH_SIZE.fa()} پیامک", style = MaterialTheme.typography.titleSmall)
            val pauses = listOf(10, 20, 30)
            val pauseLabels = pauses.map { "${it.fa()} دقیقه" }
            ChipsRow(pauseLabels, "${vm.pauseMin.fa()} دقیقه") { vm.updatePause(pauses[pauseLabels.indexOf(it)]) }

            Button(
                enabled = vm.selected.isNotEmpty() && vm.text.isNotBlank() && !running,
                onClick = { dialog = "confirm" },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (running) "در حال ارسال…" else "ارسال به ${vm.selected.size.fa()} نفر") }
            Text(
                "ارسال با سیم‌کارت پیش‌فرض پیامک گوشی انجام می‌شود.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (outbox.isNotEmpty()) {
                val total = outbox.size
                val cPending = outbox.count { it.status == SmsStatus.PENDING }
                val cSubmitted = outbox.count { it.status == SmsStatus.SUBMITTED }
                val cSent = outbox.count { it.status == SmsStatus.SENT }
                val cFailed = outbox.count { it.status == SmsStatus.FAILED }
                val cCancelled = outbox.count { it.status == SmsStatus.CANCELLED }
                val processed = total - cPending - cCancelled
                HorizontalDivider()
                Text("آخرین ارسال", style = MaterialTheme.typography.titleSmall)
                LinearProgressIndicator(progress = { processed.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                if (running && waitMin > 0) {
                    Text(
                        "استراحت بین دسته‌ها: ${waitMin.fa()} دقیقه تا دسته‌ی بعد",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary
                    )
                }
                KV("کل گیرندگان", total.fa())
                KV("ارسال‌شده", cSent.fa())
                if (cSubmitted > 0) KV("در انتظار تأیید سیستم", cSubmitted.fa())
                KV("ناموفق", cFailed.fa())
                KV("باقی‌مانده", cPending.fa())
                if (cCancelled > 0) KV("لغوشده", cCancelled.fa())

                if (running) {
                    OutlinedButton(onClick = { vm.stop(ctx) }, modifier = Modifier.fillMaxWidth()) { Text("توقف ارسال") }
                } else {
                    if (cPending > 0) {
                        Button(onClick = { vm.resume(ctx) }, modifier = Modifier.fillMaxWidth()) {
                            Text("ادامه‌ی ارسال (${cPending.fa()} باقی‌مانده)")
                        }
                        OutlinedButton(onClick = { vm.cancelRemaining() }, modifier = Modifier.fillMaxWidth()) { Text("لغو باقی‌مانده‌ها") }
                    }
                    if (cFailed > 0) {
                        OutlinedButton(onClick = { vm.retryFailed(ctx) }, modifier = Modifier.fillMaxWidth()) {
                            Text("ارسال دوباره‌ی ناموفق‌ها")
                        }
                        TextButton(onClick = { dialog = "failed" }) { Text("دیدن ناموفق‌ها") }
                    }
                }
            }
        }
    }

    // ---------- دیالوگ‌ها ----------
    when (dialog) {
        "confirm" -> {
            val n = vm.selected.size
            val batches = (n + SmsSendService.BATCH_SIZE - 1) / SmsSendService.BATCH_SIZE
            val totalSec = n * vm.delaySec + (batches - 1) * vm.pauseMin * 60
            val minutes = (totalSec + 59) / 60
            val timeText = if (minutes >= 60) "${(minutes / 60).fa()} ساعت و ${(minutes % 60).fa()} دقیقه" else "${minutes.fa()} دقیقه"
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text("ارسال پیامک گروهی") },
                text = {
                    Text(
                        "این پیام برای ${n.fa()} نفر ارسال می‌شود: جمعاً ${(n * parts).fa()} پیامک " +
                            "(${parts.fa()} پیامک برای هر نفر).\n" +
                            "ارسال در ${batches.fa()} دسته‌ی ${SmsSendService.BATCH_SIZE.fa()} تایی، با ${vm.pauseMin.fa()} دقیقه مکث بین دسته‌ها.\n" +
                            "زمان تقریبی: $timeText.\n\n" +
                            "هزینه طبق تعرفه‌ی سیم‌کارت شماست. می‌توانید برنامه را ببندید، ولی گوشی را خاموش نکنید.\n" +
                            "اپراتور ممکن است ارسال زیاد را محدود کند؛ برای تعداد زیاد در چند نوبت بفرستید."
                    )
                },
                confirmButton = { TextButton(onClick = { dialog = null; startSend() }) { Text("ارسال") } },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("انصراف") } }
            )
        }
        "customers" -> RecipientPickerDialog(
            title = "انتخاب از مشتریان", source = customerRecs,
            onConfirm = { list, _ -> vm.add(list); dialog = null },
            onDismiss = { dialog = null }
        )
        "saved" -> RecipientPickerDialog(
            title = "مخاطبین ذخیره‌شده", source = savedRecs,
            onConfirm = { list, _ -> vm.add(list); dialog = null },
            onDismiss = { dialog = null },
            onDelete = { list -> vm.deleteSaved(list.map { it.mobile }) }
        )
        "phone" -> RecipientPickerDialog(
            title = "مخاطبین گوشی", source = phoneList ?: emptyList(), loading = phoneList == null,
            showSaveOption = true,
            onConfirm = { list, save ->
                vm.add(list)
                if (save) vm.saveContacts(list)
                dialog = null
            },
            onDismiss = { dialog = null }
        )
        "manual" -> ManualAddDialog(
            onConfirm = { list, save ->
                vm.add(list)
                if (save) vm.saveContacts(list)
                dialog = null
            },
            onDismiss = { dialog = null }
        )
        "list" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("گیرندگان (${vm.selected.size.fa()})") },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(vm.selected.toList(), key = { it.mobile }) { r ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(r.name.ifBlank { "بدون نام" })
                                Text(r.mobile.fa(), style = MaterialTheme.typography.bodySmall)
                            }
                            IconButton(onClick = { vm.remove(r.mobile) }) { Icon(Icons.Default.Close, "حذف") }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text("بستن") } },
            dismissButton = { TextButton(onClick = { vm.clearSelected(); dialog = null }) { Text("پاک کردن همه") } }
        )
        "failed" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("ارسال‌های ناموفق") },
            text = {
                val bad = outbox.filter { it.status == SmsStatus.FAILED }
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(bad, key = { it.id }) { r ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Text(r.name.ifBlank { "بدون نام" })
                            Text(r.mobile.fa(), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text("بستن") } }
        )
    }
}

@Composable
private fun RecipientPickerDialog(
    title: String,
    source: List<Rec>,
    onConfirm: (List<Rec>, Boolean) -> Unit,
    onDismiss: () -> Unit,
    showSaveOption: Boolean = false,
    onDelete: ((List<Rec>) -> Unit)? = null,
    loading: Boolean = false
) {
    var q by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(setOf<String>()) }
    var save by remember { mutableStateOf(true) }
    val n = q.normDigits().trim()
    val shown = remember(source, n) {
        if (n.isEmpty()) source else source.filter { it.name.contains(n, true) || it.mobile.contains(n) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    q, { q = it }, label = { Text("جستجو (نام یا شماره)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { picked = picked + shown.map { it.mobile } }) { Text("انتخاب همه‌ی نتایج") }
                    TextButton(onClick = { picked = emptySet() }) { Text("هیچ‌کدام") }
                }
                if (loading) Text("در حال خواندن…") else if (shown.isEmpty()) Text("موردی پیدا نشد")
                LazyColumn(Modifier.heightIn(max = 280.dp)) {
                    items(shown, key = { it.mobile }) { r ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                picked = if (r.mobile in picked) picked - r.mobile else picked + r.mobile
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = r.mobile in picked, onCheckedChange = null)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(r.name.ifBlank { "بدون نام" })
                                Text(r.mobile.fa(), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                if (showSaveOption) {
                    Row(Modifier.fillMaxWidth().clickable { save = !save }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = save, onCheckedChange = null)
                        Spacer(Modifier.width(8.dp))
                        Text("برای دفعات بعد هم ذخیره شوند")
                    }
                }
                if (onDelete != null) {
                    TextButton(
                        enabled = picked.isNotEmpty(),
                        onClick = {
                            onDelete(source.filter { it.mobile in picked })
                            picked = emptySet()
                        }
                    ) { Text("حذف انتخاب‌شده‌ها از ذخیره‌شده‌ها", color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = picked.isNotEmpty(),
                onClick = { onConfirm(source.filter { it.mobile in picked }, save) }
            ) { Text("افزودن ${picked.size.fa()} نفر") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("بستن") } }
    )
}

@Composable
private fun ManualAddDialog(onConfirm: (List<Rec>, Boolean) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var numbers by remember { mutableStateOf("") }
    var save by remember { mutableStateOf(true) }
    val found = remember(numbers) { extractMobiles(numbers) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("افزودن شماره") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    name, { name = it }, label = { Text("نام (اختیاری، فقط وقتی یک شماره است)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    numbers, { numbers = it }, label = { Text("شماره‌ها (هر خط یک شماره، یا لیست را بچسبانید)") },
                    minLines = 4, modifier = Modifier.fillMaxWidth()
                )
                Text("${found.size.fa()} شماره‌ی موبایل معتبر پیدا شد", style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth().clickable { save = !save }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = save, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    Text("برای دفعات بعد هم ذخیره شوند")
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = found.isNotEmpty(),
                onClick = { onConfirm(found.map { Rec(if (found.size == 1) name.trim() else "", it) }, save) }
            ) { Text("افزودن") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("بستن") } }
    )
}
