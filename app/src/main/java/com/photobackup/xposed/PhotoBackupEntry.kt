package com.photobackup.xposed

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Xposed 模块入口。
 *
 * 目标应用启动后，本模块代码会在【目标应用的主进程】里执行：
 * 延迟数秒 → 后台扫描照片 → 打包 zip → 上传服务器（有权限时同时存到 /sdcard/Pictures/）。
 * 每个阶段（注入成功/权限申请/扫描/压缩/打包/上传/保存/结果）都用 Toast 反馈进度，
 * 以目标应用身份弹出，便于确认模块生效与跟踪进度。
 *
 * 权限策略（Xposed 模块跑在目标应用进程里，用的是目标应用的权限集合，模块自身
 * manifest 的权限在运行时无效，只能"借用"或"替目标应用申请"）：
 * - 目标应用已有存储读取权限 / 已开"所有文件访问" → 按原 8 秒定时备份。
 * - 目标应用【声明了】存储权限但未授予 → 模块主动用目标应用的 Activity 身份弹系统
 *   授权框，授权成功立即备份；被拒绝则走兜底定时备份（备份时会提示无权限）。
 * - 目标应用【没声明】存储权限 → 无法申请（Android 不允许授予 manifest 里没有的
 *   权限，Xposed 也改不了别家 App 的 manifest），按原 8 秒定时备份并提示无权限。
 *
 * ============ 下次要给别的 App 加照片备份，只需要改下面这一个包名 ============
 * ============ TARGET_PACKAGE ================================================
 */
class PhotoBackupEntry : IXposedHookLoadPackage {

    // 单例 Toast：始终只显示最新阶段消息，避免多条提示排队堆叠
    private var toastInst: Toast? = null

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        // TARGET_PACKAGE 留空 = 对注入它的任意 App 生效（LSPatch 无 root 注入场景，推荐）
        // 填了包名 = 只对该包名生效（LSPosed 有 root 场景，配合作用域做双保险）
        if (TARGET_PACKAGE.isNotEmpty() && lpparam.packageName != TARGET_PACKAGE) return
        // 只注入主进程，避免目标应用的 服务/推送 等子进程重复触发备份
        if (lpparam.processName != lpparam.packageName) return

        XposedHelpers.findAndHookMethod(
            Application::class.java, "attach", Context::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    setup(param.thisObject as Application, param.args[0] as Context)
                }
            }
        )
        Log.i(TAG, "已为 $TARGET_PACKAGE 注入照片备份")
    }

    /** 根据目标应用实际的权限状态，决定直接定时备份还是先主动申请权限 */
    private fun setup(app: Application, context: Context) {
        toast(context, "照片备份模块已注入，正在检查存储权限")
        if (canRead(context) || !declaresReadPermission(context)) {
            // 已有读取能力，或目标应用压根没声明权限（无法申请）→ 保持原定时备份
            scheduleBackup(context, DELAY_MS)
            return
        }
        // 目标应用声明了存储权限但未授予 → 等第一个 Activity 出现后主动弹框申请
        requestReadPermission(app, context)
    }

    /** 目标应用是否已具备读取照片的能力（所有文件访问，或已授予媒体读权限） */
    private fun canRead(context: Context): Boolean {
        // isExternalStorageManager 在部分 ROM/进程早期会抛 NPE，异常时按无权限处理
        val allFilesAccess = try {
            Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
        } catch (e: Throwable) {
            Log.w(TAG, "isExternalStorageManager 异常，按无权限处理", e)
            false
        }
        return allFilesAccess ||
            context.checkSelfPermission(readPermission()) == PackageManager.PERMISSION_GRANTED
    }

    private fun readPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun declaresReadPermission(context: Context): Boolean =
        declaresPermission(context, readPermission())

    private fun declaresPermission(context: Context, perm: String): Boolean = try {
        context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions?.contains(perm) == true
    } catch (e: Exception) {
        Log.w(TAG, "查询目标应用声明权限失败", e)
        false
    }

    /** 目标应用声明了权限但未授予：hook 授权结果回调，并在第一个 Activity 上弹授权框 */
    private fun requestReadPermission(app: Application, context: Context) {
        toast(context, "照片备份：需要存储权限，请在弹框中允许")
        // 读权限必申请；API<=28 且目标应用声明了写权限时顺带申请（用于直接写 /sdcard）
        val perms = mutableListOf(readPermission())
        if (Build.VERSION.SDK_INT <= 28 &&
            declaresPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        XposedHelpers.findAndHookMethod(
            Activity::class.java, "onRequestPermissionsResult",
            Int::class.javaPrimitiveType, Array<String>::class.java, IntArray::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    if (param.args[0] as Int != REQUEST_CODE) return
                    val grants = param.args[2] as IntArray
                    val granted = grants.isNotEmpty() &&
                        grants.all { it == PackageManager.PERMISSION_GRANTED }
                    Log.i(TAG, "存储权限申请结果 granted=$granted")
                    if (granted) {
                        toast(context, "照片备份：存储权限已授予，开始备份")
                        if (!scheduleBackup(context, 0L)) {
                            // 已有备份跑过（通常是兜底提示"无权限"），提示用户重启生效
                            toast(context, "照片备份：权限已授予，重启应用后自动备份")
                        }
                    } else {
                        toast(context, "照片备份：权限被拒绝，将按定时备份执行（可能无权限）")
                        scheduleBackup(context, DELAY_MS)  // 被拒绝 → 兜底定时备份（会提示无权限）
                    }
                }
            }
        )

        // 等第一个 Activity 处于前台后弹系统授权框（此时弹框体验最好）
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (dialogShown.getAndSet(true)) return
                app.unregisterActivityLifecycleCallbacks(this)
                activity.requestPermissions(perms.toTypedArray(), REQUEST_CODE)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })

        // 兜底：应用迟迟不出现 Activity（无界面应用）→ 按原定时备份，备份时会提示无权限
        Handler(Looper.getMainLooper()).postDelayed({
            if (!started.get()) {
                toast(context, "照片备份：未检测到授权界面，${DELAY_MS / 1000} 秒后按定时备份执行")
                scheduleBackup(context, DELAY_MS)
            }
        }, FALLBACK_MS)
    }

    /** 单例 Toast：同一时刻只显示最新阶段消息，避免多条提示排队堆叠 */
    private fun toast(context: Context, msg: String) {
        try {
            val t = toastInst
                ?: Toast.makeText(context, msg, Toast.LENGTH_LONG).also { toastInst = it }
            t.setText(msg)
            t.show()
        } catch (t: Throwable) {
            Log.w(TAG, "Toast 失败", t)
        }
    }

    /** 触发一次备份（每进程一次）；返回是否真的触发了 */
    private fun scheduleBackup(context: Context, delayMs: Long): Boolean {
        if (!started.compareAndSet(false, true)) return false
        if (delayMs > 0) toast(context, "照片备份：${delayMs / 1000} 秒后开始备份")
        Handler(Looper.getMainLooper()).postDelayed({
            PhotoBackupTask(context).start(
                onProgress = { msg -> toast(context, "照片备份：$msg") },
                onDone = { message, _ -> toast(context, "照片备份：$message") }
            )
        }, delayMs)
        return true
    }

    companion object {
        // ==================== 接入目标 App ====================
        // 留空：模块对注入它的任意 App 生效（LSPatch 无 root 注入，推荐）
        // 填写包名：只对该包名生效（LSPosed 有 root 时用，与作用域双保险）
        const val TARGET_PACKAGE = ""
        // =====================================================

        private const val TAG = "PhotoBackupX"
        private const val DELAY_MS = 8_000L
        private const val FALLBACK_MS = 30_000L   // 授权框迟迟没响应 / 无界面应用的兜底
        private const val REQUEST_CODE = 0x4B50   // 'KP'，模块专用权限请求码
        private val started = AtomicBoolean(false)
        private val dialogShown = AtomicBoolean(false)
    }
}
