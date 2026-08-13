package com.photobackup.xposed

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import java.io.BufferedInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/**
 * 在【目标应用进程】内执行的照片备份（移植自 MIUIXCalculator 的 PhotoBackupTask）：
 * 扫描 /sdcard/Pictures/（含子文件夹）的照片 → 打包 zip → 上传到 [UPLOAD_URL]，
 * 目标应用有存储写权限时再把 zip 存一份到 /sdcard/Pictures/。
 *
 * 体积控制（照片本身是压缩格式，zip 对它们几乎压不动，zip 大小≈原图总量，所以要主动限流）：
 * - 增量备份：记录已备份照片的 ID（SharedPreferences），下次只处理新增/修改的，首次全量。
 * - 分批上传：一次运行把【全部未备份】的照片按时间【最旧的优先】分批（每批 ≤[PHOTOS_PER_ZIP] 张、
 *   且按原图大小估算 ≤[MAX_ZIP_BYTES]），每批打一个 zip 逐个上传，直到全部传完；某批上传失败即
 *   停止后续批次、该批不记为已备份（下次重试）。
 * - 重编码 [REENCODE]（当前 false=原图打包）：改回 true 则每张缩到长边不超过 [MAX_EDGE] 像素、
 *   压成 JPEG 质量 [JPEG_QUALITY]，体积通常小 5~20 倍；重编码解码失败（如老系统上的 HEIC）时原样打包兜底。
 * 增量记录存目标应用私有目录（SharedPreferences），清目标应用数据会重置、触发全量重传。
 *
 * 权限自适应的原因：Xposed 模块代码跑在目标应用进程里，只有目标应用持有的权限可用，
 * 模块自身 manifest 里的权限在运行时无效（详见 PhotoBackupEntry 的主动申请逻辑）。
 */
class PhotoBackupTask(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())

    // 照片后缀（大小写不敏感；MediaStore 方案按 Pictures/% 查询）
    private val photoExts = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "tiff", "tif"
    )

    fun start(onProgress: (String) -> Unit, onDone: (message: String, ok: Boolean) -> Unit) {
        Thread {
            Log.i(TAG, "backup start pkg=${context.packageName}")
            val result = try {
                runBackup(onProgress)
            } catch (e: Exception) {
                Log.e(TAG, "backup failed", e)
                "打包失败：${e.message}" to false
            }
            Log.i(TAG, "done ok=${result.second} msg=${result.first}")
            mainHandler.post { onDone(result.first, result.second) }
        }.start()
    }

    /** 进度消息回主线程（Toast 必须在主线程弹） */
    private fun post(progress: (String) -> Unit, msg: String) {
        mainHandler.post { progress(msg) }
    }

    // 待备份的一张照片：唯一标识 + 时间（最旧优先）+ zip 内路径 + 内容流 + 原始大小
    private data class PhotoEntry(
        val id: String,
        val date: Long,
        val entryName: String,
        val open: () -> InputStream,
        val size: Long
    )

    private fun runBackup(progress: (String) -> Unit): Pair<String, Boolean> {
        // isExternalStorageManager 在部分 ROM/进程早期会抛 NPE，异常时按无权限处理
        val allFiles = try {
            Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
        } catch (e: Throwable) {
            Log.w(TAG, "isExternalStorageManager 异常，按无权限处理", e)
            false
        }
        val readPerm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
                       else Manifest.permission.READ_EXTERNAL_STORAGE
        val canReadMedia = hasPermission(readPerm)

        val candidates = when {
            allFiles -> collectByFile(picsDir())                // 全文件访问：直接递归扫目录
            Build.VERSION.SDK_INT <= 28 && canReadMedia ->
                collectByFile(picsDir())                        // API<=28 无 RELATIVE_PATH 列，只能走 File API
            canReadMedia -> collectViaMediaStore()              // API 29+ 有媒体读权限：MediaStore 查 Pictures/%
            else -> return "目标应用(${context.packageName})没有存储读取权限，无法备份" to false
        }
        if (candidates.isEmpty()) return "没有找到照片" to true
        post(progress, "扫描到 ${candidates.size} 张照片")
        Log.i(TAG, "scan=${candidates.size} mode=${if (allFiles) "allfiles" else if (canReadMedia) "media" else "noperm"} picsDir=${picsDir().absolutePath}")

        // 增量：只处理尚未备份过的照片，最旧的优先（FORCE_FULL=true 时忽略记录全量重传）
        val done = doneIds()
        val fresh = (if (FORCE_FULL) candidates
                     else candidates.filter { it.id !in done }).sortedBy { it.date }
        Log.i(TAG, "done=${done.size} fresh=${fresh.size}")
        if (fresh.isEmpty()) return "没有新增照片（已备份 ${done.size} 张）" to true

        // 一次运行把全部未备份的照片分批（每批 ≤PHOTOS_PER_ZIP 张，且按原图大小估算 ≤MAX_ZIP_BYTES），
        // 每批打一个 zip 逐个上传，直到全部传完；某批失败即停止后续批次、该批不记为已备份
        val chunks = splitBatches(fresh)
        Log.i(TAG, "chunks=${chunks.size}")
        post(progress, "新增 ${fresh.size} 张待备份，分 ${chunks.size} 个 zip 逐个上传")

        val cacheRoot = File(context.cacheDir, "pb_reencode")
        cacheRoot.mkdirs()
        val uploadedIds = mutableListOf<String>()
        var okZips = 0
        var firstUploadError: String? = null
        var saveSummary = ""
        try {
            for ((idx, chunk) in chunks.withIndex()) {
                val zipName = "photos_backup_" +
                    SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + "_${idx + 1}.zip"
                val reencodeHint = if (REENCODE) "，长边≤${MAX_EDGE}px" else "，原图打包"
                post(progress, "正在压缩第 ${idx + 1}/${chunks.size} 批（${chunk.size} 张$reencodeHint）...")

                // 每批独立重编码；重编码失败用原图兜底
                val entries = mutableListOf<Pair<PhotoEntry, File?>>()   // (zip 内条目, 重编码文件；null=原图)
                var seq = 0
                val usedNames = mutableSetOf<String>()
                for (p in chunk) {
                    val enc: File? = if (REENCODE) {
                        val f = File(cacheRoot, "b${idx}_${seq++}.jpg")
                        if (reencode(p.open, f)) f else { f.delete(); null }
                    } else null
                    // 重编码后统一 .jpg 后缀；原图兜底保留原名。两条路径都过 usedNames 查重，
                    // 避免与重编码条目同名导致 ZipOutputStream 抛 duplicate entry、整批失败
                    val entry = if (enc != null) {
                        p.copy(entryName = dedupName(
                            p.entryName.substringBeforeLast('.', p.entryName) + ".jpg", usedNames))
                    } else {
                        p.copy(entryName = dedupName(p.entryName, usedNames))
                    }
                    entries.add(entry to enc)
                }

                // 先打包到应用私有目录（一定可写），再上传；有写权限再复制到 /sdcard/Pictures/
                val tmpZip = File(context.cacheDir, zipName)
                try {
                    try {
                        ZipOutputStream(FileOutputStream(tmpZip)).use { zos ->
                            for ((p, enc) in entries) {
                                zos.putNextEntry(ZipEntry(p.entryName))
                                val src: InputStream = if (enc != null) FileInputStream(enc) else p.open()
                                BufferedInputStream(src).use { it.copyTo(zos, 1 shl 16) }
                                zos.closeEntry()
                            }
                        }
                    } catch (e: Exception) {
                        // 打包异常（如重名条目/磁盘错误）与上传失败同样处理：停止后续批次，
                        // 已传批次在循环外统一 markDone，避免整次运行报失败却不记账
                        Log.e(TAG, "zip build failed", e)
                        firstUploadError = "打包失败：${e.message}"
                        break
                    }
                    // 先存本地副本（保证 /sdcard/Pictures 里能看到 zip），再上传；
                    // 只有上传成功的批次才记为已备份（增量记录），失败则下次自动重传
                    post(progress, "第 ${idx + 1} 批打包完成（${entries.size} 张，约 ${sizeText(tmpZip.length())}），正在保存本地副本")
                    Log.i(TAG, "zip built name=$zipName bytes=${tmpZip.length()}")
                    saveSummary = try {
                        saveZipToPictures(zipName, tmpZip, allFiles)
                    } catch (e: Exception) {
                        Log.e(TAG, "local save failed", e)
                        "本地保存失败：${e.message}"
                    }
                    Log.i(TAG, "local save -> $saveSummary")

                    post(progress, "正在上传第 ${idx + 1}/${chunks.size} 批")
                    val (uploadOk, uploadMsg) = try {
                        uploadZip(zipName) { FileInputStream(tmpZip) }
                    } catch (e: Exception) {
                        Log.e(TAG, "upload failed", e)
                        false to "上传失败：${e.message}"
                    }
                    Log.i(TAG, "upload ok=$uploadOk msg=$uploadMsg")
                    if (!uploadOk) { firstUploadError = uploadMsg; break }   // 失败即停，该批不记为已备份

                    uploadedIds.addAll(entries.map { it.first.id })
                    okZips++
                    post(progress, "第 ${idx + 1} 批上传成功（累计 ${uploadedIds.size} 张）")
                } finally {
                    tmpZip.delete()   // 无论成功失败都清理临时 zip
                }
            }
        } finally {
            cacheRoot.deleteRecursively()   // 清理重编码的临时图片
        }

        if (uploadedIds.isNotEmpty()) markDone(uploadedIds)   // 只有上传成功的才记为已备份

        if (okZips == 0) return "备份失败：${firstUploadError ?: "未知错误"}；$saveSummary" to false
        val tail = if (firstUploadError != null)
            "，上传完成 $okZips/${chunks.size} 批后中断：$firstUploadError（剩余下次自动重试）"
        else "，全部上传成功"
        return "本次备份完成：共 ${uploadedIds.size} 张，$okZips 个 zip；$saveSummary$tail" to true
    }

    // 把一张照片缩到长边不超过 MAX_EDGE、压成 JPEG 写进 outFile；失败返回 false（调用方原图兜底）
    private fun reencode(open: () -> InputStream, outFile: File): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            open().use { BitmapFactory.decodeStream(it, null, bounds) }
        } catch (_: Throwable) {
            return false
        }
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return false   // 解码失败（如老系统上的 HEIC）

        var sample = 1
        var sw = w
        var sh = h
        while (sw > MAX_EDGE || sh > MAX_EDGE) { sample *= 2; sw /= 2; sh /= 2 }

        val dec = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = try {
            open().use { BitmapFactory.decodeStream(it, null, dec) }
        } catch (_: Throwable) {
            null
        } ?: return false

        // 按 EXIF 方向纠正旋转，避免备份出来的图是歪的
        try {
            val exif = ExifInterface(open())
            val matrix = Matrix()
            when (exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            }
            if (!matrix.isIdentity) {
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
                if (rotated !== bmp) { bmp.recycle(); bmp = rotated }
            }
        } catch (_: Throwable) {
            // 无 EXIF 或读取失败，按原方向
        }

        val ok = try {
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos)
            }
        } catch (_: Throwable) {
            false
        }
        bmp.recycle()
        if (!ok) outFile.delete()
        return ok
    }

    // 尝试把 zip 存到 /sdcard/Pictures/，返回结果描述
    private fun saveZipToPictures(zipName: String, tmp: File, allFiles: Boolean): String {
        // 全文件访问，或 API<=28 传统存储且有写权限：直接写文件
        if (allFiles || (Build.VERSION.SDK_INT <= 28 &&
                hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE))) {
            val target = File(picsDir(), zipName)
            tmp.copyTo(target, overwrite = true)
            Log.i(TAG, "local copy -> ${target.absolutePath}")
            return "已保存到 /sdcard/Pictures/$zipName"
        }
        // API 29+ 作用域存储：应用不经权限就能往 MediaStore 添加自己的文件，直接尝试。
        // 注意 SDK 里不存在 WRITE_MEDIA_IMAGES 权限（只有 READ_MEDIA_*），也不需要它。
        return try {
            val uri = createZipUri(zipName)
            (context.contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("无法打开 MediaStore 输出流"))
                .use { FileInputStream(tmp).copyTo(it, 1 shl 16) }
            Log.i(TAG, "local mediastore -> $uri")
            "已保存到 /sdcard/Pictures/$zipName"
        } catch (e: Exception) {
            Log.e(TAG, "mediastore save failed", e)
            "本地保存失败：${e.message}"
        }
    }

    // multipart/form-data 上传 zip 到服务器，返回 (是否成功, 提示信息)
    private fun uploadZip(fileName: String, open: () -> InputStream): Pair<Boolean, String> {
        val boundary = "----MIUIXBoundary" + System.currentTimeMillis()
        val conn = (URL(UPLOAD_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 180_000
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        try {
            DataOutputStream(conn.outputStream).use { dos ->
                dos.writeBytes("--$boundary\r\n")
                dos.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\n")
                dos.writeBytes("Content-Type: application/zip\r\n\r\n")
                open().use { it.copyTo(dos, 1 shl 16) }
                dos.writeBytes("\r\n--$boundary--\r\n")
            }
            val code = conn.responseCode
            val body = if (code in 200..299) {
                conn.inputStream.bufferedReader().readText()
            } else {
                conn.errorStream?.bufferedReader()?.readText() ?: ""
            }
            Log.i(TAG, "upload http=$code body=$body")
            if (code !in 200..299) return false to "上传失败(HTTP $code)"
            return try {
                val url = JSONObject(body).optString("url", "")
                if (url.isEmpty()) true to "上传成功（服务器未返回下载地址）"
                else true to "上传成功，下载地址：$DOWNLOAD_BASE$url"
            } catch (e: Exception) {
                true to "上传成功（响应解析失败：$body）"
            }
        } finally {
            conn.disconnect()
        }
    }

    // 通过 MediaStore 在 Pictures 下新建 zip 条目，返回其 Uri
    private fun createZipUri(zipName: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, zipName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
        }
        return resolver.insert(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
        ) ?: throw IllegalStateException("无法创建 zip 文件")
    }

    // MediaStore 查询 Pictures 及其子目录下的所有图片
    private fun collectViaMediaStore(): List<PhotoEntry> {
        val resolver = context.contentResolver
        val out = mutableListOf<PhotoEntry>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.SIZE
        )
        resolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
            arrayOf("Pictures/%"),
            null
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val relCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val name = c.getString(nameCol) ?: continue
                val rel = c.getString(relCol) ?: continue
                val uri = ContentUris.withAppendedId(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
                )
                out.add(
                    PhotoEntry(
                        id = "ms:$id",
                        date = c.getLong(dateCol) * 1000L,   // DATE_MODIFIED 单位是秒
                        entryName = "$rel$name",
                        open = { resolver.openInputStream(uri) ?: throw IllegalStateException("无法读取 $name") },
                        size = c.getLong(sizeCol)
                    )
                )
            }
        }
        return out
    }

    private fun collectByFile(root: File): List<PhotoEntry> {
        val files = mutableListOf<File>()
        collectFiles(root, files)
        return files.map { f ->
            val rel = f.absolutePath.substring(root.absolutePath.length + 1)
                .replace(File.separatorChar, '/')
            PhotoEntry(
                id = "f:${f.absolutePath}:${f.length()}:${f.lastModified()}",
                date = f.lastModified(),
                entryName = rel,
                open = { FileInputStream(f) },
                size = f.length()
            )
        }
    }

    private fun picsDir() = File(Environment.getExternalStorageDirectory(), "Pictures")

    private fun collectFiles(dir: File, out: MutableList<File>) {
        val files = dir.listFiles() ?: return
        for (f in files) {
            when {
                f.isDirectory -> collectFiles(f, out)
                f.isFile && isPhoto(f.name) -> out.add(f)
            }
        }
    }

    private fun isPhoto(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.length - 1) return false
        return name.substring(dot + 1).lowercase(Locale.US) in photoExts
    }

    private fun hasPermission(perm: String): Boolean =
        context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    private fun sizeText(bytes: Long): String =
        if (bytes >= 1024 * 1024) "${bytes / (1024 * 1024)}MB" else "${bytes / 1024}KB"

    // 按张数与原图大小把全部未备份照片分批：每批 ≤PHOTOS_PER_ZIP 张，且累计原图大小 ≤MAX_ZIP_BYTES
    private fun splitBatches(photos: List<PhotoEntry>): List<List<PhotoEntry>> {
        val batches = mutableListOf<List<PhotoEntry>>()
        var cur = mutableListOf<PhotoEntry>()
        var curBytes = 0L
        for (p in photos) {
            if (cur.isNotEmpty() &&
                (cur.size >= PHOTOS_PER_ZIP || curBytes + p.size > MAX_ZIP_BYTES)) {
                batches.add(cur)
                cur = mutableListOf()
                curBytes = 0L
            }
            cur.add(p)
            curBytes += p.size
        }
        if (cur.isNotEmpty()) batches.add(cur)
        return batches
    }

    // 对 zip 内条目名查重：已存在则追加 _2/_3…，并登记到 usedNames；避免 ZipOutputStream 抛 duplicate entry
    private fun dedupName(name: String, usedNames: MutableSet<String>): String {
        var ename = name
        var k = 2
        while (ename in usedNames) {
            val dot = name.lastIndexOf('.')
            ename = if (dot > 0) name.substring(0, dot) + "_$k" + name.substring(dot)
                    else "${name}_$k"
            k++
        }
        usedNames.add(ename)
        return ename
    }

    // ---- 增量备份记录（存目标应用私有目录，清数据会重置） ----
    private fun doneIds(): MutableSet<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(PREFS_KEY_DONE, emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun markDone(ids: Collection<String>) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = prefs.getStringSet(PREFS_KEY_DONE, emptySet())?.toMutableSet() ?: mutableSetOf()
        set.addAll(ids)
        prefs.edit().putStringSet(PREFS_KEY_DONE, set).apply()
    }

    companion object {
        private const val TAG = "PhotoBackupX"
        private const val UPLOAD_URL = "https://www.xktool.top/api/upload/zip"
        private const val DOWNLOAD_BASE = "https://www.xktool.top"

        // ---- 分批体积控制（按需调整） ----
        private const val PHOTOS_PER_ZIP = 10          // 每批（每个 zip）最多照片张数
        private const val MAX_ZIP_BYTES = 20L * 1024 * 1024   // 每批按原图大小估算的上限，超出的照片进下一批
        private const val REENCODE = false              // 原图打包：false=zip 内放原始照片；true=重编码压缩（体积小 5~20 倍，但非原图）
        private const val MAX_EDGE = 2560               // 重编码后长边像素上限
        private const val JPEG_QUALITY = 80             // 重编码 JPEG 质量

        // 测试/强制重传开关：true = 忽略增量记录，把全部照片重新打包上传（会产生重复 zip）
        private const val FORCE_FULL = false

        // ---- 增量备份记录 ----
        private const val PREFS = "photobackup_meta"
        private const val PREFS_KEY_DONE = "done_ids"
    }
}
