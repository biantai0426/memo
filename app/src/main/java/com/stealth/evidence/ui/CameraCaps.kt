package com.stealth.evidence.ui

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaRecorder
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject

/** 端末が対応する録画解像度と、解像度ごとに出せるfpsを列挙する。 */
object CameraCaps {

    data class Cap(val width: Int, val height: Int, val fpsList: List<Int>)

    private val COMMON_FPS = listOf(24, 30, 48, 60)

    fun cameraId(ctx: Context, front: Boolean): String? {
        val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        for (id in mgr.cameraIdList) {
            val facing = mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            if (facing == want) return id
        }
        return mgr.cameraIdList.firstOrNull()
    }

    fun list(ctx: Context, front: Boolean): List<Cap> {
        return try {
            val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cameraId(ctx, front) ?: return emptyList()
            val chars = mgr.getCameraCharacteristics(id)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
            val sizes: Array<Size> = map.getOutputSizes(MediaRecorder::class.java) ?: return emptyList()

            sizes
                .distinctBy { it.width.toLong() * 100000L + it.height }
                .sortedByDescending { it.width.toLong() * it.height }
                .map { size ->
                    val minDur = try {
                        map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
                    } catch (e: Exception) { 0L }
                    val maxFps = if (minDur > 0L) (1_000_000_000.0 / minDur).toInt() else 30
                    var fps = COMMON_FPS.filter { it <= maxFps }
                    if (fps.isEmpty()) fps = listOf(maxFps.coerceAtLeast(1))
                    Cap(size.width, size.height, fps)
                }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    fun maxCap(ctx: Context, front: Boolean): Cap? = list(ctx, front).firstOrNull()

    fun toJson(caps: List<Cap>): String {
        val arr = JSONArray()
        for (c in caps) {
            val o = JSONObject()
            o.put("w", c.width)
            o.put("h", c.height)
            val f = JSONArray()
            c.fpsList.forEach { f.put(it) }
            o.put("fps", f)
            arr.put(o)
        }
        return arr.toString()
    }
}
