package com.example.appguard

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private fun dp(context: Context, value: Int): Int =
    (value * context.resources.displayMetrics.density).toInt()

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannel(this)
    }
}

@Entity(tableName = "app_rule")
data class AppRule(
    @PrimaryKey val packageName: String,
    val appName: String,
    val type: Int,
    val dailyLimitSec: Long,
    val pointPerMinute: Float,
    val enabled: Boolean = true
) {
    companion object {
        const val TYPE_FISH = 0
        const val TYPE_EFFORT = 1
        const val DEFAULT_FISH_RATE = 0.2f
        const val DEFAULT_EFFORT_RATE = 0.1f
    }
}

@Entity(tableName = "daily_usage", primaryKeys = ["date", "packageName"])
data class DailyUsage(
    val date: String,
    val packageName: String,
    val usedSec: Long
)

@Dao
interface AppRuleDao {
    @Query("SELECT * FROM app_rule ORDER BY type, appName")
    suspend fun getAll(): List<AppRule>

    @Query("SELECT * FROM app_rule WHERE packageName = :pkg")
    suspend fun get(pkg: String): AppRule?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: AppRule)

    @Query("DELETE FROM app_rule WHERE packageName = :pkg")
    suspend fun deleteByPkg(pkg: String)
}

@Dao
interface DailyUsageDao {
    @Query("SELECT * FROM daily_usage WHERE date = :date")
    suspend fun get(date: String): List<DailyUsage>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(list: List<DailyUsage>)

    @Query("DELETE FROM daily_usage WHERE date = :date")
    suspend fun clear(date: String)

    @Query("DELETE FROM daily_usage WHERE date < :date")
    suspend fun purgeBefore(date: String)
}

@Database(entities = [AppRule::class, DailyUsage::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun ruleDao(): AppRuleDao
    abstract fun usageDao(): DailyUsageDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "app_guard.db"
                ).build().also { INSTANCE = it }
            }
    }
}

class AppRepository(context: Context) {
    private val db = AppDatabase.get(context)
    private val ruleDao = db.ruleDao()
    private val usageDao = db.usageDao()

    suspend fun getAllRules(): List<AppRule> = ruleDao.getAll()

    suspend fun getRule(pkg: String): AppRule? = ruleDao.get(pkg)

    suspend fun saveRule(rule: AppRule) = ruleDao.upsert(rule)

    suspend fun deleteRule(pkg: String) = ruleDao.deleteByPkg(pkg)

    suspend fun getUsage(date: String): List<DailyUsage> = usageDao.get(date)

    suspend fun replaceUsage(date: String, map: Map<String, Long>) {
        db.withTransaction {
            usageDao.clear(date)
            usageDao.upsertAll(
                map.map { (pkg, sec) -> DailyUsage(date, pkg, sec) }
            )
        }
    }

    suspend fun purgeOld(beforeDate: String) = usageDao.purgeBefore(beforeDate)

    suspend fun computeTodayPoints(date: String): Float {
        val rules = ruleDao.getAll()
        val usage = usageDao.get(date).associate { it.packageName to it.usedSec }
        var total = 0f

        rules.forEach { r ->
            val sec = usage[r.packageName] ?: 0L
            val minutes = sec / 60f
            if (r.type == AppRule.TYPE_EFFORT) {
                total += minutes * r.pointPerMinute
            } else if (r.dailyLimitSec > 0 && sec > r.dailyLimitSec) {
                total -= ((sec - r.dailyLimitSec) / 60f) * r.pointPerMinute
            }
        }

        return total.coerceAtLeast(0f)
    }
}

object UsageStatsHelper {

    fun hasPermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager

        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }

        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun startOfToday(): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
