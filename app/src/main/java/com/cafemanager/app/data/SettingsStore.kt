package com.cafemanager.app.data

import android.content.Context

data class Profile(val cafeName: String, val ownerName: String, val phone: String, val address: String)

/** تنظیمات سبک برنامه. رمز به‌صورت Hash+Salt ذخیره می‌شود، نه متن ساده. */
class SettingsStore(ctx: Context) {
    private val p = ctx.getSharedPreferences("cafe_settings", Context.MODE_PRIVATE)
    private fun s(k: String) = p.getString(k, "") ?: ""
    private fun put(k: String, v: String) { p.edit().putString(k, v).apply() }

    var setupDone: Boolean
        get() = p.getBoolean("setupDone", false)
        set(v) { p.edit().putBoolean("setupDone", v).apply() }
    var pinHash: String
        get() = s("pinHash")
        set(v) = put("pinHash", v)
    var pinSalt: String
        get() = s("pinSalt")
        set(v) = put("pinSalt", v)
    var themeMode: Int // 0 خودکار، 1 روشن، 2 تاریک
        get() = p.getInt("themeMode", 0)
        set(v) { p.edit().putInt("themeMode", v).apply() }
    var autoLockSec: Int
        get() = p.getInt("autoLockSec", 60)
        set(v) { p.edit().putInt("autoLockSec", v).apply() }

    /** قفل ورود به برنامه (PIN) روشن/خاموش؛ پیش‌فرض روشن */
    var lockEnabled: Boolean
        get() = p.getBoolean("lockEnabled", true)
        set(v) { p.edit().putBoolean("lockEnabled", v).apply() }

    var fontScale: Float
        get() = p.getFloat("fontScale", 1.5f)
        set(v) { p.edit().putFloat("fontScale", v).apply() }

    val hasPin: Boolean get() = pinHash.isNotEmpty()

    fun profile() = Profile(s("cafeName"), s("ownerName"), s("phone"), s("address"))
    fun saveProfile(x: Profile) {
        p.edit().putString("cafeName", x.cafeName).putString("ownerName", x.ownerName)
            .putString("phone", x.phone).putString("address", x.address).apply()
    }
}
